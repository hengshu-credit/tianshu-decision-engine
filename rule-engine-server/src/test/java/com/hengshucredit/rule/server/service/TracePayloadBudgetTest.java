package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.model.dto.RuleTraceFrame;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.Assert;
import org.junit.Test;

public class TracePayloadBudgetTest {
    @Test
    public void dropsOnlyPythonDiagnosticsBeforeLosingAnExistingNestedFrame() {
        RuleTraceFrame root = new RuleTraceFrame();
        RuleTraceFrame child = new RuleTraceFrame();
        root.getChildren().add(child);
        child.setModelType("RULE_SET");
        child.getExpressionTrace().add(Map.of("value", "keepExpression"));
        child.getEvents().add(Map.of("type", "RULE_SET_ITEM", "evaluated", true, "hit", true, "ruleCode", "hit"));
        child.getEvents().add(Map.of("type", "MODULE_CALL", "moduleType", "DATABASE",
                "traceSteps", List.of(Map.of("output", "keepDatabase"))));
        Map<String, Object> model = new LinkedHashMap<>(Map.of("type", "MODULE_CALL", "moduleType", "MODEL"));
        child.getEvents().add(model);
        String baseline = TracePayloadBudget.persist(List.of(root), null, 0);
        var diagnostics = new com.hengshucredit.rule.server.service.python.PythonInferenceTrace();
        diagnostics.bind("module", true);
        try (var stage = diagnostics.start("MODEL_INPUT_BIND", "入参映射")) { stage.success(); }
        model.put("traceSteps", diagnostics.steps());
        String compact = TracePayloadBudget.persist(List.of(root), null, baseline.getBytes(StandardCharsets.UTF_8).length);
        Assert.assertEquals(baseline, compact);
        Assert.assertEquals("READY", RuleSetTraceSummary.fromTrace(compact).status());
        Assert.assertTrue(model.containsKey("traceSteps"));
    }

    @Test
    public void keepsSmallPayloadsUnchanged() {
        Assert.assertEquals("{}", TracePayloadBudget.limit("{}", 2));
    }

    @Test
    public void replacesOversizedPayloadWithExplicitTruncationMarker() {
        String result = TracePayloadBudget.limit("{\"value\":\"这是很长的追踪内容\"}", 8);

        Assert.assertTrue(result.contains("\"truncated\":true"));
        Assert.assertTrue(result.contains("originalBytes"));
        Assert.assertTrue(result.contains("maxBytes"));
        Assert.assertTrue(result.contains("请求结果未截断"));
    }
}
