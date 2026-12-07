package dev.reportserv.pipeline;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.reportserv.catalog.SourceCatalog;
import dev.reportserv.storage.ReportStorage;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.OutputStream;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Types;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static dev.reportserv.pipeline.ReportPipeline.SourceFormatException;

/** The callable and its arguments come from a versioned, server-side definition. */
@Component
public class PostgresReportReader {
    private final SourceCatalog catalog;
    private final ObjectMapper mapper;

    public PostgresReportReader(SourceCatalog catalog, ObjectMapper mapper) {
        this.catalog = catalog;
        this.mapper = mapper;
    }

    public long write(Map<String,Object> snapshot, Map<String,Object> parameters, OutputStream output) throws IOException {
        JsonNode definition = mapper.valueToTree(snapshot);
        String function = identifier(definition.path("functionName").asText());
        List<String> arguments = new ArrayList<>();
        List<Object> bindings = new ArrayList<>();
        List<StreamingWorkbook.Detail> details = new ArrayList<>();
        details.add(new StreamingWorkbook.Detail("Источник", definition.path("source").asText()));
        details.add(new StreamingWorkbook.Detail("Версия", definition.path("version").asInt()));
        for (var field : definition.path("fields")) {
            String key = field.path("key").asText();
            String label = field.path("label").asText(key);
            if (!parameters.containsKey(key)) {
                details.add(new StreamingWorkbook.Detail(label, "По умолчанию в БД"));
                continue;
            }
            Object value = parameters.get(key);
            arguments.add(identifier(key) + " => CAST(? AS " + sqlType(field.path("sqlType").asText()) + ")");
            bindings.add(value);
            details.add(new StreamingWorkbook.Detail(label, value == null ? "NULL" : value));
        }
        String sql = "SELECT * FROM reporting." + function + "(" + String.join(", ", arguments) + ")";
        try (Connection connection = catalog.open(definition.path("source").asText())) {
            connection.setReadOnly(true);
            connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            connection.setAutoCommit(false);
            if (!catalog.fingerprint(connection, snapshot).equals(definition.path("fingerprint").asText()))
                throw new SourceFormatException("Реализация отчёта изменилась после приёма задания.");
            try (PreparedStatement statement = connection.prepareStatement(sql, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)) {
                statement.setFetchSize(256);
                statement.setQueryTimeout(120);
                for (int i = 0; i < bindings.size(); i++) {
                    statement.setString(i + 1, bindings.get(i) == null ? null : bindings.get(i).toString());
                }
                try (ResultSet rows = statement.executeQuery();
                     JsonGenerator json = mapper.getFactory().createGenerator(output)) {
                    json.disable(JsonGenerator.Feature.AUTO_CLOSE_TARGET);
                    List<Column> columns = columns(rows.getMetaData(), definition.path("columns"));
                    json.writeObject(Map.of("columns", columns.stream().map(Column::header).toList(), "details", details));
                    json.writeRaw('\n');
                    long count = 0;
                    while (rows.next()) {
                        ReportStorage.interrupted();
                        json.writeStartObject();
                        for (var column : columns) {
                            json.writeFieldName(column.key());
                            json.writeObject(column.value(rows));
                        }
                        json.writeEndObject();
                        json.writeRaw('\n');
                        count++;
                    }
                    return count;
                }
            } finally {
                connection.rollback();
            }
        } catch (SQLException e) {
            throw new IOException("Ошибка чтения PostgreSQL, SQLSTATE " + e.getSQLState(), e);
        }
    }

    private static String identifier(String name) throws SourceFormatException {
        if (!name.matches("[a-zA-Z_][a-zA-Z0-9_]{0,62}"))
            throw new SourceFormatException("Некорректное имя функции или аргумента.");
        return "\"" + name + "\"";
    }

    private static String sqlType(String type) throws SourceFormatException {
        return switch (type) {
            case "text", "varchar", "character varying" -> "text";
            case "smallint", "int2" -> "smallint";
            case "integer", "int", "int4" -> "integer";
            case "bigint", "int8" -> "bigint";
            case "numeric", "decimal" -> "numeric";
            case "bool", "boolean" -> "boolean";
            case "date", "uuid" -> type;
            default -> throw new SourceFormatException("Тип аргумента не поддерживается: " + type);
        };
    }

    private record Column(int index, String key, String title, String type) {
        Map<String,Object> header() {
            return Map.of("key", key, "title", title, "type", type, "nullable", true);
        }
        Object value(ResultSet rows) throws SQLException {
            return switch (type) {
                case "date" -> {
                    LocalDate date = rows.getObject(index, LocalDate.class);
                    yield date == null ? null : date.toString();
                }
                case "number" -> rows.getBigDecimal(index);
                case "boolean" -> rows.getObject(index, Boolean.class);
                default -> rows.getString(index);
            };
        }
    }

    private static List<Column> columns(ResultSetMetaData metadata, JsonNode declared) throws SQLException, SourceFormatException {
        Map<String,Integer> indices = new LinkedHashMap<>();
        for (int i = 1; i <= metadata.getColumnCount(); i++) {
            if (indices.put(metadata.getColumnLabel(i), i) != null)
                throw new SourceFormatException("Повторяющееся имя столбца в результате.");
        }
        List<Column> columns = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (JsonNode field : declared) {
            String key = field.path("key").asText();
            Integer index = indices.get(key);
            if (index == null || !seen.add(key)) throw new SourceFormatException("Несовместимый столбец: " + key);
            String type = switch (metadata.getColumnType(index)) {
                case Types.DATE -> "date";
                case Types.BOOLEAN, Types.BIT -> "boolean";
                case Types.TINYINT, Types.SMALLINT, Types.INTEGER, Types.BIGINT, Types.DECIMAL, Types.NUMERIC,
                     Types.FLOAT, Types.REAL, Types.DOUBLE -> "number";
                case Types.CHAR, Types.VARCHAR, Types.LONGVARCHAR -> "string";
                default -> throw new SourceFormatException("Неподдерживаемый тип столбца " + key);
            };
            columns.add(new Column(index, key, field.path("label").asText(key), type));
        }
        if (columns.isEmpty()) throw new SourceFormatException("В определении отсутствуют выводимые столбцы.");
        return columns;
    }
}
