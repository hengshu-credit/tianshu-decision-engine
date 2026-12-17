package com.hengshucredit.rule.server.security;

import com.hengshucredit.rule.model.dto.RuleExperimentExecuteRequest;
import com.hengshucredit.rule.model.entity.RuleExperiment;
import com.hengshucredit.rule.server.service.RuleExperimentService;
import org.junit.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.servlet.HandlerMapping;

import java.util.Map;
import java.util.Set;

import static org.junit.Assert.*;

public class ConsoleOperationTargetTest {
    private static ConsoleProjectAccess operator(boolean global) {
        return new ConsoleProjectAccess() {
            @Override public Scope current() {
                return new Scope(5L, Set.of(7L), Set.of("billing:view","billing:edit","billing:send","experiment:view","experiment:edit"),
                        false,global,global,Map.of(7L,Map.of("experiment:edit",global ? "DENY" : "ALLOW")));
            }
        };
    }

    private void authorize(ConsoleProjectAccess operator, String path, String action, Map<String,String> parts, Object body) throws Exception {
        var request = new MockHttpServletRequest("POST","/api/rule/"+path);
        request.setAttribute(ConsolePermissionInterceptor.AUTHORIZED_PERMISSION,action);
        request.setAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE,parts);
        var resources = new ConsoleResourceAccess(operator,null,null) {
            @Override public void requirePermission(String type, Long id, String code) {
                fail("不应将汇总或实验编码认作其他资源：" + type + "/" + id);
            }
        };
        var target = new ConsoleTargetAuthorization(operator,resources);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        try {
            target.preHandle(request,new MockHttpServletResponse(),null);
            if (body!=null) target.afterBodyRead(body,null,null,null,null);
        } finally { RequestContextHolder.resetRequestAttributes(); }
    }

    @Test public void summaryIdIsNotAConfigIdAndRefreshNeedsEveryProject() throws Exception {
        authorize(operator(false),"billing/summary/55/send","billing:send",Map.of("id","55"),Map.of());
        assertThrows(ConsoleAccessDeniedException.class, () -> authorize(operator(true),"billing/summary/refresh",
                "billing:edit",Map.of(),Map.of("summaryDate","2026-12-16")));
    }

    @Test public void experimentChecksResolvedProjectInsteadOfMissingRequestProject() throws Exception {
        authorize(operator(false),"experiment/execute/E","experiment:edit",Map.of("experimentCode","E"),new RuleExperimentExecuteRequest());
        var service = new RuleExperimentService();
        ReflectionTestUtils.setField(service,"consoleProjects",operator(true));
        var experiment = new RuleExperiment();
        experiment.setId(21L);
        experiment.setProjectId(7L);
        assertThrows(ConsoleAccessDeniedException.class, () -> ReflectionTestUtils.invokeMethod(service,"execute",
                experiment,"E",new RuleExperimentExecuteRequest(),null,false));
    }
}
