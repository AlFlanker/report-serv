package dev.reportserv.catalog;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import dev.reportserv.config.DatabaseConfiguration;
import dev.reportserv.domain.ApiException;
import dev.reportserv.domain.ReportAccess;
import jakarta.annotation.PreDestroy;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.*;
import java.util.*;

@Service
public class SourceCatalog {
    private final Map<String, HikariDataSource> pools = new LinkedHashMap<>();
    private final Set<String> misconfiguredSources = new LinkedHashSet<>();
    private final ObjectMapper mapper;
    private final ReportAccess access;
    private static final String ROW = "select report_key,version,revision,status,metadata::text,function_name from reporting.definitions";
    private static final TypeReference<Map<String, Object>> JSON_MAP = new TypeReference<>() {};

    public SourceCatalog(Environment env, ObjectMapper mapper, ReportAccess access) {
        this.mapper = mapper;
        this.access = access;
        for (String source : List.of("operations", "inventory")) {
            String url = env.getProperty("SOURCE_" + source.toUpperCase(Locale.ROOT) + "_URL");
            if (url == null || url.isBlank()) continue;
            var cfg = new HikariConfig();
            try {
                DatabaseConfiguration.configureUrl(cfg, url);
            } catch (IllegalArgumentException ex) {
                misconfiguredSources.add(source);
                LoggerFactory.getLogger(SourceCatalog.class).warn("Invalid PostgreSQL URL for source {}", source);
                continue;
            }
            cfg.setPoolName("reports-" + source);
            cfg.setMaximumPoolSize(4);
            cfg.setMinimumIdle(0);
            cfg.setInitializationFailTimeout(-1);
            cfg.setConnectionTimeout(3000);
            cfg.addDataSourceProperty("connectTimeout", "3");
            cfg.addDataSourceProperty("socketTimeout", "120");
            cfg.addDataSourceProperty("ApplicationName", "report-serv-source");
            pools.put(source, new HikariDataSource(cfg));
        }
    }

    @PreDestroy public void close() { pools.values().forEach(HikariDataSource::close); }

    public Connection open(String source) throws SQLException {
        if (misconfiguredSources.contains(source)) throw unavailable();
        var pool = pools.get(source);
        if (pool == null) throw new ApiException(404, "UNKNOWN_SOURCE", "Источник отчёта не настроен.");
        return pool.getConnection();
    }

    public record Listing(List<Map<String, Object>> items, List<String> unavailableSources) {}
    public Listing list(boolean includeHistory) {
        var items = new ArrayList<Map<String, Object>>();
        var unavailable = new ArrayList<>(misconfiguredSources);
        String sql = ROW + (includeHistory ? "" : " where status='published'") + " order by report_key,version desc";
        for (String source : pools.keySet()) {
            try (var c = open(source); var st = c.prepareStatement(sql); var rs = st.executeQuery()) {
                while (rs.next()) {
                    try {
                        var item = read(c, source, rs);
                        if (!"draft".equals(item.get("status")) || assigned(item) || access.canPublish()) items.add(item);
                    }
                    catch (ApiException invalid) {
                        LoggerFactory.getLogger(SourceCatalog.class).warn("Invalid definition {}/{} v{}: {}", source,
                            rs.getString("report_key"), rs.getInt("version"), invalid.code());
                    }
                }
            } catch (SQLException ex) { unavailable.add(source); }
        }
        return new Listing(items, unavailable);
    }

    public Map<String, Object> snapshot(String reportId, int version) {
        String[] id = reportId.split(":", -1);
        if (id.length != 2) throw invalid("Некорректный идентификатор отчёта.");
        try (var c = open(id[0])) { return snapshot(c, id[0], id[1], version); }
        catch (SQLException ex) { throw unavailable(); }
    }

    Map<String, Object> snapshot(Connection c, String source, String key, int version) throws SQLException {
        try (var q = c.prepareStatement(ROW + " where report_key=? and version=?")) {
            q.setString(1, key);
            q.setInt(2, version);
            try (var rs = q.executeQuery()) {
                if (!rs.next()) throw new ApiException(404, "UNKNOWN_REPORT", "Версия отчёта не найдена.");
                return read(c, source, rs);
            }
        }
    }

    private Map<String, Object> read(Connection c, String source, ResultSet rs) throws SQLException {
        var snapshot = decode(rs.getString("metadata"));
        var key = rs.getString("report_key");
        snapshot.put("id", source + ":" + key);
        snapshot.put("source", source);
        snapshot.put("reportKey", key);
        snapshot.put("version", rs.getInt("version"));
        snapshot.put("revision", rs.getInt("revision"));
        snapshot.put("status", rs.getString("status"));
        snapshot.put("functionName", rs.getString("function_name"));
        snapshot.put("parameterType", "dynamic");
        snapshot.put("requiresAccount", false);
        snapshot.putIfAbsent("nightOnly", false);
        var inputs = new LinkedHashMap<String, String>();
        var outputs = new LinkedHashMap<String, String>();
        var defaults = new HashSet<String>();
        String sql = """
            select p.oid, p.proargnames[i] as key, p.proargmodes[i] as mode,
                   format_type(p.proallargtypes[i],null) as type, i > p.pronargs - p.pronargdefaults as has_default
              from pg_catalog.pg_proc p
              join pg_catalog.pg_namespace n on n.oid=p.pronamespace
              cross join lateral generate_subscripts(p.proallargtypes,1) i
             where n.nspname='reporting' and p.proname=? and p.prokind='f' order by p.oid,i
            """;
        try (var q = c.prepareStatement(sql)) {
            q.setString(1, rs.getString("function_name"));
            long oid = 0;
            try (var args = q.executeQuery()) {
                while (args.next()) {
                    if (oid != 0 && oid != args.getLong("oid")) throw invalid("Функция отчёта должна иметь уникальное имя.");
                    oid = args.getLong("oid");
                    var names = switch (args.getString("mode")) {
                        case "i" -> inputs;
                        case "o", "t" -> outputs;
                        default -> throw invalid("Неподдерживаемый режим параметра PostgreSQL.");
                    };
                    names.put(args.getString("key"), args.getString("type"));
                    if (names == inputs && args.getBoolean("has_default")) defaults.add(args.getString("key"));
                }
            }
        }
        if (outputs.isEmpty()) throw invalid("Укажите функцию RETURNS TABLE.");
        SourceFields.enrich(snapshot, inputs, outputs, defaults);
        snapshot.put("fingerprint", fingerprint(c, snapshot));
        return snapshot;
    }

    /** Read the actual stored descriptor and implementation on the caller's transaction. */
    public String fingerprint(Connection c, Map<String, Object> snapshot) throws SQLException {
        String sql = """
            select d.metadata::text as metadata, d.revision, pg_get_functiondef(p.oid) as implementation
              from reporting.definitions d
              join pg_catalog.pg_namespace n on n.nspname='reporting'
              join pg_catalog.pg_proc p on p.pronamespace=n.oid and p.proname=d.function_name
             where d.report_key=? and d.version=?
            """;
        MessageDigest hash;
        try { hash = MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException ex) { throw new AssertionError(ex); }
        try (var q = c.prepareStatement(sql)) {
            q.setString(1, (String)snapshot.get("reportKey"));
            q.setInt(2, ((Number)snapshot.get("version")).intValue());
            try (var rs = q.executeQuery()) {
                if (!rs.next()) throw invalid("Реализация отчёта отсутствует.");
                String json = rs.getString("metadata");
                for (String part : List.of(json, rs.getString("revision"), rs.getString("implementation"))) {
                    hash.update(part.getBytes(StandardCharsets.UTF_8));
                    hash.update((byte)0);
                }
                if (rs.next()) throw invalid("Имя функции неоднозначно.");
                if (decode(json).get("dependencies") instanceof List<?> dependencies) {
                    try (var view = c.prepareStatement("""
                        select pg_get_viewdef(v.oid) from pg_class v join pg_namespace n on n.oid=v.relnamespace
                        where n.nspname='reporting' and v.relname=? and v.relkind in ('v','m')
                        """)) {
                        for (Object name : dependencies) {
                            view.setString(1, String.valueOf(name));
                            try (var result = view.executeQuery()) {
                                if (!result.next()) throw invalid("Не найдена зависимость " + name);
                                hash.update(result.getString(1).getBytes(StandardCharsets.UTF_8));
                                hash.update((byte)0);
                            }
                        }
                    }
                }
            }
        }
        return HexFormat.of().formatHex(hash.digest());
    }

    private boolean assigned(Map<String, Object> snapshot) {
        return !snapshot.containsKey("testers") || snapshot.get("testers") instanceof List<?> ids && ids.contains(access.actor());
    }

    void checkAssigned(Map<String, Object> snapshot) {
        if (!assigned(snapshot)) throw new ApiException(403, "ACCESS_DENIED", "Вы не назначены тестировщиком этой версии.");
    }

    public record Submission(Map<String, Object> snapshot, Map<String, Object> parameters) {}
    public Submission validate(Map<String, Object> body, boolean trial) {
        return accept(body, trial, java.util.function.Function.identity());
    }

    public <T> T accept(Map<String, Object> body, boolean trial, java.util.function.Function<Submission, T> enqueue) {
        if (trial) access.requireTester();
        Object version = body.getOrDefault("definitionVersion", body.get("version"));
        if (!(body.get("reportId") instanceof String id) || !(version instanceof Number n)
 || !(body.get("revision") instanceof Number revision)) throw stale();
        String[] parts = id.split(":", -1);
        if (parts.length != 2) throw stale();
        try (var c = open(parts[0])) {
            c.setAutoCommit(false);
            try (var q = c.prepareStatement(ROW + " where report_key=? and version=? for share")) {
                q.setString(1, parts[1]);
                q.setInt(2, n.intValue());
                try (var rs = q.executeQuery()) {
                    if (!rs.next()) throw stale();
                    var snap = read(c, parts[0], rs);
                    if (!(trial ? "draft" : "published").equals(snap.get("status"))
 || revision.longValue() != ((Number)snap.get("revision")).longValue()) throw stale();
                    if (!(body.get("parameters") instanceof Map<?, ?> params)) throw invalid("Укажите параметры отчёта.");
                    if (trial) checkAssigned(snap);
                    var clean = validateParameters(snap, params);
                    access.check(access.actor(), trial, clean);
                    T result = enqueue.apply(new Submission(snap, clean));
                    c.commit();
                    return result;
                }
            }
        } catch (SQLException ex) { throw unavailable(); }
    }

    public Map<String, Object> validateParameters(Map<String, Object> snapshot, Map<?, ?> values) {
        return SourceFields.validate(snapshot, values);
    }

    Map<String, Object> decode(String json) {
        try { return mapper.readValue(json, JSON_MAP); }
        catch (Exception ex) { throw invalid("Некорректное описание отчёта."); }
    }
    String encode(Map<String, Object> data) {
        try { return mapper.writeValueAsString(data); }
        catch (Exception ex) { throw invalid("Некорректное описание отчёта."); }
    }
    static ApiException invalid(String message) { return new ApiException(400, "INVALID_DEFINITION", message); }
    static ApiException stale() { return new ApiException(409, "STALE_FORM", "Версия отчёта изменилась. Обновите форму."); }
    static ApiException unavailable() { return new ApiException(503, "SOURCE_UNAVAILABLE", "Источник отчёта временно недоступен."); }
}
