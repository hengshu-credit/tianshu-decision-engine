package com.hengshucredit.rule.server.transfer;

import static org.junit.Assert.*;

import java.util.List;
import java.util.Map;
import org.junit.Test;

public class TransferPageSettingsReviewTest {
    private static TransferPageSettings settings(List<Map<String,Object>> current) {
        return new TransferPageSettings(null, null, null, null, null) {
            @Override List<Map<String,Object>> export(TransferKey key) { return current; }
        };
    }

    @Test public void onlyIncomingChangedScenariosAppearAndNoValuesAreExposed() {
        var stored = settings(List.of(
                Map.of("scenarioName","PASS","requestJson","{ \"a\": 1, \"b\": 2 }"),
                Map.of("scenarioName","SITE-ONLY","status",1)));
        var same = new TransferBundle.Resource("RULE:1", Map.of(), List.of(), List.of(), List.of(),
                List.of(Map.of("scenarioName","PASS","requestJson","{\"b\":2,\"a\":1}")));
        assertTrue(stored.review(same, 2, Map.of()).fields().isEmpty());
        var update = new TransferBundle.Resource("RULE:1", Map.of(), List.of(), List.of(), List.of(),
                List.of(Map.of("scenarioName","PASS","requestJson","{\"a\":4}"), Map.of("scenarioName","OTHER","status",0)));
        var reviewed = stored.review(update, 2, Map.of());
        assertEquals(List.of("更新固定用例 · PASS", "新增固定用例 · OTHER"), reviewed.fields());
        var later = settings(List.of(Map.of("scenarioName","PASS","requestJson","{\"a\":5}")));
        assertNotEquals(reviewed.stamp(), later.review(update, 2, Map.of()).stamp());
    }

    @Test public void compareContextRuleByRemappedId() {
        var incoming = new TransferBundle.Resource("VARIABLE:8", Map.of(), List.of(), List.of(), List.of(),
                List.of(Map.of("code","BASE","contextDefinitionId",7)));
        var current = settings(List.of(Map.of("code","BASE","contextDefinitionId",45)));
        assertTrue(current.review(incoming, 2, Map.of("RULE:7",45L)).fields().isEmpty());
        assertFalse(current.review(incoming, 2, Map.of("RULE:7",46L)).fields().isEmpty());
        assertFalse(current.review(incoming, 2, Map.of()).fields().isEmpty());
    }
}
