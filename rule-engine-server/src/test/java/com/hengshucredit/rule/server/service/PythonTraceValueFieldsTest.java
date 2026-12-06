package com.hengshucredit.rule.server.service;

import com.alibaba.fastjson.JSON;
import com.hengshucredit.rule.model.dto.RuleTraceFrame;
import com.hengshucredit.rule.server.python.protocol.ModelKey;
import com.hengshucredit.rule.server.service.python.PythonInferenceTrace;
import org.junit.Test;
import org.springframework.mock.env.MockEnvironment;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.AbstractMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.*;

public class PythonTraceValueFieldsTest {
    private final ModelKey model = ModelKey.newBuilder().setProjectId("7").setModelId("45").build();

    @Test public void readsOnlyListedKeysAndNeverPublishesOversizeOrNonFiniteNumbers() {
        String config = """
                {"7":{"45":{"outputs":["finite","infinity","nan","longInteger","largeScale","decimal","object","array","unsafe","small","safe","negativeZero"]}}}
                """;
        var policy = policy(config, "");
        Map<String,Object> data = new HashMap<>();
        data.put("finite", 0d); data.put("infinity", Double.POSITIVE_INFINITY); data.put("nan", Float.NaN);
        data.put("longInteger", BigInteger.ONE.shiftLeft(4096)); data.put("largeScale", new BigDecimal(BigInteger.ONE, Integer.MAX_VALUE));
        data.put("decimal", new BigDecimal("0.1234567890123456789012345678901234"));
        data.put("unsafe", 9007199254740993L); data.put("safe", 9007199254740991L);
        data.put("small", new BigDecimal("0.125")); data.put("negativeZero", -0.0);
        data.put("object", Map.of("nested", 99)); data.put("array", List.of(1, 2));
        var lookupOnly = new AbstractMap<String, Object>() {
            @Override public Set<Entry<String,Object>> entrySet() { throw new AssertionError("不可扫描模型报文"); }
            @Override public Object get(Object key) { return data.get(key); }
            @Override public boolean containsKey(Object key) { return data.containsKey(key); }
            @Override public int size() { return 100_000; }
        };
        var counts = policy.summary(model, false, lookupOnly, 100);
        var output = publish(policy, counts);
        var values = output.getJSONObject("selectedValues");
        assertEquals(Set.of("finite", "decimal", "unsafe", "safe", "small", "negativeZero"), values.keySet());
        assertEquals(Map.of("type", "decimal", "exact", "0.1234567890123456789012345678901234"), values.get("decimal"));
        assertEquals(Map.of("type", "integer", "exact", "9007199254740993"), values.get("unsafe"));
        assertEquals(Map.of("type", "decimal", "exact", "-0.0"), values.get("negativeZero"));
        assertEquals(9007199254740991L, values.getLongValue("safe"));
        assertEquals(new BigDecimal("0.125"), values.getBigDecimal("small"));
        assertEquals(100_000, output.getIntValue("fieldCount"));
    }

    private com.alibaba.fastjson.JSONObject publish(PythonTraceValueFields policy, Map<String, Object> counts) {
        var root = new RuleTraceFrame();
        var child = new RuleTraceFrame(); root.getChildren().add(child);
        var trace = new PythonInferenceTrace(); trace.bind("module", true);
        try (var stage = trace.start("PYTHON_INFER", "推理")) { stage.success(); }
        trace.steps().get(0).put("output", counts);
        child.getEvents().add(Map.of("traceSteps", trace.steps()));
        assertFalse(SafeLogJson.toJsonSafely(child).contains("selectedValues"));
        policy.publish(root);
        return JSON.parseObject(SafeLogJson.toJsonSafely(trace.steps().get(0))).getJSONObject("output");
    }

    @Test public void invalidConfigAndUnresolvableSourceMasksOnlyDisableTheOptionalProjection() {
        for (String config : List.of("{bad", "{\"7\":{\"45\":{\"outputs\":[\"score\"]}},\"7\":{}}",
                "{\"7\":{\"45\":{\"outputs\":[1]}}}")) {
            var disabled = policy(config, "");
            assertEquals(Map.of("fieldCount", 1, "bytes", 12), publish(disabled, disabled.summary(model, false, Map.of("score", 7), 12)));
        }
        var masked = policy("{\"7\":{\"45\":{\"outputs\":[\"score\"]}}}", "$.old.input");
        assertEquals(Map.of("fieldCount", 1, "bytes", 12), publish(masked, masked.summary(model, false, Map.of("score", 7), 12)));
    }

    private PythonTraceValueFields policy(String config, String mask) {
        return new PythonTraceValueFields(new MockEnvironment().withProperty("RULE_PYTHON_TRACE_VALUE_FIELDS", config)
                .withProperty("rule-engine.trace.mask-paths", mask));
    }
}
