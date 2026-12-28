package com.hengshucredit.rule.client;

import com.alibaba.fastjson.JSON;
import com.hengshucredit.rule.model.ApiResponse;
import com.hengshucredit.rule.model.PlatformCode;
import com.hengshucredit.rule.model.PlatformException;
import com.sun.net.httpserver.HttpServer;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.springframework.data.redis.connection.RedisConnectionFactory;

import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

public class ClientInputContractTest {
    private HttpServer upstream;
    private RuleEngineClient client;
    private final AtomicInteger minimum = new AtomicInteger(18);
    private final AtomicInteger executions = new AtomicInteger();

    @Before public void setup() throws Exception {
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/api/rule/sync/", exchange -> {
            try (exchange) {
                if (!"GET".equals(exchange.getRequestMethod())) {
                    executions.incrementAndGet();
                    exchange.sendResponseHeaders(405, -1);
                    return;
                }
                String code = exchange.getRequestURI().getPath().substring("/api/rule/sync/".length());
                var validations = List.of(
                        Map.of("id", 1, "validationType", "REQUIRED", "errorMessage", "年龄缺失"),
                        Map.of("id", 2, "validationType", "MIN_VALUE", "validationValue", "" + minimum.get(), "errorMessage", "年龄过小"));
                var inputs = List.of(Map.of("fieldName", "age", "scriptName", "age", "refType", "VARIABLE",
                        "varId", 31, "fieldType", "INTEGER", "validations", validations));
                var root = "ROOT".equals(code);
                var rule = Map.of("ruleCode", code, "projectCode", "P001", "projectId", 1,
                        "definitionId", root ? 1 : 2, "modelType", "SCRIPT", "version", 1,
                        "compiledScript", root ? "return executeRuleById(\"2\");" : "return age + 1;",
                        "inputFields", root ? List.of() : inputs);
                var body = JSON.toJSONBytes(ApiResponse.ok(rule));
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        upstream.start();
        var redis = (RedisConnectionFactory) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{RedisConnectionFactory.class}, (proxy, method, args) -> null);
        client = RuleEngineClient.builder().serverUrl("http://127.0.0.1:" + upstream.getAddress().getPort())
                .connectionFactory(redis).logReportEnabled(false).serverSideExecution(false).build();
    }

    @After public void teardown() {
        client.close();
        upstream.stop(0);
    }

    public static class Query {
        public String getAge() { return "20"; }
    }

    @Test public void typedMapAndObjectUseLocalNumericAdditionAndPreserveOriginalInput() {
        Map<String, Object> immutable = Map.of("age", "20");
        assertEquals(21, client.execute("AGE", immutable).getResult());
        assertEquals("20", immutable.get("age"));
        assertEquals(21, client.execute("AGE", new Query()).getResult());
        assertEquals(0, executions.get());
    }

    @Test public void validationAndTypeErrorsStopExecutionAndFollowRefreshedCatalog() {
        invalid(Map.of("age", 17), "年龄过小");
        invalid(Map.of(), "年龄缺失");
        invalid(Map.of("age", "17.5"), "INTEGER");
        assertEquals(19, client.execute("AGE", Map.of("age", "18")).getResult());
        minimum.set(20);
        client.refreshRule("AGE");
        invalid(Map.of("age", 18), "年龄过小");
        assertEquals(0, executions.get());
    }

    @Test public void childBindsInParentContextWithoutReapplyingOverriddenValidations() {
        assertEquals(18, client.execute("ROOT", Map.of("age", "17")).getResult());
        assertEquals(0, executions.get());
    }

    private void invalid(Map<String, Object> input, String expected) {
        var error = assertThrows(PlatformException.class, () -> client.execute("AGE", input));
        assertEquals(PlatformCode.PARAMETER_INVALID, error.platformStatus());
        assertTrue(error.getDetail(), error.getDetail().contains(expected));
    }
}
