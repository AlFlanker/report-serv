package dev.reportserv.catalog;

import dev.reportserv.domain.ApiException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SourceFieldsTest {
    @Test void explicitNullLabelIsOptionalAndMustBeText() {
        var field = new HashMap<String, Object>();
        field.put("key", "department");
        Map<String, Object> metadata = Map.of("name", "Операции", "fields", List.of(field),
            "columns", List.of(Map.of("key", "amount")));
        var inputs = Map.of("department", "text");
        var outputs = Map.of("amount", "numeric");
        var defaults = Set.of("department");
        assertDoesNotThrow(() -> SourceFields.enrich(metadata, inputs, outputs, defaults));

        field.put("nullLabel", "Все подразделения");
        assertDoesNotThrow(() -> SourceFields.enrich(metadata, inputs, outputs, defaults));

        field.put("nullLabel", List.of("ошибка"));
        var error = assertThrows(ApiException.class, () -> SourceFields.enrich(metadata, inputs, outputs, defaults));
        assertTrue(error.getMessage().contains("department.nullLabel"));
    }
}
