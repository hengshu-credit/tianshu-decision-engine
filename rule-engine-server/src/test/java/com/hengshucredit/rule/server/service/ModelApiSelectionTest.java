package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.model.entity.RuleModel;
import com.hengshucredit.rule.model.entity.RuleModelInputField;
import com.hengshucredit.rule.model.entity.RuleVariable;
import org.junit.Test;
import java.util.List;
import static org.junit.Assert.*;

public class ModelApiSelectionTest {
    private static final String FIXED = """
            {"refType":"EXTERNAL_API","refId":19,"versionMode":"FIXED","versionId":"9007199254740995","versionSource":"BUSINESS_VERSION"}
            """;

    private RuleModelInputField field(String selection) {
        var field = new RuleModelInputField();
        field.setVarId(4L); field.setRefType("VARIABLE");
        field.setSourceOperand("{\"kind\":\"PATH\",\"refType\":\"VARIABLE\",\"refId\":4"
                + (selection == null ? "" : ",\"externalApiVersion\":" + selection) + "}");
        return field;
    }

    private RuleVariable variable(Long id, Long anchor) {
        assertNull(anchor);
        assertEquals(Long.valueOf(4), id);
        var variable = new RuleVariable(); variable.setId(id); variable.setVarSource("API");
        variable.setSourceConfig("{\"apiConfigId\":19}");
        return variable;
    }

    @Test public void selectsByVariableAndApiIdAndRejectsWrongOwnerOrFrozenRecord() {
        assertEquals(new ModelApiSelection(19L, null), ModelApiSelection.read(field(null), this::variable));
        assertEquals(new ModelApiSelection(19L, 9007199254740995L), ModelApiSelection.read(field(FIXED), this::variable));
        for (String bad : List.of(FIXED.replace("BUSINESS_VERSION", "SNAPSHOT"), FIXED.replace(":19", ":18"),
                FIXED.replace("FIXED", "LATEST"), FIXED.replace("9007199254740995", "0")))
            assertThrows(IllegalArgumentException.class, () -> ModelApiSelection.read(field(bad), this::variable));
    }

    @Test public void variableLineAndApiLineResolveIndependently() {
        var input = field(FIXED);
        input.setSourceOperand(input.getSourceOperand().replace("\"refId\":4",
                "\"refId\":4,\"versionMode\":\"FIXED\",\"versionId\":42,\"versionSource\":\"BUSINESS_VERSION\""));
        var selected = ModelApiSelection.read(input, (id, anchor) -> {
            assertEquals(Long.valueOf(42), anchor);
            return variable(id, null);
        });
        assertEquals(new ModelApiSelection(19L, 9007199254740995L), selected);
        input.setSourceOperand(input.getSourceOperand().replaceFirst("BUSINESS_VERSION", "SNAPSHOT"));
        assertThrows(IllegalArgumentException.class, () -> ModelApiSelection.read(input, this::variable));
    }

    @Test public void sameApiCannotSilentlyUseTwoDifferentVersions() {
        var model = new RuleModel(); model.setInputFields(List.of(field(null), field(FIXED)));
        assertThrows(IllegalArgumentException.class, () -> ModelApiSelection.collect(model, this::variable));
    }
}
