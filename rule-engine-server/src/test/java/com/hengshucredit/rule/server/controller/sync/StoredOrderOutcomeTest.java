package com.hengshucredit.rule.server.controller.sync;

import com.hengshucredit.rule.model.PlatformCode;
import com.hengshucredit.rule.server.auth.ProjectAuthContext;
import com.hengshucredit.rule.server.service.RuleExecutionStateService;
import org.junit.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import java.time.LocalDateTime;
import java.util.Map;
import static org.junit.Assert.*;

public class StoredOrderOutcomeTest {
    private void check(String status,String snapshot,LocalDateTime lease,String disposition,PlatformCode code) {
        var row = new RuleExecutionStateService.State(1L,8L,3L,"R","k","d","order",status,2,
                7L,7L,"artifact",null,snapshot,null,lease,null,null);
        var controller = new RuleRuntimeController();
        ReflectionTestUtils.setField(controller,"stateService",new RuleExecutionStateService() {
            @Override public State findByRootTraceId(String trace) { return row; }
        });
        var request = new MockHttpServletRequest();
        ProjectAuthContext.direct(8L,"P",1L,"A","TOKEN").attach(request);
        var result = controller.getExecutionResult("order",request);
        assertEquals(code,result.status());
        assertEquals("order",result.getTraceId());
        var observed = controller.getExecutionStatus("order",request);
        assertEquals(disposition,observed.getData().getPollingDisposition());
        assertEquals(status,observed.getData().getStatus());
        if (code != PlatformCode.SUCCESS) {
            assertEquals(disposition,((Map<?,?>)result.getData()).get("pollingDisposition"));
            assertNull(observed.getData().getResult());
        }
    }
    @Test public void reportTheActualOutcomeWithoutAnInfinitePendingResponse() {
        check("QUEUED",null,null,"PENDING",PlatformCode.RESULT_PENDING);
        check("WAITING_EXTERNAL",null,LocalDateTime.now(),"PENDING",PlatformCode.RESULT_PENDING);
        check("WAITING_EXTERNAL",null,null,"REVIEW",PlatformCode.EXECUTION_UNKNOWN);
        check("FAILED_RETRYABLE",null,null,"FAILED",PlatformCode.RESULT_ERROR);
        check("FAILED_FINAL",null,null,"FAILED",PlatformCode.RESULT_ERROR);
        check("OUTCOME_UNKNOWN",null,null,"REVIEW",PlatformCode.EXECUTION_UNKNOWN);
        check("SUCCEEDED","{\"success\":true,\"result\":null}",null,"SUCCEEDED",PlatformCode.SUCCESS);
        for (String broken : new String[]{null,"{","null","{}","{\"success\":false}",
                "{\"success\":true,\"traceId\":\"other\"}","{\"success\":true,\"revisionId\":8}"})
            check("SUCCEEDED",broken,null,"REVIEW",PlatformCode.EXECUTION_UNKNOWN);
    }
}
