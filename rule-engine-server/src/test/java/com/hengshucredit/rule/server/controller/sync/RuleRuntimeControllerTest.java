package com.hengshucredit.rule.server.controller.sync;

import com.hengshucredit.rule.server.auth.GlobalProjectGrant;
import com.hengshucredit.rule.server.auth.ProjectAuthContext;
import com.hengshucredit.rule.server.service.RuleRuntimeCallLogService;
import com.hengshucredit.rule.server.service.RuleExecutionStateService;
import com.hengshucredit.rule.server.service.RuleIdempotencyService;
import com.hengshucredit.rule.server.service.RuleExecuteService;
import com.hengshucredit.rule.server.mapper.RulePublishedMapper;
import com.hengshucredit.rule.model.entity.RulePublished;
import com.hengshucredit.rule.model.dto.RuleResult;
import org.junit.Assert;
import org.junit.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Collections;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicBoolean;
import java.lang.reflect.Proxy;

public class RuleRuntimeControllerTest {

    @Test
    public void directCredentialCannotReadOrResumeAnotherOrderInTheSameProject() {
        var owner = ProjectAuthContext.direct(8L, "P8", 31L, "A", "BASIC");
        var sibling = ProjectAuthContext.direct(8L, "P8", 32L, "B", "BASIC");
        var saved = com.hengshucredit.rule.server.artifact.CanonicalJson.write(
                com.hengshucredit.rule.server.service.ExecutionDispatch.of(owner, "app", false, null));
        var rule = new RuleExecutionStateService.State(1L,8L,9L,"R","key","digest","rule","SUCCEEDED",1,
                3L,3L,"a",null,"{\"success\":true}",null,null,null,null,saved);
        var controller = new RuleRuntimeController();
        ReflectionTestUtils.setField(controller, "stateService", new RuleExecutionStateService() {
            @Override public State findByRootTraceId(String trace) { return "rule".equals(trace) ? rule : null; }
        });
        ReflectionTestUtils.setField(controller, "experimentStateService", new com.hengshucredit.rule.server.service.RuleExperimentExecutionStateService() {
            @Override public TraceRequest byTrace(String trace) {
                return new TraceRequest(8L,"EX",null,"SUCCEEDED",1,"{\"success\":true}",null,null,saved);
            }
        });
        var request = new MockHttpServletRequest();
        for (String trace : java.util.List.of("rule", "experiment")) {
            owner.withToken(11L,"renewed","VALID").attach(request);
            Assert.assertEquals("000000", controller.getExecutionResult(trace, request).getCode());
            sibling.attach(request);
            Assert.assertEquals("501001", controller.getExecutionStatus(trace, request).getCode());
            Assert.assertEquals("501001", controller.getExecutionResult(trace, request).getCode());
            Assert.assertEquals("501001", controller.resumeExecution(trace, null, request).getCode());
        }
    }

    @Test
    public void institutionOrderIsVisibleOnlyToItsCredentialAndRenewedToken() {
        var owner = ProjectAuthContext.institution(20L, 7L, "I7", "HMAC_SHA256", null, true);
        var dispatch = com.hengshucredit.rule.server.service.ExecutionDispatch.of(owner, "app", false, null);
        String saved = com.hengshucredit.rule.server.artifact.CanonicalJson.write(dispatch);
        var state = new RuleExecutionStateService.State(1L, 0L, 9L, "R", "key", "digest", "trace", "SUCCEEDED", 1,
                3L, 3L, "artifact", null, "{\"success\":true}", null, null, null, null, saved);
        RuleRuntimeController controller = new RuleRuntimeController();
        ReflectionTestUtils.setField(controller, "projectService", new com.hengshucredit.rule.server.service.RuleProjectService());
        ReflectionTestUtils.setField(controller, "stateService", new RuleExecutionStateService() {
            @Override public State findByRootTraceId(String traceId) { return state; }
        });
        var request = new MockHttpServletRequest();
        owner.withToken(32L, "new", "VALID").attach(request);
        Assert.assertEquals("000000", controller.getExecutionResult("trace", request).getCode());
        for (var other : java.util.List.of(ProjectAuthContext.institution(20L, 8L, "I8", "API_KEY", null, true),
                ProjectAuthContext.institution(21L, 9L, "I9", "API_KEY", null, true),
                ProjectAuthContext.direct(55L, "P55", 10L, "P", "API_KEY"))) {
            other.attach(request);
            Assert.assertEquals("501001", controller.getExecutionStatus("trace", request).getCode());
            Assert.assertEquals("501001", controller.getExecutionResult("trace", request).getCode());
            Assert.assertEquals("501001", controller.resumeExecution("trace", Map.of(), request).getCode());
        }
    }

    @Test
    public void projectOrdersRequireTheSameCredentialACurrentGrantAndAnActiveOwner() {
        var grant = new GlobalProjectGrant(GlobalProjectGrant.Mode.SELECTED, java.util.Set.of(8L));
        var auth = ProjectAuthContext.institution(2L, 5L, "A", "API_KEY", null, true, grant);
        String saved = com.hengshucredit.rule.server.artifact.CanonicalJson.write(
                com.hengshucredit.rule.server.service.ExecutionDispatch.of(auth, "app", false, null));
        var state = new RuleExecutionStateService.State(1L, 8L, 9L, "R", "key", "digest", "trace", "SUCCEEDED", 1,
                3L, 3L, "artifact", null, "{\"success\":true}", null, null, null, null, saved);
        var controller = new RuleRuntimeController();
        var owner = new com.hengshucredit.rule.model.entity.RuleProject();
        owner.setId(8L);
        owner.setStatus(1);
        ReflectionTestUtils.setField(controller, "projectService", new com.hengshucredit.rule.server.service.RuleProjectService() {
            @Override public com.hengshucredit.rule.model.entity.RuleProject getById(java.io.Serializable id) {
                Assert.assertEquals(8L, id);
                return owner;
            }
        });
        ReflectionTestUtils.setField(controller, "stateService", new RuleExecutionStateService() {
            @Override public State findByRootTraceId(String trace) { return state; }
        });
        var request = new MockHttpServletRequest();
        auth.withToken(99L, "token", "VALID").attach(request);
        Assert.assertEquals("000000", controller.getExecutionResult("trace", request).getCode());
        owner.setStatus(0);
        Assert.assertEquals("501001", controller.getExecutionResult("trace", request).getCode());
        owner.setStatus(1);
        var revoked = ProjectAuthContext.institution(2L, 5L, "A", "API_KEY", null, true);
        var sameProject = ProjectAuthContext.direct(8L, "P8", 10L, "P", "BASIC");
        var sibling = ProjectAuthContext.institution(2L, 6L, "B", "API_KEY", null, true, grant);
        for (var other : java.util.List.of(revoked, sameProject, sibling)) {
            other.attach(request);
            Assert.assertEquals("501001", controller.getExecutionStatus("trace", request).getCode());
            Assert.assertEquals("501001", controller.getExecutionResult("trace", request).getCode());
            Assert.assertEquals("501001", controller.resumeExecution("trace", null, request).getCode());
        }
    }

    @Test
    public void externalCallPayloadIsProjectScoped() {
        RecordingRuntimeCallLogService logs = new RecordingRuntimeCallLogService();
        RuleRuntimeController controller = new RuleRuntimeController();
        ReflectionTestUtils.setField(controller, "runtimeCallLogService", logs);

        MockHttpServletRequest request = new MockHttpServletRequest();
        ProjectAuthContext.direct(8L, "project-8", 1L, "auth", "TOKEN").attach(request);

        var response = controller.getExternalCallPayload("call-1", request);

        Assert.assertEquals(8L, logs.projectId.longValue());
        Assert.assertEquals("call-1", logs.callId);
        Assert.assertEquals("call-1", response.getData().get("callId"));
    }

    @Test
    public void externalCallPayloadRejectsMissingProjectToken() {
        RuleRuntimeController controller = new RuleRuntimeController();
        ReflectionTestUtils.setField(controller, "runtimeCallLogService", new RecordingRuntimeCallLogService());

        var response = controller.getExternalCallPayload("call-1", new MockHttpServletRequest());

        Assert.assertEquals("300001", response.getCode());
    }

    @Test
    public void executionResultIsProjectScopedAndReadableAfterClientTimeout() {
        RuleExecutionStateService.State state = new RuleExecutionStateService.State(
                1L, 8L, 9L, "credit_rule", "key", "digest", "trace-1", "SUCCEEDED", 2,
                3L, 3L, "artifact", null, "{\"success\":true,\"result\":{\"score\":720}}",
                null, null, null, null);
        RuleRuntimeController controller = new RuleRuntimeController();
        ReflectionTestUtils.setField(controller, "stateService", new RuleExecutionStateService() {
            @Override public State findByRootTraceId(String traceId) { return state; }
        });
        MockHttpServletRequest request = new MockHttpServletRequest();
        ProjectAuthContext.direct(8L, "project-8", 1L, "auth", "TOKEN").attach(request);

        var response = controller.getExecutionResult("trace-1", request);

        Assert.assertEquals("000000", response.getCode());
        Map<?, ?> payload = (Map<?, ?>) response.getData();
        Assert.assertEquals(720, ((Map<?, ?>) payload.get("result")).get("score"));
    }

    @Test
    public void executionResultDoesNotCrossProjectBoundary() {
        RuleExecutionStateService.State state = new RuleExecutionStateService.State(
                1L, 9L, 9L, "credit_rule", "key", "digest", "trace-1", "SUCCEEDED", 1,
                3L, 3L, "artifact", null, "{\"success\":true}", null, null, null, null);
        RuleRuntimeController controller = new RuleRuntimeController();
        ReflectionTestUtils.setField(controller, "stateService", new RuleExecutionStateService() {
            @Override public State findByRootTraceId(String traceId) { return state; }
        });
        MockHttpServletRequest request = new MockHttpServletRequest();
        ProjectAuthContext.direct(8L, "project-8", 1L, "auth", "TOKEN").attach(request);

        Assert.assertEquals("501001", controller.getExecutionResult("trace-1", request).getCode());
    }

    @Test
    public void statusEndpointReturnsIntermediateWhileWaitingAndResultWhenDone() {
        RuleExecutionStateService.State waiting = new RuleExecutionStateService.State(
                1L, 8L, 9L, "credit_rule", "key", "digest", "trace-wait", "WAITING_EXTERNAL", 2,
                3L, 3L, "artifact",
                "{\"sourceStates\":{\"VARIABLE:7\":{\"OUTCOME\":\"TIMEOUT\"}},\"steps\":{\"VARIABLE:7\":{\"sourceKey\":\"VARIABLE:7\",\"sourceType\":\"VARIABLE\",\"status\":\"WAITING_EXTERNAL\",\"metadata\":{\"taskId\":\"task-7\",\"protocol\":{\"secret\":\"hidden\"}}}}}",
                "{\"success\":false,\"executionStatus\":\"WAITING_EXTERNAL\"}", null, null, null, null);
        RuleRuntimeController controller = new RuleRuntimeController();
        ReflectionTestUtils.setField(controller, "stateService", new RuleExecutionStateService() {
            @Override public State findByRootTraceId(String traceId) { return waiting; }
        });
        MockHttpServletRequest request = new MockHttpServletRequest();
        ProjectAuthContext.direct(8L, "project-8", 1L, "auth", "TOKEN").attach(request);

        var response = controller.getExecutionStatus("trace-wait", request);
        Assert.assertEquals("000000", response.getCode());
        Assert.assertEquals("WAITING_EXTERNAL", response.getData().getStatus());
        Assert.assertEquals("task-7", ((Map<?, ?>) ((Map<?, ?>) response.getData().getIntermediate()
                .get("steps")).get("VARIABLE:7")).get("metadata") instanceof Map<?, ?> metadata
                ? metadata.get("taskId") : null);
        Assert.assertNull(response.getData().getResult());
    }

    @Test
    public void statusEndpointIncludesResultAfterCompletion() {
        RuleExecutionStateService.State completed = new RuleExecutionStateService.State(
                2L, 8L, 9L, "credit_rule", "key", "digest", "trace-done", "SUCCEEDED", 3,
                3L, 3L, "artifact", "{}", "{\"success\":true,\"result\":{\"score\":720}}",
                null, null, null, null);
        RuleRuntimeController controller = new RuleRuntimeController();
        ReflectionTestUtils.setField(controller, "stateService", new RuleExecutionStateService() {
            @Override public State findByRootTraceId(String traceId) { return completed; }
        });
        MockHttpServletRequest request = new MockHttpServletRequest();
        ProjectAuthContext.direct(8L, "project-8", 1L, "auth", "TOKEN").attach(request);

        var response = controller.getExecutionStatus("trace-done", request);
        Assert.assertEquals("000000", response.getCode());
        Assert.assertEquals("SUCCEEDED", response.getData().getStatus());
        Assert.assertEquals(720, ((Map<?, ?>) response.getData().getResult().getResult()).get("score"));
        Assert.assertNull(response.getData().getIntermediate());
    }

    @Test
    public void retryableFailureKeepsDiagnosticsAndEndsPollingUntilExplicitResume() {
        RuleExecutionStateService.State retryable = new RuleExecutionStateService.State(
                3L, 8L, 9L, "credit_rule", "key", "digest", "trace-retry", "FAILED_RETRYABLE", 3,
                3L, 3L, "artifact", "{\"steps\":{}}", "{\"success\":false}", null, null, null, null);
        RuleRuntimeController controller = new RuleRuntimeController();
        ReflectionTestUtils.setField(controller, "stateService", new RuleExecutionStateService() {
            @Override public State findByRootTraceId(String traceId) { return retryable; }
        });
        MockHttpServletRequest request = new MockHttpServletRequest();
        ProjectAuthContext.direct(8L, "project-8", 1L, "auth", "TOKEN").attach(request);

        var status = controller.getExecutionStatus("trace-retry", request);
        Assert.assertEquals("000000", status.getCode());
        Assert.assertEquals("FAILED_RETRYABLE", status.getData().getStatus());
        Assert.assertNull(status.getData().getResult());
        Assert.assertNotNull(status.getData().getIntermediate());
        Assert.assertEquals("FAILED", status.getData().getPollingDisposition());
        var result = controller.getExecutionResult("trace-retry", request);
        Assert.assertEquals("200001", result.getCode());
        Assert.assertEquals("trace-retry", result.getTraceId());
        Assert.assertEquals(3, ((Map<?,?>) result.getData()).get("attemptNo"));
    }

    @Test
    public void retryableFailureResumeExecutesAgainInsteadOfReturningStoredFailure() {
        RuleExecutionStateService.State state = new RuleExecutionStateService.State(
                3L, 8L, 9L, "credit_rule", "key", "digest", "trace-retry", "FAILED_RETRYABLE", 3,
                3L, 3L, "artifact", "{}", "{\"success\":false}", null, null, null, null);
        RulePublished published = new RulePublished();
        published.setDefinitionId(9L);
        published.setRevisionId(3L);
        published.setArtifactDigest("artifact");
        AtomicBoolean executed = new AtomicBoolean();
        RuleRuntimeController controller = new RuleRuntimeController();
        ReflectionTestUtils.setField(controller, "stateService", new RuleExecutionStateService() {
            @Override public State findByRootTraceId(String traceId) { return state; }
        });
        ReflectionTestUtils.setField(controller, "publishedMapper", Proxy.newProxyInstance(
                RulePublishedMapper.class.getClassLoader(), new Class<?>[]{RulePublishedMapper.class},
                (proxy, method, args) -> published));
        ReflectionTestUtils.setField(controller, "idempotencyService", new RuleIdempotencyService() {
            @Override public Decision resumeByTrace(RuleExecutionStateService.State ignored, RulePublished ignoredPublished, Map<String, Object> params) {
                return claimedDecision(state);
            }
            @Override public <T> T withDecision(Decision decision, Callable<T> task) {
                try { return task.call(); } catch (Exception error) { throw new IllegalStateException(error); }
            }
            @Override public void complete(Decision decision, RuleResult result, String checkpointJson) { }
        });
        ReflectionTestUtils.setField(controller, "executeService", new RuleExecuteService() {
            @Override public RuleResult executePublished(RulePublished ignored, Map<String, Object> params,
                    Long projectId, String clientAppName, ProjectAuthContext auth,
                    boolean collectTrace, boolean recordTrace) {
                executed.set(true);
                RuleResult result = new RuleResult();
                result.setSuccess(true);
                result.setResult(Map.of("score", 720));
                return result;
            }
        });
        MockHttpServletRequest request = new MockHttpServletRequest();
        ProjectAuthContext.direct(8L, "project-8", 1L, "auth", "TOKEN").attach(request);

        var response = controller.resumeExecution("trace-retry", Map.of("orderNo", "A-1"), request);

        Assert.assertEquals("000000", response.getCode());
        Assert.assertTrue(executed.get());
        RuleResult result = (RuleResult) response.getData();
        Assert.assertEquals(720, ((Map<?, ?>) result.getResult()).get("score"));
    }

    private RuleIdempotencyService.Decision claimedDecision(RuleExecutionStateService.State state) {
        try {
            var method = RuleIdempotencyService.Decision.class.getDeclaredMethod("claimed",
                    RuleExecutionStateService.State.class, String.class, int.class, int.class, Long.class, String.class);
            method.setAccessible(true);
            return (RuleIdempotencyService.Decision) method.invoke(null, state, "owner", 3600, 120, 3L, "artifact");
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException(error);
        }
    }

    private static class RecordingRuntimeCallLogService extends RuleRuntimeCallLogService {
        private String callId;
        private Long projectId;

        @Override
        public Map<String, Object> payloadByCallId(String callId, Long projectId) {
            this.callId = callId;
            this.projectId = projectId;
            return Collections.singletonMap("callId", callId);
        }
    }
}
