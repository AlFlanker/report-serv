package dev.reportserv.catalog;

import dev.reportserv.domain.ApiException;
import dev.reportserv.domain.ReportAccess;
import dev.reportserv.repository.ReportRepository;
import org.springframework.web.bind.annotation.*;

import java.sql.*;
import java.util.*;

@RestController
@RequestMapping("/api/report-definitions")
public class DefinitionController {
    private final SourceCatalog catalog;
    private final ReportAccess access;
    private final ReportRepository jobs;
    private static final String VERSION = "/{source}/{key}/{version}";

    public DefinitionController(SourceCatalog catalog, ReportAccess access, ReportRepository jobs) {
        this.catalog = catalog;
        this.access = access;
        this.jobs = jobs;
    }

    @GetMapping public Map<String, Object> list() {
        var result = catalog.list(access.canTest() || access.canPublish());
        return Map.of("items", result.items(), "unavailableSources", result.unavailableSources(),
            "canTest", access.canTest(), "canPublish", access.canPublish());
    }

    @PostMapping(VERSION + "/clone")
    public Map<String, Object> cloneDraft(@PathVariable String source, @PathVariable String key, @PathVariable int version) {
        access.requirePublisher();
        return change(source, key, c -> {
            var original = catalog.snapshot(c, source, key, version);
            if (!"published".equals(original.get("status"))) throw SourceCatalog.stale();
            try (var existing = c.prepareStatement("select version from reporting.definitions where report_key=? and status='draft'")) {
                existing.setString(1, key);
                try (var rs = existing.executeQuery()) {
                    if (rs.next()) return catalog.snapshot(c, source, key, rs.getInt(1));
                }
            }
            try (var q = c.prepareStatement("""
                insert into reporting.definitions (report_key,version,status,revision,metadata,function_name)
                select report_key,(select max(version)+1 from reporting.definitions where report_key=?),
                       'draft',1,metadata,function_name from reporting.definitions where report_key=? and version=?
                returning version
                """)) {
                q.setString(1, key); q.setString(2, key); q.setInt(3, version);
                try (var rs = q.executeQuery()) {
                    if (!rs.next()) throw SourceCatalog.stale();
                    return catalog.snapshot(c, source, key, rs.getInt(1));
                }
            }
        });
    }

    @PutMapping(VERSION)
    public Map<String, Object> edit(@PathVariable String source, @PathVariable String key, @PathVariable int version,
                                   @RequestBody Map<String, Object> body) {
        access.requirePublisher();
        return change(source, key, c -> {
            var original = catalog.snapshot(c, source, key, version);
            requireRevision(original, body);
            if (!"draft".equals(original.get("status"))) throw SourceCatalog.stale();
            var patch = new LinkedHashMap<String, Object>();
            for (String attr : List.of("name", "description", "fields", "nightOnly", "testParameters", "columns", "rules")) {
                if (body.containsKey(attr)) patch.put(attr, body.get(attr));
            }
            if (patch.isEmpty()) throw SourceCatalog.invalid("Укажите изменения черновика.");
            if (patch.containsKey("description") && !(patch.get("description") instanceof String) || 
                patch.containsKey("nightOnly") && !(patch.get("nightOnly") instanceof Boolean))
                throw SourceCatalog.invalid("Проверьте описание и время запуска.");
            if (patch.containsKey("fields")) {
                for (var field : SourceFields.objects(patch.get("fields"), "fields")) {
                    field.remove("sqlType"); field.remove("hasSqlDefault");
                }
            }
            try (var q = c.prepareStatement("""
                update reporting.definitions set metadata=metadata||cast(? as jsonb), revision=revision+1,
                    tested_job_id=null,tested_fingerprint=null where report_key=? and version=?
                """)) {
                q.setString(1, catalog.encode(patch)); q.setString(2, key); q.setInt(3, version);
                q.executeUpdate();
            }
            var updated = catalog.snapshot(c, source, key, version);
            if (updated.get("testParameters") instanceof Map<?, ?> test) catalog.validateParameters(updated, test);
            else throw SourceCatalog.invalid("Укажите тестовые параметры.");
            return updated;
        });
    }

    @GetMapping(VERSION + "/diff")
    public Map<String, Object> diff(@PathVariable String source, @PathVariable String key, @PathVariable int version) {
        access.requireTester();
        try (var c = catalog.open(source); var q = c.prepareStatement("""
            select max(version) from reporting.definitions where report_key=? and version<? and status in ('published','retired')
            """)) {
            q.setString(1, key); q.setInt(2, version);
            var after = catalog.snapshot(c, source, key, version);
            if ("draft".equals(after.get("status")) && !access.canPublish()) catalog.checkAssigned(after);
            try (var rs = q.executeQuery()) {
                rs.next();
                var before = rs.getInt(1);
                return Map.of("before", before>0 ? catalog.snapshot(c, source, key, before) : Map.of(), "after", after);
            }
        } catch (SQLException ex) { throw SourceCatalog.unavailable(); }
    }

    @GetMapping(VERSION + "/trials")
    public Map<String, List<ReportRepository.TrialSummary>> trials(
        @PathVariable String source, @PathVariable String key, @PathVariable int version,
        @RequestParam(required = false) Integer revision) {
        access.requirePublisher();
        try (var c = catalog.open(source)) {
            var candidate = catalog.snapshot(c, source, key, version);
            if (!"draft".equals(candidate.get("status")) || !Objects.equals(revision, candidate.get("revision"))) {
                throw SourceCatalog.stale();
            }
            var trials = jobs.publicationTrials((String) candidate.get("id"), version, (String) candidate.get("fingerprint"));
            return Map.of("items", trials);
        } catch (SQLException ex) { throw SourceCatalog.unavailable(); }
    }

    @PostMapping(VERSION + "/publish")
    public Map<String, Object> publish(@PathVariable String source, @PathVariable String key, @PathVariable int version,
                                      @RequestBody Map<String, Object> body) {
        access.requirePublisher();
        return change(source, key, c -> {
            var candidate = catalog.snapshot(c, source, key, version);
            requireRevision(candidate, body);
            if (!(body.get("jobId") instanceof Number jobId) || jobId.longValue()<1) throw trialRequired();
            if (!"draft".equals(candidate.get("status"))) {
                try (var q = c.prepareStatement("select tested_job_id from reporting.definitions where report_key=? and version=?")) {
                    q.setString(1, key); q.setInt(2, version);
                    try (var rs = q.executeQuery()) {
                        if (rs.next() && Objects.equals(rs.getObject(1), jobId.longValue())) return candidate;
                    }
                }
                throw SourceCatalog.stale();
            }
            if (!jobs.isPublicationTrial(jobId.longValue(), (String) candidate.get("id"), version, (String) candidate.get("fingerprint"))) {
                throw trialRequired();
            }
            try (var retire = c.prepareStatement("update reporting.definitions set status='retired' where report_key=? and status='published'");
                 var activate = c.prepareStatement("""
                     update reporting.definitions set status='published',tested_job_id=?,tested_fingerprint=?
                      where report_key=? and version=? and status='draft'
                     """)) {
                retire.setString(1, key);
                retire.executeUpdate();
                activate.setLong(1, jobId.longValue()); activate.setString(2, (String)candidate.get("fingerprint"));
                activate.setString(3, key); activate.setInt(4, version);
                if (activate.executeUpdate() != 1) throw SourceCatalog.stale();
            }
            return catalog.snapshot(c, source, key, version);
        });
    }

    private interface Mutation { Map<String, Object> run(Connection connection) throws SQLException; }

    private Map<String, Object> change(String source, String key, Mutation mutation) {
        try (var c = catalog.open(source)) {
            c.setAutoCommit(false);
            try (var lock = c.prepareStatement("select pg_advisory_xact_lock(hashtextextended(?,0))")) {
                lock.setString(1, "report-serv:" + key);
                lock.execute();
            }
            // Also synchronize with direct author migrations and with accepted queued requests.
            try (var lock = c.prepareStatement("select version from reporting.definitions where report_key=? order by version for update")) {
                lock.setString(1, key);
                try (var rows = lock.executeQuery()) { while (rows.next()) { /* acquire all row locks */ } }
            }
            var result = mutation.run(c);
            c.commit();
            return result;
        } catch (SQLException ex) {
            if ("23505".equals(ex.getSQLState())) throw SourceCatalog.stale();
            throw SourceCatalog.unavailable();
        }
    }

    private static void requireRevision(Map<String, Object> version, Map<String, Object> body) {
        if (!(body.get("revision") instanceof Number n) || n.longValue() != ((Number)version.get("revision")).longValue())
            throw SourceCatalog.stale();
    }
    private static ApiException trialRequired() {
        return new ApiException(409, "TRIAL_REQUIRED", "Для публикации нужен успешный пробный запуск этой редакции отчёта.");
    }
}
