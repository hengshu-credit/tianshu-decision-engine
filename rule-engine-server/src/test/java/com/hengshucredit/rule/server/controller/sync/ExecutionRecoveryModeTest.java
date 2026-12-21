package com.hengshucredit.rule.server.controller.sync;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hengshucredit.rule.model.PlatformCode;
import com.hengshucredit.rule.model.PlatformException;
import com.hengshucredit.rule.model.dto.RuleExperimentExecuteRequest;
import com.hengshucredit.rule.model.entity.RuleExperiment;
import com.hengshucredit.rule.model.entity.RulePublished;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.auth.ProjectAuthContext;
import com.hengshucredit.rule.server.mapper.RulePublishedMapper;
import com.hengshucredit.rule.server.service.ExecutionDispatch;
import com.hengshucredit.rule.server.service.RuleExperimentExecutionStateService;
import com.hengshucredit.rule.server.service.RuleExperimentService;
import com.hengshucredit.rule.server.service.RuleIdempotencyService;
import org.junit.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;

public class ExecutionRecoveryModeTest {
    private final MockHttpServletRequest http = new MockHttpServletRequest();
    private final List<String> modes = new ArrayList<>();

    public ExecutionRecoveryModeTest() {
        ProjectAuthContext.direct(1L, "P", 2L, "A", "BASIC").attach(http);
    }

    @Test
    public void ruleDispatchReadsOnlyEnvelopeAndIgnoresQuery() {
        var controller = new RuleSyncController();
        ReflectionTestUtils.setField(controller, "publishedMapper", Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{RulePublishedMapper.class},
                (proxy, method, args) -> new RulePublished()));
        var params = Map.of("externalRecoveryMode", "business-value");
        ReflectionTestUtils.setField(controller, "idempotencyService", new RuleIdempotencyService() {
            @Override public Decision submit(RulePublished rule, Long projectId, Map<String,Object> input,
                                             ExecutionDispatch dispatch, boolean queue) {
                assertEquals(params, input);
                modes.add(dispatch.externalRecoveryMode());
                throw new PlatformException(PlatformCode.CAPACITY_EXCEEDED, null);
            }
        });
        controller.execute("R", Map.of("params", params), http);
        controller.execute("R", Map.of("params", params, "externalRecoveryMode", "CACHE_THEN_CALL"), http);
        http.setParameter("externalRecoveryMode", "");
        controller.execute("R", Map.of("params", params), http);
        http.setParameter("externalRecoveryMode", "CACHE_THEN_CALL");
        controller.execute("R", Map.of("params", params), http);
        controller.execute("R", Map.of("params", params, "externalRecoveryMode", "ORIGINAL_ONLY"), http);
        for (Object bad : List.of("OTHER", 1)) {
            assertEquals("100001", controller.execute("R", Map.of("params", params, "externalRecoveryMode", bad), http).getCode());
        }
        assertEquals(List.of("ORIGINAL_ONLY", "CACHE_THEN_CALL", "ORIGINAL_ONLY", "ORIGINAL_ONLY", "ORIGINAL_ONLY"), modes);
    }

    @Test
    public void resumeSeparatesNewOptionsFromLegacyBusinessFields() {
        var original = Map.<String, Object>of("externalRecoveryMode", "business");
        var legacy = ExecutionRecoveryMode.resume(original, original::equals);
        assertEquals(original, legacy.params());
        assertEquals("ORIGINAL_ONLY", legacy.mode());
        var wrapped = ExecutionRecoveryMode.resume(Map.of("params", original, "externalRecoveryMode", "CACHE_THEN_CALL"), original::equals);
        assertEquals(original, wrapped.params());
        assertEquals("CACHE_THEN_CALL", wrapped.mode());
        var options = ExecutionRecoveryMode.resume(Map.of("externalRecoveryMode", "CACHE_THEN_CALL"), original::equals);
        assertNull(options.params());
        assertEquals("CACHE_THEN_CALL", options.mode());
        assertEquals("ORIGINAL_ONLY", ExecutionRecoveryMode.resume(null, original::equals).mode());
        assertThrows(IllegalArgumentException.class, () -> ExecutionRecoveryMode.resume(
                Map.of("externalRecoveryMode", "unknown"), original::equals));
    }

    @Test
    public void experimentUsesBodyAndKeepsOriginalBusinessSnapshot() throws Exception {
        var controller = new RuleRuntimeController();
        ReflectionTestUtils.setField(controller, "experimentService", new RuleExperimentService() {
            @Override public RuleExperiment getOne(Wrapper<RuleExperiment> query) {
                var experiment = new RuleExperiment();
                experiment.setId(5L);
                experiment.setProjectId(1L);
                return experiment;
            }
            @Override public boolean availableToCaller(RuleExperiment experiment, ProjectAuthContext caller) { return true; }
            @Override public String executionFingerprint(RuleExperiment experiment) { return "fixed"; }
        });
        ReflectionTestUtils.setField(controller, "experimentStateService", new RuleExperimentExecutionStateService() {
            @Override public Decision begin(Long projectId, Long experimentId, String code, RuleExperimentExecuteRequest request,
                                            String fingerprint, String traceId, ExecutionDispatch dispatch) {
                modes.add(dispatch.externalRecoveryMode());
                throw new PlatformException(PlatformCode.CAPACITY_EXCEEDED, null);
            }
        });
        var input = new ObjectMapper().readValue("""
                {"params":{"externalRecoveryMode":"business"},"externalRecoveryMode":"CACHE_THEN_CALL"}
                """, RuleExperimentExecuteRequest.class);
        assertEquals("""
                {"clientAppName":null,"params":{"externalRecoveryMode":"business"},"requestKey":null,"requestTime":null,"versionId":null,"versionMode":null}""",
                CanonicalJson.write(input));
        controller.executeExperiment("E", null, http);
        controller.executeExperiment("E", input, http);
        input.setExternalRecoveryMode("OTHER");
        assertEquals("100001", controller.executeExperiment("E", input, http).getCode());
        http.setParameter("externalRecoveryMode", "CACHE_THEN_CALL");
        controller.executeExperiment("E", null, http);
        assertEquals(List.of("ORIGINAL_ONLY", "CACHE_THEN_CALL", "ORIGINAL_ONLY"), modes);
        assertThrows(IllegalArgumentException.class, () -> ExecutionRecoveryMode.resolve("invalid"));
    }
}
