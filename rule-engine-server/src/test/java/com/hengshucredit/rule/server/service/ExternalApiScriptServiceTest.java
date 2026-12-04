package com.hengshucredit.rule.server.service;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.TypeReference;
import com.alibaba.qlexpress4.Express4Runner;
import com.hengshucredit.rule.model.entity.RuleFunction;
import org.junit.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;

public class ExternalApiScriptServiceTest {

    private final ExternalApiScriptService service = new ExternalApiScriptService();

    @Test
    public void scriptEditorCatalogMatchesRegisteredRuntimeFunctions() throws Exception {
        Path file = Path.of("../rule-engine-web/src/utils/externalApiScriptFunctions.json");
        Map<String, List<String>> editor = JSON.parseObject(Files.readString(file), new TypeReference<Map<String, List<String>>>() {});
        Map<String, List<String>> expected = new TreeMap<>();
        Express4Runner runner = (Express4Runner) ReflectionTestUtils.getField(service, "runner");
        assertNotNull(runner);
        for (RuleFunction fn : BuiltinFunctionCatalog.definitions()) {
            if (runner.getFunction(fn.getFuncCode()) != null) {
                expected.put(fn.getFuncCode(), List.of(fn.getFuncName(), fn.getReturnType()));
            }
        }
        Map<Class<?>, String> returnTypes = Map.of(String.class, "STRING", long.class, "LONG", Object.class, "OBJECT");
        for (Method method : ExternalApiScriptFunctions.class.getDeclaredMethods()) {
            String code = method.getName();
            if (!code.startsWith("api") || runner.getFunction(code) == null) continue;
            List<String> declaration = editor.get(code);
            assertNotNull(code, declaration);
            assertFalse(code, declaration.get(0).isBlank());
            expected.put(code, List.of(declaration.get(0), returnTypes.get(method.getReturnType())));
        }
        assertEquals(expected, editor);
    }

    @Test public void apiScriptsCannotStartHiddenNetworkCalls() {
        org.junit.Assert.assertThrows(IllegalArgumentException.class, () -> service.executeRequest(
                "imageToBase64(\"http://127.0.0.1:1/must-not-request\", 1000)", context()));
    }

    @Test
    @SuppressWarnings("unchecked")
    public void requestScriptCanMutateBodyHeadersAndQuery() {
        Map<String, Object> context = context();
        String script = "apiPut(body, \"sign\", apiMd5(mapGet(vars, \"appSecret\") + mapGet(body, \"mobile\")));"
                + "apiPut(headers, \"TIMESTAMP\", toStringValue(nowMillis));"
                + "apiPut(query, \"requestId\", requestId); body";

        Object result = service.executeRequest(script, context);

        Map<String, Object> body = (Map<String, Object>) result;
        assertEquals("c888ff3678a603e85898f9dae73a2782", body.get("sign"));
        assertEquals("1700000000000", ((Map<?, ?>) context.get("headers")).get("TIMESTAMP"));
        assertEquals("req-001", ((Map<?, ?>) context.get("query")).get("requestId"));
    }

    @Test
    public void nonNullScriptResultReplacesCurrentBody() {
        Map<String, Object> context = context();

        Object result = service.executeResponse("_result = newMap(); _result = mapPut(_result, \"score\", 720); _result", context);

        assertEquals(720, ((Number) ((Map<?, ?>) result).get("score")).intValue());
    }

    @Test
    public void scriptFailureDoesNotLeakConfiguredSecret() {
        Map<String, Object> context = context();
        String secret = String.valueOf(((Map<?, ?>) context.get("vars")).get("appSecret"));
        try {
            service.executeRequest("apiTripleDesEncryptBase64(\"payload\", mapGet(vars, \"appSecret\"))", context);
        } catch (IllegalArgumentException e) {
            assertFalse(e.getMessage().contains(secret));
            return;
        }
        throw new AssertionError("expected request script to fail");
    }

    @Test
    public void scriptVariablesAreParsedWithoutChangingNames() {
        String config = "{\"scriptVariables\":["
                + "{\"name\":\"appKey\",\"value\":{\"kind\":\"LITERAL\",\"valueType\":\"STRING\",\"value\":\"A001\"},\"sensitive\":false},"
                + "{\"name\":\"secret_key\",\"value\":{\"kind\":\"LITERAL\",\"valueType\":\"STRING\",\"value\":\"S001\"},\"sensitive\":true}]}";

        assertEquals(new LinkedHashMap<String, Object>() {{
            put("appKey", "A001");
            put("secret_key", "S001");
        }}, ExternalApiAuthConfig.resolveVariables(config, Map.of(), Map.of()));
    }

    private Map<String, Object> context() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("mobile", "13800138000");
        Map<String, Object> vars = new LinkedHashMap<>();
        vars.put("appSecret", "secret-123");
        Map<String, Object> context = new LinkedHashMap<>();
        context.put("input", new LinkedHashMap<>());
        context.put("body", body);
        context.put("headers", new LinkedHashMap<>());
        context.put("query", new LinkedHashMap<>());
        context.put("vars", vars);
        context.put("token", "");
        context.put("endpoint", "/score");
        context.put("method", "POST");
        context.put("nowMillis", 1700000000000L);
        context.put("requestId", "req-001");
        context.put("allowed", Arrays.asList("body", "headers", "query"));
        return context;
    }
}
