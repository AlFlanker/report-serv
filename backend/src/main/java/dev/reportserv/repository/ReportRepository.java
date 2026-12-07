package dev.reportserv.repository;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.reportserv.domain.ApiException;
import dev.reportserv.domain.ReportAccess;
import dev.reportserv.domain.ReportCatalog;
import dev.reportserv.domain.ReportDefinition;
import dev.reportserv.domain.ReportRecord;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Repository
public class ReportRepository {
    private static final String COLUMNS = "id,report_id,parameters,status,stage,created_at,started_at,completed_at,expires_at,result_metadata,error_json,definition_version,batch_instance_id,last_execution_id,definition_snapshot,owner_id,trial";
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() { };
    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate named;
    private final ObjectMapper mapper;
    private final ReportCatalog catalog;
    private final ReportAccess access;
    private final RowMapper<ReportRecord> rowMapper = this::read;

    public ReportRepository(JdbcTemplate jdbc, ObjectMapper mapper, ReportCatalog catalog, ReportAccess access) {
        this.jdbc = jdbc;
        this.named = new NamedParameterJdbcTemplate(jdbc);
        this.mapper = mapper;
        this.catalog = catalog;
        this.access = access;
    }

    public JdbcTemplate jdbc() { return jdbc; }
    public ObjectMapper json() { return mapper; }

    public ReportRecord get(long id) {
        var rows = jdbc.query("SELECT " + COLUMNS + " FROM jobs WHERE id=?", rowMapper, id);
        if (rows.isEmpty()) throw new ApiException(404, "JOB_NOT_FOUND", "Задание не найдено.");
        return rows.getFirst();
    }

    // A publisher may use a successful run by an assigned tester. Only summary data is exposed.
    private static final String PUBLICATION_TRIALS = """
        FROM jobs WHERE trial AND status='completed' AND report_id=? AND definition_version=?
            AND definition_snapshot->>'fingerprint'=?
        """;

    public record TrialSummary(long id, Instant completedAt, String ownerId, long rowCount) { }

    public List<TrialSummary> publicationTrials(String reportId, int version, String fingerprint) {
        String sql = "SELECT id,completed_at,owner_id,(result_metadata->>'rowCount')::bigint AS row_count "
            + PUBLICATION_TRIALS + " ORDER BY completed_at DESC, id DESC";
        return jdbc.query(sql, (rs, row) -> new TrialSummary(rs.getLong("id"), instant(rs, "completed_at"),
            rs.getString("owner_id"), rs.getLong("row_count")), reportId, version, fingerprint);
    }

    public boolean isPublicationTrial(long jobId, String reportId, int version, String fingerprint) {
        String sql = "SELECT EXISTS(SELECT 1 " + PUBLICATION_TRIALS + " AND id=?)";
        return Boolean.TRUE.equals(jdbc.queryForObject(sql, Boolean.class, reportId, version, fingerprint, jobId));
    }

    public ReportRecord create(ReportDefinition definition, Map<String, Object> parameters, Instant now) {
        return insert(definition.id(), definition.version(), null, parameters, false, definition.nightOnly(), now);
    }

    public ReportRecord createSource(String reportId, int version, Map<String, Object> snapshot,
                                     Map<String, Object> parameters, boolean trial, Instant now) {
        return insert(reportId, version, snapshot, parameters, trial, !trial && Boolean.TRUE.equals(snapshot.get("nightOnly")), now);
    }

    private ReportRecord insert(String reportId, int version, Map<String, Object> snapshot,
                                Map<String, Object> parameters, boolean trial, boolean nightOnly, Instant now) {
        access.check(access.actor(), trial, parameters);
        String stage = nightOnly && !catalog.inNightWindow(now) ? "Ожидает окна запуска" : "Ожидает запуска";
        return jdbc.queryForObject("INSERT INTO jobs(report_id,parameters,status,stage,created_at,definition_version,definition_snapshot,owner_id,trial) "
            + "VALUES(?,?::jsonb,'queued',?,?,?,?::jsonb,?,?) RETURNING " + COLUMNS, rowMapper,
            reportId, encode(parameters), stage, Timestamp.from(now), version, snapshot == null ? null : encode(snapshot), access.actor(), trial);
    }

    public List<ReportRecord> queuedCandidates(boolean nightWindow) {
        var nightIds = catalog.definitions().stream().filter(ReportDefinition::nightOnly).map(ReportDefinition::id).toList();
        String sql = "SELECT " + COLUMNS + " FROM jobs WHERE status='queued' ";
        if (!nightWindow) {
            sql += "AND (trial OR NOT COALESCE((definition_snapshot->>'nightOnly')::boolean, report_id IN (:nightIds))) ";
        }
        return named.query(sql + "ORDER BY created_at,id LIMIT 10", Map.of("nightIds", nightIds), rowMapper);
    }

    public record JobPage(List<ReportRecord> items, long total, long allCount) { }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public JobPage list(Map<String, String> query) {
        String search = query.getOrDefault("search", "");
        String status = query.getOrDefault("status", "");
        String from = query.getOrDefault("createdFrom", "");
        String to = query.getOrDefault("createdTo", "");
        String sort = query.getOrDefault("sort", "desc");
        int page = positive(query.getOrDefault("page", "1"), 1_000_000);
        int pageSize = positive(query.getOrDefault("pageSize", "20"), 100);
        if (search.length() > 200 || !List.of("asc", "desc").contains(sort)
            || (!status.isEmpty() && !List.of("queued", "running", "completed", "failed").contains(status))
            || (!from.isEmpty() && !ReportCatalog.isDate(from)) || (!to.isEmpty() && !ReportCatalog.isDate(to))
            || (!from.isEmpty() && !to.isEmpty() && from.compareTo(to) > 0)) {
            throw invalidFilter();
        }
        var values = new MapSqlParameterSource();
        StringBuilder title = new StringBuilder("COALESCE(definition_snapshot->>'name', CASE report_id");
        int index = 0;
        for (var report : catalog.definitions()) {
            title.append(" WHEN :report").append(index).append(" THEN :title").append(index);
            values.addValue("report" + index, report.id()).addValue("title" + index, report.name());
            index++;
        }
        title.append(" ELSE report_id END)");
        values.addValue("search", search.toLowerCase(java.util.Locale.forLanguageTag("ru")).replaceFirst("^№\\s*", ""));
        var filters = new ArrayList<String>();
        filters.add("owner_id=:actor");
        values.addValue("actor", access.actor());
        filters.add("strpos(lower((" + title + ") || ' ' || id::text),:search)>0");
        if (!status.isEmpty()) { filters.add("status=:status"); values.addValue("status", status); }
        if (!from.isEmpty()) {
            filters.add("created_at >= (CAST(:fromDate AS date)::timestamp AT TIME ZONE 'Europe/Moscow')");
            values.addValue("fromDate", from);
        }
        if (!to.isEmpty()) {
            filters.add("created_at < ((CAST(:toDate AS date) + 1)::timestamp AT TIME ZONE 'Europe/Moscow')");
            values.addValue("toDate", to);
        }
        String where = " FROM jobs WHERE " + String.join(" AND ", filters);
        long allCount = jdbc.queryForObject("SELECT count(*) FROM jobs WHERE owner_id=?", Long.class, access.actor());
        long total = named.queryForObject("SELECT count(*)" + where, values, Long.class);
        values.addValue("limit", pageSize).addValue("offset", (long) (page - 1) * pageSize);
        var items = named.query("SELECT " + COLUMNS + where + " ORDER BY created_at " + sort + ",id " + sort
            + " LIMIT :limit OFFSET :offset", values, rowMapper);
        return new JobPage(items, total, allCount);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Map<String, Object> notifications() {
        var items = jdbc.query("SELECT n.* FROM notifications n JOIN jobs j ON n.job_id=j.id WHERE j.owner_id=? ORDER BY n.is_read ASC,n.id DESC LIMIT 100", (rs, row) -> {
            Map<String, Object> notification = new LinkedHashMap<>();
            notification.put("id", rs.getLong("id"));
            notification.put("jobId", rs.getLong("job_id"));
            notification.put("title", rs.getString("title"));
            notification.put("createdAt", rs.getTimestamp("created_at").toInstant().toString());
            notification.put("read", rs.getBoolean("is_read"));
            return notification;
        }, access.actor());
        long count = jdbc.queryForObject("SELECT count(*) FROM notifications n JOIN jobs j ON n.job_id=j.id WHERE j.owner_id=? AND NOT n.is_read", Long.class, access.actor());
        return Map.of("items", items, "unreadCount", count);
    }

    public void markNotifications(List<Long> ids) {
        if (ids.isEmpty()) return;
        named.update("UPDATE notifications SET is_read=true WHERE id IN (:ids) AND job_id IN (SELECT id FROM jobs WHERE owner_id=:actor)", Map.of("ids", ids, "actor", access.actor()));
    }

    private ReportRecord read(ResultSet rs, int row) throws SQLException {
        return new ReportRecord(rs.getLong("id"), rs.getString("report_id"), decode(rs.getString("parameters")),
            rs.getString("status"), rs.getString("stage"), instant(rs, "created_at"), instant(rs, "started_at"),
            instant(rs, "completed_at"), instant(rs, "expires_at"), decode(rs.getString("result_metadata")),
            decode(rs.getString("error_json")), rs.getInt("definition_version"),
            rs.getObject("batch_instance_id", Long.class), rs.getObject("last_execution_id", Long.class),
            decode(rs.getString("definition_snapshot")), rs.getString("owner_id"), rs.getBoolean("trial"));
    }

    private static Instant instant(ResultSet rs, String key) throws SQLException {
        Timestamp value = rs.getTimestamp(key);
        return value == null ? null : value.toInstant();
    }

    private Map<String, Object> decode(String value) {
        if (value == null) return null;
        try { return mapper.readValue(value, MAP_TYPE); }
        catch (Exception error) { throw new IllegalStateException("Stored report metadata is invalid", error); }
    }

    private String encode(Map<String, Object> value) {
        try { return mapper.writeValueAsString(value); }
        catch (Exception error) { throw new IllegalArgumentException("Report parameters cannot be encoded", error); }
    }

    private static int positive(String value, int maximum) {
        try {
            if (!value.matches("[0-9]+")) throw invalidFilter();
            int parsed = Integer.parseInt(value);
            if (parsed < 1 || parsed > maximum) throw invalidFilter();
            return parsed;
        } catch (NumberFormatException error) { throw invalidFilter(); }
    }

    private static ApiException invalidFilter() { return new ApiException(400, "INVALID_FILTER", "Некорректные параметры поиска."); }
}
