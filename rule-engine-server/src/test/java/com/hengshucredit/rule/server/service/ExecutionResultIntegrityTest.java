package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.model.PlatformException;
import com.hengshucredit.rule.model.dto.*;
import java.math.BigDecimal;
import java.util.*;
import org.junit.Test;
import static org.junit.Assert.*;

public class ExecutionResultIntegrityTest {
    @Test public void impossibleNumericAndCyclicOutputsAreExplicitFailuresBeforeSerialization() {
        var cycle = new ArrayList<>();
        cycle.add(cycle);
        for (var invalid : List.of(Map.of("score",new float[]{Float.NaN}), new double[]{Double.POSITIVE_INFINITY},cycle)) {
            var result = new RuleResult();
            result.setSuccess(true); result.setResult(invalid); ExecutionOutputCheck.apply(result);
            assertFalse(result.isSuccess()); assertNull(result.getResult()); assertEquals("200001",result.getCode());
        }
        var shared = Arrays.asList(null, false, new BigDecimal("1.00000000000000000009"));
        var result = new RuleResult(); result.setSuccess(true); result.setResult(List.of(shared,shared));
        ExecutionOutputCheck.apply(result);
        assertTrue(result.isSuccess());
    }
    @Test public void changedNumericallyValidPayloadCannotReplayAsConfirmedSuccess() {
        var result = new RuleResult(); result.setSuccess(true); result.setResult(Map.of("score",17));
        String stored = RuleIdempotencyService.encodeResult(result,Collections.emptyMap());
        var state = new RuleExecutionStateService.State(1L,7L,2L,"R","K","D","T","SUCCEEDED",1,
                3L,3L,"digest",null,stored.replace("\"score\":17","\"score\":19"),null,null,null,null);
        assertThrows(PlatformException.class,()->new RuleExecutionStateService().publicResult(state));
        // A damaged integrity prefix must not reinterpret a new snapshot as an unverified historical row.
        assertThrows(PlatformException.class,()->ExecutionOrderResult.verified(stored.replace("snapshotSha256","snapshotShx256")));
        var experiment = new RuleExperimentExecuteResult(); experiment.setSuccess(true); experiment.setExperimentTraceId("E");
        String encoded = RuleExperimentExecutionStateService.writeResult(experiment);
        assertTrue(RuleExperimentExecutionStateService.readSuccessfulResult(encoded,"E").isSuccess());
        assertThrows(PlatformException.class,()->RuleExperimentExecutionStateService.readSuccessfulResult(encoded,"other"));
        assertThrows(PlatformException.class,()->RuleExperimentExecutionStateService.readSuccessfulResult(encoded.replace("\"E\"","\"F\""),"F"));
    }

    @Test public void executionHttpBindingAndCheckpointAgreeOnExactDecimalAndRejectAmbiguousJson() throws Exception {
        var converters = new ArrayList<org.springframework.http.converter.HttpMessageConverter<?>>();
        new com.hengshucredit.rule.server.config.OrderJsonWebConfiguration(new com.fasterxml.jackson.databind.ObjectMapper())
                .extendMessageConverters(converters);
        var reader = (org.springframework.http.converter.GenericHttpMessageConverter<?>)converters.get(0);
        var type = new com.fasterxml.jackson.core.type.TypeReference<Map<String,Object>>() {}.getType();
        var controller = com.hengshucredit.rule.server.controller.sync.RuleSyncController.class;
        assertTrue(reader.canRead(type,controller,org.springframework.http.MediaType.APPLICATION_JSON));
        assertFalse(reader.canRead(type,Object.class,org.springframework.http.MediaType.APPLICATION_JSON));
        var input = new org.springframework.mock.http.MockHttpInputMessage("{\"amount\":0.123456789012345678901,\"optional\":null}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Map<String,Object> values = new LinkedHashMap<>();
        ((Map<?,?>)reader.read(type,controller,input)).forEach((k,v) -> values.put((String)k,v));
        assertEquals(new BigDecimal("0.123456789012345678901"),values.get("amount"));
        var state = new RuleExecutionStateService.State(1L,7L,2L,"R","K","D","T","RUNNING",1,
                3L,3L,"digest",null,null,"owner",null,null,null);
        var service = new RuleIdempotencyService();
        var d = RuleIdempotencyService.Decision.claimed(state,"owner",3600,120,3L,"digest");
        String checkpoint = service.withDecision(d,() -> {
            service.recordRequestParams(d,values);
            return service.snapshotCheckpoint(new VariableResolutionInvocationCache(),values);
        });
        var restored = new RuleExecutionStateService.State(1L,7L,2L,"R","K","D","T","RUNNING",1,
                3L,3L,"digest",checkpoint,null,"owner",null,null,null);
        assertEquals(values,service.requestParams(restored));
        for (String invalid : List.of("{\"amount\":1,\"amount\":2}","{} {}")) {
            assertThrows(org.springframework.http.converter.HttpMessageNotReadableException.class,
                    () -> reader.read(type,controller,new org.springframework.mock.http.MockHttpInputMessage(invalid.getBytes(java.nio.charset.StandardCharsets.UTF_8))));
        }
    }
}
