package dev.reportserv;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.reportserv.batch.ReportExecutionService;
import dev.reportserv.repository.ReportRepository;
import dev.reportserv.storage.ReportStorage;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.http.ContentDisposition;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.DriverManager;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.math.BigDecimal;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Element;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.*;

/** HTTP boundary tests exercise the Java server with real PostgreSQL and S3. */
@Timeout(120)
class ApiIntegrationTest {
    private static final String SCHEMA = "apitest_" + UUID.randomUUID().toString().replace("-", "");
    private static final String PREFIX = System.getenv().getOrDefault("S3_PREFIX", "reports/").replaceAll("/+$", "") + "/api-test-" + UUID.randomUUID() + "/";
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private static final ObjectMapper JSON = new ObjectMapper();
    private static ConfigurableApplicationContext context;
    private static URI base;

    @BeforeAll static void start() {
        context = new SpringApplicationBuilder(ReportApplication.class).web(WebApplicationType.SERVLET)
            .run("--server.port=0", "--DATABASE_SCHEMA=" + SCHEMA, "--S3_PREFIX=" + PREFIX,
                "--SEED_DEMO=false", "--BATCH_SCHEDULING_ENABLED=false", "--REPORT_PROCESSING_DELAY_MS=0",
                "--spring.main.banner-mode=off", "--logging.level.root=WARN");
        base = URI.create("http://127.0.0.1:" + ((WebServerApplicationContext) context).getWebServer().getPort());
    }

    @AfterAll static void stop() throws Exception {
        try {
            if (context != null) {
                // Only keys registered by this isolated application's jobs.
                var repository = context.getBean(ReportRepository.class);
                var storage = context.getBean(ReportStorage.class);
                var keys = repository.jdbc().queryForList("SELECT object_key FROM job_artifacts UNION SELECT result_metadata->>'key' FROM jobs WHERE result_metadata->>'key' IS NOT NULL UNION SELECT object_key FROM object_cleanup", String.class);
                for (String key : keys) {
                    if (!key.startsWith(PREFIX)) throw new IllegalStateException("Refusing to delete an object outside the HTTP test prefix");
                    storage.delete(key);
                }
            }
        } finally {
            if (context != null) context.close();
            if (!SCHEMA.matches("apitest_[a-f0-9]{32}")) throw new IllegalStateException("Refusing to remove a non-test schema");
            String database = System.getenv("DATABASE_URL");
            if (database != null) {
                var uri = URI.create(database);
                var credentials = uri.getRawUserInfo().split(":", 2);
                String jdbc = "jdbc:postgresql://" + uri.getHost() + ":" + (uri.getPort() < 0 ? 5432 : uri.getPort()) + uri.getRawPath();
                try (var connection = DriverManager.getConnection(jdbc, URLDecoder.decode(credentials[0], StandardCharsets.UTF_8), URLDecoder.decode(credentials[1], StandardCharsets.UTF_8)); var statement = connection.createStatement()) {
                    statement.execute("DROP SCHEMA IF EXISTS \"" + SCHEMA + "\" CASCADE");
                }
            }
        }
    }

    @Test void validatesHttpCommandsAndPreservesErrorEnvelope() throws Exception {
        var ready = get("/api/ready");
        assertEquals(200, ready.statusCode());
        assertEquals("spring-batch", json(ready).path("engine").asText());

        var invalid = post("/api/jobs", Map.of("reportId", "operations", "parameters",
            Map.of("department", "6000", "startDate", "2026-10-01", "endDate", "2026-11-01")));
        assertEquals(400, invalid.statusCode());
        assertEquals("INVALID_PARAMETERS", json(invalid).path("error").path("code").asText());
        assertTrue(json(invalid).path("error").path("fields").path("endDate").asText().contains("31"));
        assertEquals(415, send("/api/jobs", "POST", "{}", "text/plain").statusCode());
        assertEquals(400, send("/api/jobs", "POST", "{broken", "application/json").statusCode());
        var oversized = send("/api/jobs", "POST", "{\"value\":\"" + "a".repeat(70_000) + "\"}", "application/json");
        assertEquals(413, oversized.statusCode());
        assertEquals("REQUEST_TOO_LARGE", json(oversized).path("error").path("code").asText());
        assertEquals(404, get("/api/jobs/9000000").statusCode());
        assertEquals(400, get("/api/jobs/-1").statusCode());
        assertEquals(400, get("/api/jobs?page=0").statusCode());
        assertEquals(400, post("/api/notifications/read", Map.of("ids", List.of(1.5))).statusCode());
        assertEquals("no-store", ready.headers().firstValue("cache-control").orElseThrow());
        assertEquals("nosniff", ready.headers().firstValue("x-content-type-options").orElseThrow());
    }

    @Test void createsExecutesAndDownloadsReportWithStoredFilename() throws Exception {
        var created = post("/api/jobs", Map.of("reportId", "turnovers", "parameters", Map.of(
            "department", "6000", "account", "03210001234", "startDate", "2026-10-01", "endDate", "2026-10-31")));
        assertEquals(201, created.statusCode());
        long id = json(created).path("id").asLong();
        assertEquals(1, json(created).path("definitionVersion").asInt());
        var engine = context.getBean(ReportExecutionService.class);
        var repository = context.getBean(ReportRepository.class);
        for (int i = 0; i < 100 && !repository.get(id).status().equals("completed"); i++) {
            engine.tick();
            assertNotEquals("failed", repository.get(id).status(), String.valueOf(repository.get(id).error()));
            Thread.sleep(20);
        }
        assertEquals("completed", repository.get(id).status());
        String savedName = "Отчет \"октябрь\".xlsx";
        repository.jdbc().update("UPDATE jobs SET result_metadata=jsonb_set(result_metadata,'{fileName}',to_jsonb(?::text)) WHERE id=?", savedName, id);
        var completed = json(get("/api/jobs/" + id));
        assertEquals(savedName, completed.path("result").path("fileName").asText());
        assertFalse(completed.path("result").has("key"), "Object locations remain server-side");
        assertFalse(completed.path("canRestart").asBoolean());
        assertTrue(completed.path("steps").size() >= 3);

        var download = HTTP.send(HttpRequest.newBuilder(base.resolve("/api/jobs/" + id + "/download")).timeout(Duration.ofSeconds(30)).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, download.statusCode());
        assertEquals(savedName, ContentDisposition.parse(download.headers().firstValue("content-disposition").orElseThrow()).getFilename());
        assertEquals(download.body().length, Long.parseLong(download.headers().firstValue("content-length").orElseThrow()));
        var entries = new ArrayList<String>();
        try (var zip = new ZipInputStream(new ByteArrayInputStream(download.body()))) {
            for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) entries.add(entry.getName());
        }
        assertTrue(entries.contains("xl/worksheets/sheet2.xml"));
        assertEquals(409, post("/api/jobs/" + id + "/restart", Map.of()).statusCode());

        var feed = json(get("/api/notifications"));
        long unread = feed.path("unreadCount").asLong();
        var notification = feed.path("items").get(0);
        assertEquals(id, notification.path("jobId").asLong());
        assertEquals(200, post("/api/notifications/read", Map.of("ids", List.of(notification.path("id").asLong()))).statusCode());
        assertEquals(unread - 1, json(get("/api/notifications")).path("unreadCount").asLong());
    }

    @Test void sourceTrialAndPublicationPreserveQueuedVersionAndDownloadedValues() throws Exception {
        // The author modifies a UUID-scoped report and function in the Compose demo source.
        // Shared business data and the report used by the UI remain untouched.
        String key = "test_" + UUID.randomUUID().toString().replace("-", "");
        String reportId = "operations:" + key;
        String routes = "/api/report-definitions/operations/" + key;
        String sourceUrl = System.getenv("SOURCE_OPERATIONS_URL");
        assertNotNull(sourceUrl, "Run npm run infra:up to prepare the two demo source databases");
        var uri = URI.create(sourceUrl);
        assertTrue(List.of("127.0.0.1", "localhost").contains(uri.getHost()) && uri.getPort() == 5433 &&
            uri.getPath().equals("/operations"), "The authoring scenario requires the local Compose demo on port 5433");
        String jdbc = "jdbc:postgresql://" + uri.getHost() + ":" + uri.getPort() + uri.getRawPath();
        var filter = Map.<String,Object>of("from_date", "2026-11-01", "to_date", "2026-11-01",
            "department", "007", "min_amount", "0.00", "operation_state", "posted");
        try (var owner = DriverManager.getConnection(jdbc, "source_admin", System.getenv("POSTGRES_PASSWORD"));
             var author = owner.createStatement()) {
            try {
                try (var create = owner.prepareStatement("""
                    INSERT INTO reporting.definitions(report_key, version, status, revision, function_name, metadata)
                    SELECT ?, 1, 'published', 1, function_name, metadata FROM reporting.definitions
                    WHERE report_key='summary' AND version=1
                    """)) {
                    create.setString(1, key);
                    assertEquals(1, create.executeUpdate(), "The demo operations migration must have run");
                }
                var published = definition(reportId, 1);
                // Omit operation_state to use PostgreSQL's 'posted' default; an explicit
                // NULL removes that filter. Both submissions use the same generated data.
                var optional = new java.util.LinkedHashMap<>(filter);
                optional.remove("operation_state");
                assertEquals(1, executeAndCount(published, optional));
                optional.put("operation_state", null);
                assertEquals(2, executeAndCount(published, optional));
                optional.put("min_amount", "999999.00");
                assertEquals(0, executeAndCount(published, optional));
                var cloneReply = post(routes + "/1/clone", Map.of());
                assertTrue(cloneReply.statusCode() == 200 || cloneReply.statusCode() == 201, cloneReply.body());
                var draft = json(cloneReply);
                assertEquals(2, draft.path("version").asInt(), draft.toString());
                var edited = JSON.createObjectNode();
                edited.put("revision", draft.path("revision").asInt());
                edited.put("name", "Контроль операций v2");
                edited.put("description", "Тест новой формулы суммы");
                edited.set("fields", draft.path("fields"));
                edited.set("testParameters", draft.path("testParameters"));
                edited.put("nightOnly", false);
                var editReply = send(routes + "/2", "PUT", edited.toString(), "application/json");
                var saved = response(editReply, 200);
                var diff = response(get(routes + "/2/diff"), 200);
                assertEquals(published.path("name"), diff.path("before").path("name"));
                assertEquals(saved.path("name"), diff.path("after").path("name"));

                // The migration creates a version-specific implementation. Switching the draft
                // to that function cannot affect any accepted job for the first definition.
                changeFormula(author, key, 1);
                try (var update = owner.prepareStatement("""
                    UPDATE reporting.definitions SET function_name=?, revision=revision+1
                    WHERE report_key=? AND version=2 AND status='draft'
                    """)) {
                    update.setString(1, key);
                    update.setString(2, key);
                    assertEquals(1, update.executeUpdate());
                }
                draft = definition(reportId, 2);
                var trialRequest = jobRequest(draft, filter, true);
                long trial = response(post("/api/jobs", trialRequest), 201).path("id").asLong();
                String trialsRoute = routes + "/2/trials?revision=" + draft.path("revision").asInt();
                assertEquals(0, response(get(trialsRoute), 200).path("items").size(), "Queued trial is ineligible");
                finishJob(trial);
                assertOperationsWorkbook(trial, "Контроль операций v2", "1001.25");
                var jobs = context.getBean(ReportRepository.class).jdbc();
                jobs.update("UPDATE jobs SET owner_id='another_tester' WHERE id=?", trial);
                var choices = response(get(trialsRoute), 200).path("items");
                assertEquals(1, choices.size());
                var summary = choices.get(0);
                assertEquals(trial, summary.path("id").asLong());
                assertEquals("another_tester", summary.path("ownerId").asText());
                assertEquals(1, summary.path("rowCount").asLong());
                assertFalse(summary.path("completedAt").asText().isBlank());
                assertEquals(4, summary.size(), "Publishers see trial summaries without another tester's data");
                response(get("/api/jobs/" + trial + "/download"), 404);
                assertEquals("STALE_FORM", response(get(routes + "/2/trials?revision=0"), 409).path("error").path("code").asText());
                jobs.update("UPDATE report_access SET role='tester' WHERE actor_id='demo'");
                try {
                    assertEquals("ACCESS_DENIED", response(get(trialsRoute), 403).path("error").path("code").asText());
                } finally {
                    jobs.update("UPDATE report_access SET role='publisher' WHERE actor_id='demo'");
                }

                // A calculation change with the same signature invalidates the successful trial.
                changeFormula(author, key, 2);
                Map<String,Object> publication = Map.of("revision", draft.path("revision").asInt(), "jobId", trial);
                assertEquals("TRIAL_REQUIRED", response(post(routes + "/2/publish", publication), 409)
                    .path("error").path("code").asText());
                assertEquals(0, response(get(trialsRoute), 200).path("items").size(), "Outdated calculation cannot be selected");
                trial = response(post("/api/jobs", trialRequest), 201).path("id").asLong();
                finishJob(trial);
                assertOperationsWorkbook(trial, "Контроль операций v2", "1002.25");
                assertEquals(trial, response(get(trialsRoute), 200).path("items").get(0).path("id").asLong());

                var requestV1 = jobRequest(published, filter, false);
                long queued = response(post("/api/jobs", requestV1), 201).path("id").asLong();
                assertEquals("queued", response(get("/api/jobs/" + queued), 200).path("status").asText());
                publication = Map.of("revision", draft.path("revision").asInt(), "jobId", trial);
                response(post(routes + "/2/publish", publication), 200);
                response(post(routes + "/2/publish", publication), 200);
                assertEquals("STALE_FORM", response(get(trialsRoute), 409).path("error").path("code").asText());
                var stale = response(post("/api/jobs", requestV1), 409);
                assertEquals("STALE_FORM", stale.path("error").path("code").asText());
                finishJob(queued);
                assertOperationsWorkbook(queued, published.path("name").asText(), "1000.25");

                var requestV2 = jobRequest(definition(reportId, 2), filter, false);
                long latest = response(post("/api/jobs", requestV2), 201).path("id").asLong();
                finishJob(latest);
                assertOperationsWorkbook(latest, "Контроль операций v2", "1002.25");
            } finally {
                try (var cleanup = owner.prepareStatement("DELETE FROM reporting.definitions WHERE report_key=?")) {
                    cleanup.setString(1, key);
                    cleanup.executeUpdate();
                }
                author.execute("DROP FUNCTION IF EXISTS reporting." + key + "(date,date,text,text,numeric)");
            }
        }
    }

    private static int executeAndCount(JsonNode definition, Map<String,Object> parameters) throws Exception {
        long id = response(post("/api/jobs", jobRequest(definition, parameters, false)), 201).path("id").asLong();
        finishJob(id);
        return response(get("/api/jobs/" + id), 200).path("result").path("rowCount").asInt(-1);
    }

    private static void changeFormula(java.sql.Statement author, String function, int surcharge) throws Exception {
        author.execute("""
            CREATE OR REPLACE FUNCTION reporting.%s(from_date date, to_date date, department text DEFAULT NULL,
                operation_state text DEFAULT 'posted', min_amount numeric DEFAULT 0)
            RETURNS TABLE(op_date date, branch_code text, account_no text, state_label text, amount numeric)
            LANGUAGE sql STABLE AS $fn$
                SELECT op_date, branch_code, account_no, state_label, amount + %d
                FROM reporting.operations_v1(from_date, to_date, department, operation_state, min_amount)
            $fn$
            """.formatted(function, surcharge));
    }

    private static JsonNode response(HttpResponse<String> response, int expectedStatus) throws Exception {
        assertEquals(expectedStatus, response.statusCode(), response.body());
        return json(response);
    }

    private static JsonNode definition(String reportId, int version) throws Exception {
        var definitions = response(get("/api/report-definitions"), 200).path("items");
        for (var item : definitions) {
            if (reportId.equals(item.path("id").asText()) && version == item.path("version").asInt()) return item;
        }
        throw new AssertionError("Missing source definition " + reportId + " v" + version);
    }

    private static Map<String,Object> jobRequest(JsonNode definition, Map<String,Object> parameters, boolean trial) {
        return Map.of("reportId", definition.path("id").asText(), "definitionVersion", definition.path("version").asInt(),
            "revision", definition.path("revision").asInt(), "parameters", parameters, "trial", trial);
    }

    private static void finishJob(long jobId) throws Exception {
        var engine = context.getBean(ReportExecutionService.class);
        var repository = context.getBean(ReportRepository.class);
        for (int i = 0; i < 12; i++) {
            var job = repository.get(jobId);
            if (job.status().equals("completed")) return;
            assertNotEquals("failed", job.status(), String.valueOf(job.error()));
            engine.tick();
        }
        fail("Job " + jobId + " did not complete");
    }

    /** Check the downloaded worksheet cells, including their Excel types and precision. */
    private static void assertOperationsWorkbook(long jobId, String reportName, String expectedAmount) throws Exception {
        var download = HTTP.send(HttpRequest.newBuilder(base.resolve("/api/jobs/" + jobId + "/download"))
            .timeout(Duration.ofSeconds(30)).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, download.statusCode());
        var sheets = new java.util.HashMap<String,org.w3c.dom.Document>();
        var factory = DocumentBuilderFactory.newInstance();
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        try (var zip = new ZipInputStream(new ByteArrayInputStream(download.body()))) {
            for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                if (entry.getName().startsWith("xl/worksheets/") && entry.getName().endsWith(".xml")) {
                    sheets.put(entry.getName(), factory.newDocumentBuilder().parse(new ByteArrayInputStream(zip.readAllBytes())));
                }
            }
        }
        var parameters = sheets.get("xl/worksheets/sheet1.xml");
        assertTrue(parameters.getDocumentElement().getTextContent().contains(reportName));
        var rows = sheets.get("xl/worksheets/sheet2.xml").getElementsByTagName("row");
        assertEquals(2, rows.getLength(), "Exactly one data row should pass the selected filters");
        var cells = ((Element) rows.item(1)).getElementsByTagName("c");
        assertEquals(5, cells.getLength());
        var date = (Element) cells.item(0);
        assertEquals(Long.toString(ChronoUnit.DAYS.between(LocalDate.of(1899, 12, 30), LocalDate.of(2026, 11, 1))),
            date.getTextContent(), "Native Excel date without time");
        for (var expected : Map.of(1, "007", 2, "100000000000000001", 3, "Проведена").entrySet()) {
            var cell = (Element) cells.item(expected.getKey());
            assertEquals("inlineStr", cell.getAttribute("t"));
            assertEquals(expected.getValue(), cell.getTextContent());
        }
        var amount = (Element) cells.item(4);
        assertNotEquals("inlineStr", amount.getAttribute("t"));
        assertEquals(0, new BigDecimal(expectedAmount).compareTo(new BigDecimal(amount.getTextContent())));
    }

    private static HttpResponse<String> get(String path) throws Exception { return send(path, "GET", null, null); }
    private static HttpResponse<String> post(String path, Map<String, Object> body) throws Exception { return send(path, "POST", JSON.writeValueAsString(body), "application/json"); }
    private static HttpResponse<String> send(String path, String method, String body, String contentType) throws Exception {
        var request = HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofSeconds(30));
        if (contentType != null) request.header("Content-Type", contentType);
        request.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
    private static JsonNode json(HttpResponse<String> response) throws Exception { return JSON.readTree(response.body()); }
}
