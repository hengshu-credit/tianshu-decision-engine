package com.hengshucredit.rule.client;

import com.hengshucredit.rule.client.cache.CachedRule;
import com.hengshucredit.rule.client.cache.L1MemoryCache;
import com.hengshucredit.rule.client.auth.ProjectClientAuthenticationException;
import com.hengshucredit.rule.client.sync.HttpSyncClient;
import com.hengshucredit.rule.client.log.LogReportTransport;
import com.hengshucredit.rule.client.log.NoOpLogReporter;
import com.hengshucredit.rule.model.dto.RuleResult;
import com.hengshucredit.rule.model.entity.RuleExecutionLog;
import org.junit.Test;
import org.springframework.data.redis.connection.RedisConnectionFactory;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;

public class RuleEngineClientTest {
    @Test public void localExecutionAppliesExternalMappingAfterCanonicalEvaluation() throws Exception {
        RuleEngineClient client = RuleEngineClient.builder().connectionFactory(connectionFactory())
                .projectCode("P001").projectId(1L).logReportEnabled(false).build();
        try {
            var mapping = new com.hengshucredit.rule.model.ExternalCodeMapping(3, true, Map.of(
                    "000000", new com.hengshucredit.rule.model.ExternalCodeMapping.Entry("0000", "已处理"),
                    "201002", new com.hengshucredit.rule.model.ExternalCodeMapping.Entry("E1", "无法执行")));
            setField(client, "codeMapping", mapping);
            L1MemoryCache cache = (L1MemoryCache) getField(client, "l1Cache");
            cache.put(rule("LOCAL", "SCRIPT", "1 + 1"));
            CachedRule remote = rule("REMOTE", "SCRIPT", "1 + 1"); remote.setRequiresServerExecution(true); cache.put(remote);
            var result = client.execute("LOCAL", Map.of());
            assertTrue(result.isSuccess()); assertEquals("0000", result.getCode()); assertEquals("已处理", result.getMessage());
            assertEquals(com.hengshucredit.rule.model.PlatformCode.SUCCESS, result.platformStatus());
            var request = com.hengshucredit.rule.model.RuleExecutionRequest.fromBody(Map.of("params", Map.of()));
            assertEquals("0000", client.executeRequest("LOCAL", request).getCode());
            var error = assertThrows(com.hengshucredit.rule.model.PlatformException.class, () -> client.execute("REMOTE", Map.of()));
            assertEquals("E1", error.getCode()); assertEquals(com.hengshucredit.rule.model.PlatformCode.LOCAL_EXECUTION_UNSUPPORTED, error.platformStatus());
        } finally { client.close(); }
    }

    @Test public void requestTraceSettingAppliesToRootAndChildrenWithoutChangingDefaults() throws Exception {
        RuleEngineClient client = RuleEngineClient.builder().connectionFactory(connectionFactory())
                .projectCode("P001").projectId(1L).traceEnabled(true).logReportEnabled(false).build();
        try {
            L1MemoryCache cache = (L1MemoryCache) getField(client, "l1Cache");
            cache.put(rule("ROOT", "SCRIPT", "executeRule(\"CHILD\")"));
            cache.put(rule("CHILD", "SCRIPT", "1 + 1"));
            var request = com.hengshucredit.rule.model.RuleExecutionRequest.fromBody(Map.of("params", Map.of(), "traceEnabled", false));
            RuleResult result = client.executeRequest("ROOT", request);
            assertTrue(result.getDetail(), result.isSuccess());
            assertNull(result.getTraces());
            org.junit.Assert.assertNotNull(result.getTraceId());
            org.junit.Assert.assertNotNull(client.execute("ROOT", Map.of()).getTraces());
        } finally { client.close(); }
    }

    @Test
    public void explicitKafkaNeverSilentlyFallsBackToHttpAtStartup() {
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> RuleEngineClient.builder().connectionFactory(connectionFactory())
                        .logReportTransport(LogReportTransport.KAFKA).build());
        assertTrue(error.getMessage().contains("KafkaTemplate"));
    }

    @Test
    public void customReporterOverridesTransportWhileDisabledAndRemoteModesUseNoOp() throws Exception {
        RecordingReporter custom = new RecordingReporter();
        RuleEngineClient local = RuleEngineClient.builder().connectionFactory(connectionFactory())
                .logReportTransport(LogReportTransport.KAFKA).logReporter(custom).build();
        RuleEngineClient disabled = RuleEngineClient.builder().connectionFactory(connectionFactory())
                .logReportTransport(LogReportTransport.KAFKA).logReporter(custom).logReportEnabled(false).build();
        RuleEngineClient remote = RuleEngineClient.builder().serverSideExecution(true)
                .logReportTransport(LogReportTransport.KAFKA).logReporter(custom).build();
        try {
            assertSame(custom, getField(local, "logReporter"));
            assertTrue(getField(disabled, "logReporter") instanceof NoOpLogReporter);
            assertTrue(getField(remote, "logReporter") instanceof NoOpLogReporter);
        } finally {
            local.close();
            disabled.close();
            remote.close();
        }
    }

    @Test
    public void disablingExpressionTracePreservesExecutionIdentityInResultAndLog() throws Exception {
        RecordingReporter reporter = new RecordingReporter();
        RuleEngineClient client = RuleEngineClient.builder()
                .connectionFactory(connectionFactory()).projectId(18L)
                .projectCode("EXECUTING_PROJECT").traceEnabled(false)
                .logReporter(reporter).build();
        try {
            ((L1MemoryCache) getField(client, "l1Cache")).put(rule("RULE", "SCRIPT", "1 + 1"));

            RuleResult result = client.execute("RULE", new LinkedHashMap<>());

            assertTrue(com.hengshucredit.rule.core.trace.TraceIdGenerator.isValid(result.getTraceId()));
            assertEquals(result.getTraceId(), reporter.logs.get(0).getTraceId());
            assertNull(result.getTraces());
            assertNull(reporter.logs.get(0).getTraceInfo());
        } finally {
            client.close();
        }
    }

    @Test
    public void globalRuleLogBelongsToExecutingProject() throws Exception {
        RecordingReporter reporter = new RecordingReporter();
        RuleEngineClient client = RuleEngineClient.builder()
                .connectionFactory(connectionFactory())
                .projectCode("EXECUTING_PROJECT").projectId(18L)
                .logReporter(reporter).build();
        try {
            CachedRule global = rule("GLOBAL_RULE", "SCRIPT", "1 + 1");
            global.setProjectCode("GLOBAL");
            ((L1MemoryCache) getField(client, "l1Cache")).put(global);

            assertTrue(client.execute("GLOBAL_RULE", new LinkedHashMap<>()).isSuccess());

            assertEquals("EXECUTING_PROJECT", reporter.logs.get(0).getProjectCode());
        } finally {
            client.close();
        }
    }

    @Test
    public void localExecutionConvertsNestedAllRulesTerminationToSuccess() throws Exception {
        RecordingReporter reporter = new RecordingReporter();
        RedisConnectionFactory connectionFactory = (RedisConnectionFactory) Proxy.newProxyInstance(
                RedisConnectionFactory.class.getClassLoader(),
                new Class<?>[]{RedisConnectionFactory.class},
                (proxy, method, args) -> null);
        RuleEngineClient client = RuleEngineClient.builder()
                .connectionFactory(connectionFactory)
                .logReporter(reporter)
                .projectId(1L)
                .build();

        CachedRule root = rule("ROOT", "RULE_SET", "executeRule(\"CHILD\"); "
                + "setRuntimeValue(\"parentAfterChild\", true)");
        root.setOutputScriptNames(Arrays.asList("decision", "notAssigned"));
        root.setRevisionId(22L);
        root.setArtifactDigest("artifact-digest");
        CachedRule child = rule("CHILD", "FLOW", "setRuntimeValue(\"decision\", \"STOP\"); "
                + "terminateAllRules(); setRuntimeValue(\"childAfterEnd\", true)");
        L1MemoryCache cache = (L1MemoryCache) getField(client, "l1Cache");
        cache.put(root);
        cache.put(child);

        Map<String, Object> values = new LinkedHashMap<>();
        RuleResult result = client.execute("ROOT", values);

        assertTrue(result.getErrorMessage(), result.isSuccess());
        assertEquals("STOP", ((Map<?, ?>) result.getResult()).get("decision"));
        assertTrue(((Map<?, ?>) result.getResult()).containsKey("notAssigned"));
        assertFalse(values.containsKey("parentAfterChild"));
        assertFalse(values.containsKey("childAfterEnd"));
        assertEquals(1, reporter.logs.size());
        assertEquals(Integer.valueOf(1), reporter.logs.get(0).getSuccess());
        assertEquals(Long.valueOf(22L), reporter.logs.get(0).getRevisionId());
        assertEquals("artifact-digest", reporter.logs.get(0).getArtifactDigest());
    }

    @Test
    public void fullSyncReplacesCacheWithAuthoritativeSnapshot() throws Exception {
        RuleEngineClient client = client();
        L1MemoryCache cache = (L1MemoryCache) getField(client, "l1Cache");
        cache.put(rule("obsolete", "SCRIPT", "1"));
        CachedRule current = rule("current", "SCRIPT", "2");
        setField(client, "httpSyncClient", new StubHttpSyncClient(Collections.singletonList(current)));

        invoke(client, "fullSync");

        assertNull(cache.get("obsolete"));
        assertEquals("current", cache.get("current").getRuleCode());
    }

    @Test
    public void failedFullSyncKeepsPreviouslyCachedRules() throws Exception {
        RuleEngineClient client = client();
        L1MemoryCache cache = (L1MemoryCache) getField(client, "l1Cache");
        cache.put(rule("still-available", "SCRIPT", "1"));
        setField(client, "httpSyncClient", new StubHttpSyncClient(null));

        invoke(client, "fullSync");

        assertEquals("still-available", cache.get("still-available").getRuleCode());
    }

    @Test
    public void startIsIdempotentAfterSuccessfulInitialSync() throws Exception {
        RuleEngineClient client = client();
        StubHttpSyncClient syncClient = new StubHttpSyncClient(Collections.emptyList());
        setField(client, "httpSyncClient", syncClient);

        client.start();
        client.start();
        client.close();

        assertEquals(1, syncClient.fetchAllCalls);
    }

    @Test
    public void heartbeatRetriesAfterAuthFailureAndReconcilesFunctionCatalog() throws Exception {
        RuleEngineClient client = client();
        var recovered = new CountDownLatch(1);
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        var catalog = new java.util.concurrent.atomic.AtomicReference<List<com.alibaba.fastjson.JSONObject>>(List.of());
        setField(client, "httpSyncClient", new StubHttpSyncClient(Collections.emptyList()) {
            @Override public List<com.alibaba.fastjson.JSONObject> fetchFunctionsAll() { return catalog.get(); }
            @Override public List<CachedRule> fetchAll() {
                int attempt = attempts.incrementAndGet();
                if (attempt == 2) throw new ProjectClientAuthenticationException("temporary denial");
                return Collections.emptyList();
            }
            @Override public com.hengshucredit.rule.model.ExternalCodeMapping fetchCodeMapping() {
                // 只有规则及函数均已切换后才能观察恢复结果。
                if (attempts.get() > 2) recovered.countDown();
                return com.hengshucredit.rule.model.ExternalCodeMapping.DEFAULT;
            }
        });
        var function = new com.alibaba.fastjson.JSONObject();
        function.put("scope", "GLOBAL");
        function.put("funcCode", "dailyScore");
        function.put("implType", "SCRIPT");
        function.put("implScript", "return 7;");
        catalog.set(List.of(function));
        ((RuleEngineClientConfig) getField(client, "config")).setHeartbeatIntervalMs(40);
        try {
            client.start();
            assertTrue(client.getFunctionRegistrar().hasRemoteFunction("GLOBAL", null, "dailyScore"));
            catalog.set(List.of());
            assertTrue(recovered.await(3, TimeUnit.SECONDS));
            assertFalse(client.getFunctionRegistrar().hasRemoteFunction("GLOBAL", null, "dailyScore"));
            catalog.set(List.of(function));
            client.refreshAll();
            assertTrue(client.getFunctionRegistrar().hasRemoteFunction("GLOBAL", null, "dailyScore"));
        } finally {
            client.close();
        }
    }

    @Test
    public void startRethrowsProjectAuthenticationFailure() throws Exception {
        RuleEngineClient client = client();
        StubHttpSyncClient syncClient = new StubHttpSyncClient(Collections.emptyList());
        syncClient.failure = new ProjectClientAuthenticationException("expired token");
        setField(client, "httpSyncClient", syncClient);

        try {
            client.start();
            fail("Expected authentication failure from initial full sync");
        } catch (ProjectClientAuthenticationException expected) {
            assertTrue(expected.getDetail().contains("expired token"));
        } finally {
            client.close();
        }
    }

    @Test
    public void traceDisabledSuppressesRootAndNestedExpressionTraces() throws Exception {
        RuleEngineClient client = RuleEngineClient.builder()
                .connectionFactory(connectionFactory())
                .projectCode("P001")
                .projectId(1L)
                .traceEnabled(false)
                .logReporter(new RecordingReporter())
                .build();
        L1MemoryCache cache = (L1MemoryCache) getField(client, "l1Cache");
        cache.put(rule("ROOT", "SCRIPT", "executeRule(\"CHILD\")"));
        cache.put(rule("CHILD", "SCRIPT", "1 + 1"));

        RuleResult result = client.execute("ROOT", new LinkedHashMap<>());

        assertTrue(result.getErrorMessage(), result.isSuccess());
        assertNull(result.getTraces());
    }

    @Test
    public void disabledLogReportingOverridesExternalReporterForMapAndPojo() throws Exception {
        RecordingReporter reporter = new RecordingReporter();
        RuleEngineClient client = RuleEngineClient.builder()
                .connectionFactory(connectionFactory())
                .projectId(1L)
                .logReportEnabled(false)
                .logReporter(reporter)
                .build();
        L1MemoryCache cache = (L1MemoryCache) getField(client, "l1Cache");
        cache.put(rule("LOCAL", "SCRIPT", "1 + 1"));

        for (Object params : Arrays.asList(new LinkedHashMap<>(), new Query())) {
            RuleResult result = client.execute("LOCAL", params);
            assertTrue(result.getErrorMessage(), result.isSuccess());
            assertEquals(2, ((Number) result.getResult()).intValue());
            assertNull("关闭日志时不能调用外部 reporter", reporter.logs);
        }
        client.close();
    }

    @Test
    public void remoteExecutionForwardsTraceSettingForMapAndPojo() throws Exception {
        com.sun.net.httpserver.HttpServer server = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        java.util.concurrent.atomic.AtomicReference<com.alibaba.fastjson.JSONObject> request =
                new java.util.concurrent.atomic.AtomicReference<>();
        server.createContext("/api/rule/sync/execute/REMOTE", exchange -> {
            request.set(com.alibaba.fastjson.JSON.parseObject(new String(
                    exchange.getRequestBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)));
            byte[] response = "{\"code\":\"000000\",\"message\":\"成功\",\"success\":true,\"data\":{\"success\":true,\"result\":2}}"
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            for (boolean enabled : new boolean[]{false, true}) {
                RuleEngineClient client = RuleEngineClient.builder()
                        .connectionFactory(connectionFactory())
                        .serverUrl("http://127.0.0.1:" + server.getAddress().getPort())
                        .appName("business-service")
                        .serverSideExecution(true)
                        .traceEnabled(enabled)
                        .logReportEnabled(false)
                        .build();
                try {
                    RuleResult mapResult = client.execute("REMOTE", Collections.singletonMap("age", 18));
                    assertTrue(mapResult.getErrorMessage(), mapResult.isSuccess());
                    assertEquals(Boolean.valueOf(enabled), request.get().get("traceEnabled"));
                    assertEquals("business-service", request.get().getString("clientAppName"));
                    assertEquals(18, request.get().getJSONObject("params").getIntValue("age"));
                    RuleResult pojoResult = client.execute("REMOTE", new Query());
                    assertTrue(pojoResult.getErrorMessage(), pojoResult.isSuccess());
                    assertEquals(Boolean.valueOf(enabled), request.get().get("traceEnabled"));
                    assertEquals(18, request.get().getJSONObject("params").getIntValue("age"));
                } finally {
                    client.close();
                }
            }
        } finally {
            server.stop(0);
        }
    }

    public static class Query {
        public int getAge() { return 18; }
    }

    @Test
    public void reporterFailureDoesNotChangeSuccessfulRuleResult() throws Exception {
        RuleEngineClient client = RuleEngineClient.builder()
                .connectionFactory(connectionFactory())
                .projectId(1L)
                .logReporter(logs -> { throw new IllegalStateException("reporter unavailable"); })
                .build();
        L1MemoryCache cache = (L1MemoryCache) getField(client, "l1Cache");
        cache.put(rule("LOCAL", "SCRIPT", "1 + 1"));

        RuleResult result = client.execute("LOCAL", new LinkedHashMap<>());

        assertTrue(result.getErrorMessage(), result.isSuccess());
        assertEquals(2, ((Number) result.getResult()).intValue());
    }

    @Test
    public void clientDoesNotStartOrCloseExternallyManagedReporter() throws Exception {
        LifecycleRecordingReporter reporter = new LifecycleRecordingReporter();
        RuleEngineClient client = RuleEngineClient.builder()
                .connectionFactory(connectionFactory())
                .logReporter(reporter)
                .build();

        invoke(client, "startOwnedLogReporter");
        client.close();

        assertEquals(0, reporter.startCalls);
        assertEquals(0, reporter.closeCalls);
    }

    @Test
    public void closeDuringInitialSyncCannotLeaveSchedulerRunning() throws Exception {
        RuleEngineClient client = client();
        BlockingHttpSyncClient syncClient = new BlockingHttpSyncClient();
        setField(client, "httpSyncClient", syncClient);
        Thread starter = new Thread(client::start);
        starter.start();
        assertTrue(syncClient.fetchAllEntered.await(2, TimeUnit.SECONDS));

        Thread closer = new Thread(client::close);
        closer.start();
        syncClient.allowFetchAll.countDown();
        starter.join(6000);
        closer.join(6000);

        assertFalse(starter.isAlive());
        assertFalse(closer.isAlive());
        assertNull(getField(client, "scheduler"));
    }

    @Test
    public void concurrentStartsPerformOnlyOneInitialSyncAndCreateOneScheduler() throws Exception {
        RuleEngineClient client = client();
        BlockingHttpSyncClient syncClient = new BlockingHttpSyncClient();
        setField(client, "httpSyncClient", syncClient);
        Thread first = new Thread(client::start);
        Thread second = new Thread(client::start);
        first.start();
        assertTrue(syncClient.fetchAllEntered.await(2, TimeUnit.SECONDS));
        second.start();
        syncClient.allowFetchAll.countDown();
        first.join(6000);
        second.join(6000);

        assertFalse(first.isAlive());
        assertFalse(second.isAlive());
        assertEquals(1, syncClient.fetchAllCalls);
        assertTrue(getField(client, "scheduler") instanceof java.util.concurrent.ScheduledExecutorService);
        client.close();
    }

    @Test
    public void concurrentColdRuleExecutionUsesOneRemoteLoad() throws Exception {
        RuleEngineClient client = RuleEngineClient.builder()
                .connectionFactory(connectionFactory())
                .projectId(1L)
                .logReporter(new RecordingReporter())
                .build();
        BlockingRuleHttpSyncClient syncClient = new BlockingRuleHttpSyncClient(rule("COLD", "SCRIPT", "1 + 1"));
        setField(client, "httpSyncClient", syncClient);
        int workers = 8;
        java.util.concurrent.ExecutorService executor = java.util.concurrent.Executors.newFixedThreadPool(workers);
        CountDownLatch ready = new CountDownLatch(workers);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<java.util.concurrent.Future<RuleResult>> futures = new java.util.ArrayList<>();
            for (int i = 0; i < workers; i++) {
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    start.await(2, TimeUnit.SECONDS);
                    return client.execute("COLD", new LinkedHashMap<>());
                }));
            }
            assertTrue(ready.await(2, TimeUnit.SECONDS));
            start.countDown();
            assertTrue(syncClient.fetchRuleEntered.await(2, TimeUnit.SECONDS));
            syncClient.allowFetchRule.countDown();
            for (java.util.concurrent.Future<RuleResult> future : futures) {
                assertTrue(future.get(3, TimeUnit.SECONDS).isSuccess());
            }
            assertEquals(1, syncClient.fetchRuleCalls);
        } finally {
            syncClient.allowFetchRule.countDown();
            executor.shutdownNow();
            client.close();
        }
    }

    private CachedRule rule(String code, String modelType, String script) {
        CachedRule rule = new CachedRule();
        rule.setRuleCode(code);
        rule.setProjectCode("P001");
        rule.setModelType(modelType);
        rule.setCompiledScript(script);
        rule.setVersion(1);
        return rule;
    }

    private Object getField(Object target, String fieldName) throws Exception {
        Field field = target.getClass().getDeclaredField(fieldName);
        field.setAccessible(true);
        return field.get(target);
    }

    private void setField(Object target, String fieldName, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(fieldName);
        field.setAccessible(true);
        field.set(target, value);
    }

    private void invoke(Object target, String methodName) throws Exception {
        java.lang.reflect.Method method = target.getClass().getDeclaredMethod(methodName);
        method.setAccessible(true);
        method.invoke(target);
    }

    private RuleEngineClient client() {
        return RuleEngineClient.builder()
                .connectionFactory(connectionFactory())
                .logReporter(new RecordingReporter())
                .build();
    }

    private RedisConnectionFactory connectionFactory() {
        return (RedisConnectionFactory) Proxy.newProxyInstance(
                RedisConnectionFactory.class.getClassLoader(),
                new Class<?>[]{RedisConnectionFactory.class},
                (proxy, method, args) -> null);
    }

    private static class StubHttpSyncClient extends HttpSyncClient {
        private final List<CachedRule> rules;
        private RuntimeException failure;
        protected int fetchAllCalls;

        private StubHttpSyncClient(List<CachedRule> rules) {
            super("http://localhost", 1000);
            this.rules = rules;
        }

        @Override public List<com.alibaba.fastjson.JSONObject> fetchFunctionsAll() { return List.of(); }

        @Override
        public List<CachedRule> fetchAll() {
            fetchAllCalls++;
            if (failure != null) throw failure;
            return rules;
        }
    }

    private static class BlockingHttpSyncClient extends StubHttpSyncClient {
        private final CountDownLatch fetchAllEntered = new CountDownLatch(1);
        private final CountDownLatch allowFetchAll = new CountDownLatch(1);

        private BlockingHttpSyncClient() {
            super(Collections.emptyList());
        }

        @Override
        public List<CachedRule> fetchAll() {
            fetchAllEntered.countDown();
            try {
                if (!allowFetchAll.await(2, TimeUnit.SECONDS)) {
                    throw new AssertionError("Initial sync release timed out");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
            return super.fetchAll();
        }
    }

    private static class BlockingRuleHttpSyncClient extends StubHttpSyncClient {
        private final CachedRule rule;
        private final CountDownLatch fetchRuleEntered = new CountDownLatch(1);
        private final CountDownLatch allowFetchRule = new CountDownLatch(1);
        private int fetchRuleCalls;

        private BlockingRuleHttpSyncClient(CachedRule rule) {
            super(Collections.emptyList());
            this.rule = rule;
        }

        @Override
        public CachedRule fetchRule(String ruleCode) {
            fetchRuleCalls++;
            fetchRuleEntered.countDown();
            try {
                if (!allowFetchRule.await(2, TimeUnit.SECONDS)) {
                    throw new AssertionError("Rule load release timed out");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
            return rule;
        }
    }

    private static class RecordingReporter implements com.hengshucredit.rule.client.log.ExecutionLogReporter {
        private List<RuleExecutionLog> logs;

        @Override
        public void report(List<RuleExecutionLog> logs) {
            this.logs = logs;
        }
    }

    private static class LifecycleRecordingReporter extends RecordingReporter {
        private int startCalls;
        private int closeCalls;

        @Override
        public void start() {
            startCalls++;
        }

        @Override
        public void close() {
            closeCalls++;
        }
    }
}
