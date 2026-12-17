package com.hengshucredit.rule.server.controller.sync;

import com.alibaba.fastjson.JSON;
import com.hengshucredit.rule.model.dto.RuleExperimentExecuteResult;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.auth.ProjectAuthContext;
import com.hengshucredit.rule.server.openapi.OpenResponseRenderer;
import com.hengshucredit.rule.server.service.ExecutionDispatch;
import com.hengshucredit.rule.server.service.RuleExecutionStateService;
import com.hengshucredit.rule.server.service.RuleExperimentExecutionStateService;
import org.junit.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Map;

import static org.junit.Assert.*;

public class RuntimeResponseScopeTest {
    private final ProjectAuthContext auth = ProjectAuthContext.direct(8L,"P",31L,"A","BASIC");
    private final MockHttpServletRequest request = new MockHttpServletRequest();
    private final RuleRuntimeController controller = new RuleRuntimeController();

    private void load(String dispatch, String status) {
        auth.attach(request);
        var state = new RuleExecutionStateService.State(1L,8L,9L,"R","key","digest","order",status,1,
                3L,3L,"artifact","{\"sourceStates\":{\"internal\":1}}",
                "{\"snapshotVersion\":2,\"success\":true,\"result\":{\"a\":1,\"extra\":2},\"traces\":[\"internal\"]}",
                null,null,"internal",null,dispatch);
        ReflectionTestUtils.setField(controller,"stateService",new RuleExecutionStateService() {
            @Override public State findByRootTraceId(String trace) { return "order".equals(trace) ? state : null; }
        });
    }

    @Test public void openReadUsesTheOriginalPublicTemplateEvenWhenTraceWasRecorded() {
        var contract = new com.hengshucredit.rule.server.openapi.OpenApiContractService().defaultContract();
        contract.setEnabled(true);
        contract.setRecordTrace(true);
        contract.setReturnTrace(false);
        var mapping = new com.hengshucredit.rule.server.openapi.OpenApiContract.ResponseMapping();
        mapping.setSourceRefType("VARIABLE");
        mapping.setSourceVarId(3L);
        mapping.setTargetField("answer");
        contract.setResponseMappings(java.util.List.of(mapping));
        var resolved = new com.hengshucredit.rule.server.openapi.OpenApiContractService.ResolvedContract(
                null,null,null,contract,java.util.List.of(),Map.of(),Map.of("VARIABLE:3","a"));
        load(CanonicalJson.write(ExecutionDispatch.open(auth,resolved)),"SUCCEEDED");
        contract.setSuccessDataTemplate("${result}");
        ReflectionTestUtils.setField(controller,"openRenderer",new OpenResponseRenderer());
        var status = controller.getExecutionStatus("order",request).getData();
        assertEquals(Map.of("answer",1),status.getResult().getResult());
        assertNull(status.getResult().getTraces());
        assertNull(status.getErrorMessage());
        var result = (com.hengshucredit.rule.model.dto.RuleResult)controller.getExecutionResult("order",request).getData();
        assertEquals(Map.of("answer",1),result.getResult());
        assertNull(result.getTraces());
    }

    @Test public void legacyOpenOrderNeverFallsBackToInternalSnapshot() {
        load(CanonicalJson.write(ExecutionDispatch.open(auth,true,true)),"SUCCEEDED");
        var status = controller.getExecutionStatus("order",request).getData();
        assertNull(status.getResult());
        assertNull(status.getErrorMessage());
        assertNotEquals("000000",controller.getExecutionResult("order",request).getCode());
    }

    @Test public void waitingOpenOrderHasNoInternalDiagnostics() {
        load(CanonicalJson.write(ExecutionDispatch.open(auth,true,true)),"WAITING_EXTERNAL");
        var status = controller.getExecutionStatus("order",request).getData();
        assertEquals("WAITING_EXTERNAL",status.getStatus());
        assertNull(status.getIntermediate());
        assertNull(status.getErrorMessage());
    }

    @Test public void onlyParentExperimentBusinessOutputIsPublic() {
        var child = JSON.parseObject(CanonicalJson.write(ExecutionDispatch.of(auth,"app",true,null)));
        child.put("parentExperimentTrace","experiment");
        load(child.toJSONString(),"SUCCEEDED");
        var dispatch = CanonicalJson.write(ExecutionDispatch.of(auth,"app",true,null));
        ReflectionTestUtils.setField(controller,"experimentStateService",new RuleExperimentExecutionStateService() {
            @Override public TraceRequest byTrace(String trace) {
                return new TraceRequest(8L,"EX",null,"SUCCEEDED",1,"""
                    {"success":true,"experimentTraceId":"experiment","tags":["private"],
                     "productionGroup":{"traceId":"order","success":true,"result":{"answer":1},"ruleId":9,
                      "resolvedParams":{"private":1},"traces":["internal"]},"testGroups":[{"result":"private"}]}
                    """,null,null,dispatch);
            }
        });
        var experiment = (RuleExperimentExecuteResult)controller.getExecutionResult("experiment",request).getData();
        assertEquals(Map.of("answer",1),experiment.getProductionGroup().getResult());
        assertNull(experiment.getProductionGroup().getResolvedParams());
        assertNull(experiment.getProductionGroup().getTraces());
        assertNull(experiment.getProductionGroup().getRuleId());
        assertTrue(experiment.getTestGroups().isEmpty());
        assertTrue(experiment.getTags().isEmpty());
        var status = controller.getExecutionStatus("experiment",request).getData();
        assertEquals(Map.of("answer",1),status.getResult().getResult());
        assertNull(status.getResult().getTraces());
        assertEquals("501001",controller.getExecutionResult("order",request).getCode());
        assertEquals("501001",controller.getExecutionStatus("order",request).getCode());
        assertEquals("501001",controller.resumeExecution("order",null,request).getCode());
    }
}
