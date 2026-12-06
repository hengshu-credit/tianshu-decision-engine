package com.hengshucredit.rule.server.service;

import com.alibaba.fastjson.JSON;
import com.google.protobuf.ByteString;
import com.hengshucredit.rule.model.dto.RuleResult;
import com.hengshucredit.rule.model.dto.RuleTraceFrame;
import com.hengshucredit.rule.model.entity.RuleModel;
import com.hengshucredit.rule.model.entity.RuleModelInputField;
import com.hengshucredit.rule.model.entity.RuleRuntimeCallLog;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.artifact.Sha256Digests;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.*;

/** 经过现有规则帧、变量映射、签名模型、真实 gRPC 传输、输出转换及写回，不用测试代码拼接追踪。 */
public class PythonRuleTraceTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();
    private PythonTraceValueFields traceFields;

    @Test public void recordsOnlyThisAttemptAndPreservesLegacyDisabledAndFailedExecutions() throws Exception {
        try (var remote = new PythonRuntimeFixture(temporary.newFolder("runtime").toPath(), 2)) {
            var service = new RuleModelService();
            ReflectionTestUtils.setField(service, "pythonRuntime", remote.client);
            var model = new RuleModel();
            model.setId(45L); model.setProjectId(7L); model.setModelCode("testModel");
            model.setModelFormat("PYTHON_PACKAGE"); model.setModelContent("frozen synthetic model");
            model.setCurrentVersion(2);
            var field = new RuleModelInputField(); field.setFieldName("age");
            model.setInputFields(List.of(field)); model.setOutputFields(List.of());
            byte[] content = "def score(x): return {'score': 7}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            model.setModelDigest(Sha256Digests.bytes(content));
            model.setModelConfig(CanonicalJson.write(remote.client.prepare(model, "main.py", content, PythonRuntimeFixture.controls())));

            List<RuleRuntimeCallLog> logs = java.util.Collections.synchronizedList(new ArrayList<>());
            var resolver = new VariableSourceResolver();
            ReflectionTestUtils.setField(resolver, "ruleModelService", service);
            ReflectionTestUtils.setField(resolver, "runtimeTraceService", new RuntimeTraceService());
            ReflectionTestUtils.setField(resolver, "runtimeCallLogService", new RuleRuntimeCallLogService() {
                @Override public void safeSave(RuleRuntimeCallLog log) { logs.add(log); }
            });
            remote.diagnostics = request -> ByteString.copyFrom(CanonicalJson.writeBytes(Map.of(
                    "traceId", request.getTraceId(), "taskId", request.getTaskId(), "attemptId", request.getAttemptId(),
                    "stages", List.of(Map.of("stage", "WORKER_EXECUTE", "outcome", remote.outcome, "elapsedMs", 3,
                            "outputBytes", 11, "payload", "never-log-me")))));
            RuleResult result = run(resolver, model, true, false);
            assertEquals(Map.of("score", 7), result.getResult());
            var frame = (RuleTraceFrame) result.getTraces().get(0);
            assertFalse("应保留 QLExpress 执行产生的表达式节点", frame.getExpressionTrace().isEmpty());
            assertEquals(1, frame.getEvents().size());
            var event = JSON.parseObject(SafeLogJson.toJsonSafely(frame.getEvents().get(0)));
            assertEquals(frame.getTraceId(), event.getString("ruleTraceId"));
            assertEquals(remote.inferred.getTraceId(), event.getString("traceId"));
            var steps = event.getJSONArray("traceSteps");
            assertEquals(List.of("MODEL_INPUT_BIND", "PYTHON_INFER", "MODEL_OUTPUT_MAP", "MODEL_WRITEBACK"),
                    steps.stream().map(x -> ((Map<?, ?>) x).get("type")).toList());
            var rpc = steps.getJSONObject(1);
            assertEquals(remote.inferred.getTaskId(), rpc.getString("taskId"));
            assertEquals(remote.inferred.getAttemptId(), rpc.getString("attemptId"));
            assertEquals("SUCCESS", rpc.getString("status"));
            assertTrue(rpc.getLongValue("durationMs") >= 0);
            var worker = rpc.getJSONArray("children").getJSONObject(0);
            assertEquals("WORKER_EXECUTE", worker.getString("type"));
            assertEquals(3, worker.getLongValue("durationMs"));
            assertEquals(11, worker.getJSONObject("output").getIntValue("bytes"));
            assertFalse(steps.toString().contains("never-log-me"));
            assertFalse(steps.toString().contains("private-input"));
            assertEquals(remote.inferred.getTraceId(), logs.get(0).getTraceId());
            assertTrue(logs.get(0).getTraceSteps().contains("WORKER_EXECUTE"));

            remote.outcome = "TIMEOUT";
            RuleResult failed = run(resolver, model, true, true);
            var failureEvent = JSON.parseObject(SafeLogJson.toJsonSafely(((RuleTraceFrame) failed.getTraces().get(0)).getEvents().get(0)));
            assertEquals("FAILED", failureEvent.getString("status"));
            var failedRpc = failureEvent.getJSONArray("traceSteps").getJSONObject(1);
            assertEquals("TIMEOUT", failedRpc.getString("outcome"));
            assertEquals("FAILED", failedRpc.getJSONArray("children").getJSONObject(0).getString("status"));
            assertNotEquals(rpc.getString("taskId"), failedRpc.getString("taskId"));
            assertNotEquals(rpc.getString("attemptId"), failedRpc.getString("attemptId"));

            remote.outcome = "SUCCESS";
            remote.diagnostics = ignored -> ByteString.EMPTY;
            var legacy = run(resolver, model, true, false);
            var oldEvent = JSON.parseObject(SafeLogJson.toJsonSafely(((RuleTraceFrame) legacy.getTraces().get(0)).getEvents().get(0)));
            assertFalse(oldEvent.getJSONArray("traceSteps").getJSONObject(1).containsKey("children"));
            assertEquals(Map.of("score", 7), legacy.getResult());

            for (String bad : List.of("{bad", "{\"taskId\":\"some-other-attempt\",\"stages\":[]}", "x".repeat(9000))) {
                remote.diagnostics = ignored -> ByteString.copyFromUtf8(bad);
                assertEquals(Map.of("score", 7), run(resolver, model, true, false).getResult());
            }
            RuleResult disabled = run(resolver, model, false, false);
            assertNull(disabled.getTraces());
            assertFalse(remote.inferred.getIncludeStageSummary());
            assertEquals(Map.of("score", 7), disabled.getResult());
            assertEquals(7, remote.inferenceCalls.get());
            assertEquals(7, logs.size());
            assertEquals("MODEL_EXECUTE", logs.get(6).getActionType());
            assertEquals(remote.inferred.getTraceId(), logs.get(6).getTraceId());
            assertNull(logs.get(6).getTraceSteps());
            checkConcurrentFrames(remote, resolver, model);
            assertEquals(9, logs.size());
            assertEquals(9, remote.inferenceCalls.get());
            remote.diagnostics = ignored -> ByteString.EMPTY;
            checkValueProjection(remote, resolver, model, logs);
        }
    }

    private void checkValueProjection(PythonRuntimeFixture remote, VariableSourceResolver resolver,
                                      RuleModel model, List<RuleRuntimeCallLog> logs) {
        String allow = "{\"7\":{\"45\":{\"inputs\":[\"known\",\"nullable\",\"age\",\"enabled\",\"missing\",\"nested\"],"
                + "\"outputs\":[\"score\"]}}}";
        var supplied = new LinkedHashMap<String, Object>();
        supplied.put("known", 16); supplied.put("nullable", null); supplied.put("enabled", false);
        supplied.put("age", "private-input"); supplied.put("nested", Map.of("credential", 33));
        supplied.put("unlisted", 91);
        configure(remote, allow.replace("\"7\"", "\"8\""), "");
        var otherProject = run(resolver, model, true, false, supplied);
        assertFalse(rpc(otherProject).toString().contains("selectedValues"));

        configure(remote, allow, "");
        var oldRuntime = run(resolver, model, true, false, supplied);
        var rpc = rpc(oldRuntime);
        var selected = rpc.getJSONObject("input").getJSONObject("selectedValues");
        assertEquals(Set.of("known", "nullable", "enabled"), selected.keySet());
        assertNull(selected.get("nullable"));
        assertEquals(false, selected.get("enabled"));
        assertEquals(16, selected.get("known"));
        assertEquals(Map.of("score", 7), rpc.getJSONObject("output").get("selectedValues"));
        assertFalse(rpc.containsKey("children"));
        var log = logs.get(logs.size() - 1);
        assertFalse(log.getTraceSteps().contains("selectedValues"));
        assertFalse(log.getRequestBody().contains("known"));
        assertFalse(log.getResponseBody().contains("score"));

        String precise = "$[0].events[*].traceSteps[*].output.selectedValues.score";
        configure(remote, allow, precise);
        RuleResult masked = run(resolver, model, true, false, supplied);
        assertEquals("******", rpc(masked).getJSONObject("output").getJSONObject("selectedValues").get("score"));
        String persisted = TracePayloadBudget.persist(masked.getTraces(), precise, 0);
        assertTrue(persisted.contains("\"nullable\":null"));
        assertTrue(persisted.contains("\"score\":\"******\""));
        String compact = TracePayloadBudget.persist(masked.getTraces(), precise, persisted.getBytes(java.nio.charset.StandardCharsets.UTF_8).length - 1);
        assertFalse(compact.contains("selectedValues"));
        assertTrue(compact.contains("PYTHON_INFER"));
        assertTrue(compact.contains("expressionTrace"));
        String otherFrame = "$[0].children[0].events[*].traceSteps[*].output.selectedValues";
        configure(remote, allow, otherFrame);
        assertEquals(Map.of("score", 7), rpc(run(resolver, model, true, false, supplied)).getJSONObject("output").get("selectedValues"));
        configure(remote, allow, "$.old.input.path");
        assertFalse(rpc(run(resolver, model, true, false, supplied)).toString().contains("selectedValues"));
        configure(remote, allow, "");
        assertNull(run(resolver, model, false, false, supplied).getTraces());
        assertNull(logs.get(logs.size() - 1).getTraceSteps());
    }

    private static com.alibaba.fastjson.JSONObject rpc(RuleResult result) {
        var root = (RuleTraceFrame) result.getTraces().get(0);
        return JSON.parseObject(SafeLogJson.toJsonSafely(root.getEvents().get(0))).getJSONArray("traceSteps").getJSONObject(1);
    }

    private void configure(PythonRuntimeFixture remote, String config, String masks) {
        var env = new org.springframework.mock.env.MockEnvironment();
        env.setProperty("RULE_PYTHON_TRACE_VALUE_FIELDS", config);
        env.setProperty("rule-engine.trace.mask-paths", masks);
        traceFields = new PythonTraceValueFields(env);
        ReflectionTestUtils.setField(remote.client, "traceValueFields", traceFields);
    }

    private void checkConcurrentFrames(PythonRuntimeFixture remote, VariableSourceResolver resolver, RuleModel model) throws Exception {
        var pending = new java.util.concurrent.CountDownLatch(2);
        remote.diagnostics = request -> {
            pending.countDown();
            try {
                if (!pending.await(10, java.util.concurrent.TimeUnit.SECONDS)) throw new IllegalStateException("请求未并发到达");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
            return ByteString.copyFrom(CanonicalJson.writeBytes(Map.of("traceId", request.getTraceId(),
                    "taskId", request.getTaskId(), "attemptId", request.getAttemptId(),
                    "stages", List.of(Map.of("stage", "INFER_RECEIVE", "outcome", "SUCCESS", "elapsedMs", 0)))));
        };
        var threads = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var calls = List.of(threads.submit(() -> run(resolver, model, true, false)),
                    threads.submit(() -> run(resolver, model, true, false)));
            var seenTasks = new java.util.HashSet<String>();
            var seenAttempts = new java.util.HashSet<String>();
            var seenTraces = new java.util.HashSet<String>();
            for (var call : calls) {
                var frame = (RuleTraceFrame) call.get(15, java.util.concurrent.TimeUnit.SECONDS).getTraces().get(0);
                var event = JSON.parseObject(SafeLogJson.toJsonSafely(frame.getEvents().get(0)));
                assertEquals(frame.getTraceId(), event.getString("ruleTraceId"));
                var rpc = event.getJSONArray("traceSteps").getJSONObject(1);
                var received = rpc.getJSONArray("children").getJSONObject(0);
                assertEquals(event.getString("traceId"), received.getString("traceId"));
                assertEquals(rpc.getString("taskId"), received.getString("taskId"));
                assertEquals(rpc.getString("attemptId"), received.getString("attemptId"));
                assertTrue(seenTraces.add(event.getString("traceId")));
                assertTrue(seenTasks.add(rpc.getString("taskId")));
                assertTrue(seenAttempts.add(rpc.getString("attemptId")));
            }
        } finally {
            threads.shutdownNow();
        }
    }

    private RuleResult run(VariableSourceResolver resolver, RuleModel model, boolean tracing, boolean fails) {
        return run(resolver, model, tracing, fails, Map.of());
    }

    private RuleResult run(VariableSourceResolver resolver, RuleModel model, boolean tracing, boolean fails,
                           Map<String, Object> supplied) {
        var invoker = new RuleRuntimeInvoker();
        ReflectionTestUtils.setField(invoker, "pythonTraceValueFields", traceFields);
        var values = new LinkedHashMap<String, Object>();
        values.put("age", "private-input");
        if (!supplied.isEmpty()) values.put("testModel_fields", supplied);
        invoker.enter("syntheticRule", 7L, "synthetic", values);
        invoker.setTraceEnabled(tracing);
        try {
            var options = VariableResolveOptions.defaults();
            options.setRequiredScriptNames(Set.of(model.getModelCode()));
            RuleResult result = new RuleResult();
            Runnable score = () -> resolver.resolveIntoSnapshot(List.of(), List.of(model), List.of(), values, options);
            if (fails) {
                assertThrows(com.hengshucredit.rule.model.PlatformException.class, score::run);
                result.setSuccess(false);
            } else {
                score.run();
                var engine = new com.hengshucredit.rule.core.engine.QLExpressEngine();
                result = engine.execute(engine.prepare("output = testModel; return output;"), values, tracing,
                        invoker.currentSession().getRequestContext());
                assertTrue(result.getErrorMessage(), result.isSuccess());
            }
            invoker.completeRoot(result);
            return result;
        } finally {
            invoker.exit();
        }
    }
}
