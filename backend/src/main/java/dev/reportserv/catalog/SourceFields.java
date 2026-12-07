package dev.reportserv.catalog;

import dev.reportserv.domain.ApiException;
import dev.reportserv.domain.ReportCatalog;
import java.util.*;

final class SourceFields {
    private SourceFields() {}

    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> objects(Object content, String key) {
        if (!(content instanceof List<?> list) || list.stream().anyMatch(v -> !(v instanceof Map<?, ?>))) {
            throw SourceCatalog.invalid("Ожидается список объектов: " + key);
        }
        return (List<Map<String, Object>>) content;
    }

    static void enrich(Map<String, Object> metadata, Map<String, String> inputs, Map<String, String> outputs, Set<String> defaults) {
        if (!(metadata.get("name") instanceof String name) || name.isBlank()) throw SourceCatalog.invalid("Введите название отчёта.");
        var keys = new HashSet<String>();
        for (var field : objects(metadata.get("fields"), "fields")) {
            Object raw = field.get("key");
            if (!(raw instanceof String key) || !inputs.containsKey(key) || !keys.add(key))
                throw SourceCatalog.invalid("Некорректный или повторяющийся параметр " + raw);
            String sqlType = inputs.get(key);
            String inferred = switch (sqlType) {
                case "text", "character varying", "uuid" -> "text";
                case "integer", "smallint", "bigint" -> "integer";
                case "numeric" -> "decimal";
                case "date", "boolean" -> sqlType;
                default -> throw SourceCatalog.invalid("Неподдерживаемый тип аргумента " + key);
            };
            field.put("sqlType", sqlType);
            field.put("hasSqlDefault", defaults.contains(key));
            field.putIfAbsent("type", inferred);
            field.putIfAbsent("label", key);
            field.putIfAbsent("required", !defaults.contains(key));
            if (!(field.get("required") instanceof Boolean) || !(field.get("label") instanceof String label) || label.isBlank()) {
                throw SourceCatalog.invalid("Проверьте настройки поля " + key);
            }
            if (field.get("nullLabel") != null && !(field.get("nullLabel") instanceof String)) {
                throw SourceCatalog.invalid("Подпись пустого значения " + key + ".nullLabel должна быть строкой.");
            }
            if ("select".equals(field.get("type"))) {
                if (!inferred.equals("text")) throw SourceCatalog.invalid("Список выбора требует текстового аргумента: " + key);
                var choices = new HashSet<String>();
                for (var option : objects(field.get("options"), key + ".options")) {
                    if (!(option.get("value") instanceof String value) || !choices.add(value) || 
                        !(option.get("label") instanceof String)) throw SourceCatalog.invalid("Проверьте справочник поля " + key);
                }
            } else if (!inferred.equals(field.get("type"))) throw SourceCatalog.invalid("Тип поля не совпадает с PostgreSQL: " + key);
        }
        if (!inputs.keySet().equals(keys)) throw SourceCatalog.invalid("Укажите все входные аргументы " + inputs.keySet());
        var columns = objects(metadata.get("columns"), "columns");
        if (columns.isEmpty()) throw SourceCatalog.invalid("Добавьте колонки результата.");
        var seen = new HashSet<>();
        for (var column : columns) {
            Object key = column.get("key");
            if (!outputs.containsKey(key) || !seen.add(key)) throw SourceCatalog.invalid("Не найдена колонка " + key);
        }
        for (var rule : objects(metadata.getOrDefault("rules", List.of()), "rules")) {
            if (!"dateOrder".equals(rule.get("type"))) throw SourceCatalog.invalid("Неизвестное правило " + rule.get("key"));
            for (String property : List.of("from", "to")) {
                Object field = rule.get(property);
                if (!"date".equals(inputs.get(field))) throw SourceCatalog.invalid("Правило " + rule.get("key") + ": проверьте поле " + field);
            }
        }
    }

    static Map<String, Object> validate(Map<String, Object> snapshot, Map<?, ?> values) {
        Map<String, Object> result = new LinkedHashMap<>();
        Map<String, String> errors = new LinkedHashMap<>();
        Set<String> keys = new HashSet<>();
        for (var field : objects(snapshot.get("fields"), "fields")) {
            String key = (String)field.get("key");
            keys.add(key);
            boolean present = values.containsKey(key);
            Object value = values.get(key);
            if (value == null) {
                boolean required = Boolean.TRUE.equals(field.get("required"));
                if (!present && !required && Boolean.TRUE.equals(field.get("hasSqlDefault"))) continue;
                if (required || Boolean.FALSE.equals(field.get("nullable"))) errors.put(key, "Укажите значение.");
                else result.put(key, null);
                continue;
            }
            String text = value.toString();
            boolean valid = switch ((String)field.get("type")) {
                case "boolean" -> value instanceof Boolean;
                case "date" -> ReportCatalog.isDate(value);
                case "select" -> objects(field.get("options"), "options").stream().anyMatch(o -> value.equals(o.get("value")));
                case "integer" -> integer(text, (String)field.get("sqlType"));
                case "decimal" -> text.length() <= 120 && text.matches("-?[0-9]+(\\.[0-9]+)?");
                case "text" -> value instanceof String && !text.isBlank() && text.length()<= 8192;
                default -> false;
            };
            if (!valid) errors.put(key, "Проверьте формат или выберите значение из списка.");
            else result.put(key, value);
        }
        for (Object key : values.keySet()) if (!keys.contains(key)) errors.put(String.valueOf(key), "Неизвестный параметр.");
        for (var rule : objects(snapshot.getOrDefault("rules", List.of()), "rules")) {
            if (result.get(rule.get("from")) instanceof String start && result.get(rule.get("to")) instanceof String end && start.compareTo(end)>0)
                errors.put((String)rule.get("to"), "Дата окончания должна быть не раньше даты начала.");
        }
        if (!errors.isEmpty()) throw new ApiException(400, "INVALID_PARAMETERS", "Проверьте параметры отчёта.", errors);
        return result;
    }

    private static boolean integer(String text, String type) {
        if (text.length()>20 || !text.matches("-?[0-9]+")) return false;
        try {
            long value = Long.parseLong(text);
            return switch (type) {
                case "smallint" -> (short)value == value;
                case "integer" -> (int)value == value;
                default -> true;
            };
        } catch (NumberFormatException ex) { return false; }
    }
}
