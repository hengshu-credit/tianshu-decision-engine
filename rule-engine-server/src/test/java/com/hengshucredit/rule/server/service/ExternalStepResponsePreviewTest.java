package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.model.entity.RuleExternalApiConfig;
import com.hengshucredit.rule.server.controller.mgmt.ExternalDatasourceController;
import org.junit.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Map;

import static org.junit.Assert.*;

public class ExternalStepResponsePreviewTest {
    private static final String SPEC = """
        {"version":2,"steps":[
          {"id":"start","name":"同名步骤","type":"HTTP","endpointUrl":"/start",
           "responseSample":{"reference":"abc","other":"not-for-output"},
           "responseBranches":[{"id":"a","mode":"FIELDS","outputFields":[
             {"id":"ref","path":"task","value":{"kind":"PATH","value":"response.body.reference","protocolPath":true}}]}]},
          {"id":"poll","name":"同名步骤","type":"HTTP","endpointUrl":"/poll",
           "responseBranches":[
             {"id":"matches","condition":{"path":"response.body.code","operator":"==","value":"OK"},
              "mode":"FIELDS","outputFields":[
                {"path":"task","value":{"kind":"PATH","value":"steps.start.body.task","protocolPath":true}},
                {"path":"score","value":{"kind":"PATH","value":"response.body.score","protocolPath":true}}]},
             {"id":"fallback","mode":"VALUE","value":{"kind":"LITERAL","value":false,"valueType":"BOOLEAN"}}]}],
         "responseBranches":[{"id":"root","mode":"VALUE","value":"root"}]}
        """;

    private RuleExternalApiConfig api() {
        var api = new RuleExternalApiConfig();
        api.setRequestMode("ASYNC");
        api.setExecutionConfig(SPEC);
        return api;
    }

    @Test public void controllerUsesSelectedStepAndAssembledPriorSampleWithoutCallingProvider() {
        var controller = new ExternalDatasourceController();
        ReflectionTestUtils.setField(controller, "externalApiInvokeService", new ExternalApiInvokeService());
        var original = Map.of("code", "OK", "score", 0);
        var result = controller.previewResponse(7L, Map.of("config", api(), "stepId", "poll",
                "sample", Map.of("httpStatus", 200, "body", original))).getData();
        assertEquals("poll", result.get("stepId"));
        assertEquals("matches", result.get("responseBranchId"));
        assertEquals(Map.of("task", "abc", "score", 0), result.get("body"));
        assertEquals(original, ((Map<?, ?>) result.get("response")).get("body"));
        assertFalse(result.containsKey("steps"));
        assertEquals(false, result.get("networkCalled"));
    }

    @Test public void emptyConditionActsAsFallbackAndRootDoesNotChange() {
        var service = new ExternalApiInvokeService();
        var api = api();
        Map<String, Object> sample = Map.of("body", Map.of("code", "EMPTY"));
        var result = ExternalStepResponsePreview.preview(service, api, "poll", sample);
        assertEquals("fallback", result.get("responseBranchId"));
        assertEquals(false, result.get("body"));
        assertEquals("root", service.previewResponse(api, sample).get("responseBranchId"));
        assertEquals(SPEC, api.getExecutionConfig());
        assertEquals(Map.of("body", Map.of("code", "EMPTY")), sample);
    }

    @Test public void unknownDuplicateOrMissingStepCannotFallThroughToFinalResponse() {
        var service = new ExternalApiInvokeService();
        Map<String, Object> sample = Map.of("body", false);
        for (String id : new String[]{"同名步骤", "unknown", ""}) {
            assertThrows(IllegalArgumentException.class, () -> ExternalStepResponsePreview.preview(service, api(), id, sample));
        }
        var duplicate = api();
        duplicate.setExecutionConfig(SPEC.replace("\"id\":\"start\"", "\"id\":\"poll\""));
        assertThrows(IllegalArgumentException.class, () -> ExternalStepResponsePreview.preview(service, duplicate, "poll", sample));
        assertThrows(IllegalArgumentException.class, () -> ExternalStepResponsePreview.preview(service, api(), "poll", Map.of()));
    }
}
