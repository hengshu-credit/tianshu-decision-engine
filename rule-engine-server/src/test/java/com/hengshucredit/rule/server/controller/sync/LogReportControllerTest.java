package com.hengshucredit.rule.server.controller.sync;

import com.hengshucredit.rule.model.ApiResponse;

import com.alibaba.fastjson.JSON;
import com.hengshucredit.rule.core.trace.TraceIdGenerator;
import com.hengshucredit.rule.model.dto.RuleTraceFrame;
import com.hengshucredit.rule.model.entity.RuleExecutionLog;
import com.hengshucredit.rule.model.entity.RuleDefinition;
import com.hengshucredit.rule.model.entity.RuleTraceRegistry;
import com.hengshucredit.rule.server.auth.ProjectAuthContext;
import com.hengshucredit.rule.server.auth.ProjectAuthType;
import com.hengshucredit.rule.server.service.RuleBillingService;
import com.hengshucredit.rule.server.service.RuleExecutionLogService;
import com.hengshucredit.rule.server.service.RuleTraceRegistryService;
import com.hengshucredit.rule.server.service.ClientExecutionLogIngestionService;
import org.junit.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

public class LogReportControllerTest {

    @Test
    public void cannotForgeServerOriginOrPersistenceIdentity() {
        CapturingLogService logService = new CapturingLogService();
        LogReportController controller = newController(logService, new CapturingBillingService());
        RuleExecutionLog log = new RuleExecutionLog();
        log.setRuleCode("RC_TEST");
        log.setSource("SERVER");
        log.setId(987L);
        log.setCreateTime(java.time.LocalDateTime.of(2000, 1, 1, 0, 0));
        log.setRootRuleId(123L);
        log.setExecutionProjectId(456L);
        log.setStartedAt(java.time.LocalDateTime.now());
        log.setHistoryFields("forged-fields");
        MockHttpServletRequest request = requestWithProject("RISK_DEMO");
        ProjectAuthContext.direct(1L, "RISK_DEMO", 11L, "BASIC_MAIN", ProjectAuthType.BASIC).attach(request);

        assertEquals("000000", controller.report(List.of(log), request).getCode());

        RuleExecutionLog saved = logService.saved.get(0);
        assertEquals("CLIENT", saved.getSource());
        assertNull(saved.getId());
        assertNull(saved.getCreateTime());
        assertEquals(Long.valueOf(1L), saved.getRootRuleId());
        assertEquals(Long.valueOf(1L), saved.getExecutionProjectId());
        assertNull(saved.getStartedAt());
        assertNull(saved.getHistoryFields());
    }

    @Test
    public void rejectsReportWithoutProjectScope() {
        LogReportController controller = newController(new CapturingLogService(), new CapturingBillingService());

        ApiResponse<Void> result = controller.report(Collections.singletonList(new RuleExecutionLog()), new MockHttpServletRequest());

        assertEquals("300001", result.getCode());
    }

    @Test
    public void rejectsLogFromOtherProject() {
        LogReportController controller = newController(new CapturingLogService(), new CapturingBillingService());
        MockHttpServletRequest request = requestWithProject("RISK_DEMO");
        ProjectAuthContext.direct(1L, "RISK_DEMO", 11L,
                "BASIC_MAIN", ProjectAuthType.BASIC).attach(request);
        RuleExecutionLog log = new RuleExecutionLog();
        log.setRuleCode("RC_TEST");
        log.setProjectCode("OTHER");

        ApiResponse<Void> result = controller.report(Collections.singletonList(log), request);

        assertEquals("301002", result.getCode());
    }

    @Test
    public void rejectsRuleOutsideAuthenticatedProjectEvenWhenProjectCodeIsBlank() {
        CapturingBillingService billingService = new CapturingBillingService();
        billingService.ruleAccessible = false;
        LogReportController controller = newController(new CapturingLogService(), billingService);
        RuleExecutionLog log = new RuleExecutionLog();
        log.setRuleCode("OTHER_PROJECT_RULE");

        MockHttpServletRequest request = requestWithProject("RISK_DEMO");
        ProjectAuthContext.direct(1L, "RISK_DEMO", 11L,
                "BASIC_MAIN", ProjectAuthType.BASIC).attach(request);

        ApiResponse<Void> result = controller.report(Collections.singletonList(log), request);

        assertEquals("301002", result.getCode());
    }

    @Test
    public void savesScopedLogsAndRecordsBilling() {
        CapturingLogService logService = new CapturingLogService();
        CapturingBillingService billingService = new CapturingBillingService();
        LogReportController controller = newController(logService, billingService);
        RuleExecutionLog log = new RuleExecutionLog();
        log.setRuleCode("RC_TEST");
        log.setSuccess(1);
        log.setExecuteTimeMs(12L);
        log.setAuthCode("FAKE_AUTH");
        log.setTokenCode("FAKE_TOKEN");
        log.setRevisionId(999L);
        log.setArtifactDigest("client-supplied-digest");

        MockHttpServletRequest request = requestWithProject("RISK_DEMO");
        ProjectAuthContext.temporary(1L, "RISK_DEMO", 11L, "BASIC_MAIN", ProjectAuthType.BASIC,
                21L, "TOKEN_A", "VALID").attach(request);
        ApiResponse<Void> result = controller.report(Collections.singletonList(log), request);

        assertEquals("000000", result.getCode());
        assertEquals(1, logService.saved.size());
        assertEquals("RISK_DEMO", logService.saved.get(0).getProjectCode());
        assertEquals("CLIENT", logService.saved.get(0).getSource());
        assertEquals(Long.valueOf(11L), logService.saved.get(0).getAuthId());
        assertEquals("BASIC_MAIN", logService.saved.get(0).getAuthCode());
        assertEquals(ProjectAuthType.BASIC, logService.saved.get(0).getAuthType());
        assertEquals(Long.valueOf(21L), logService.saved.get(0).getTokenId());
        assertEquals("TOKEN_A", logService.saved.get(0).getTokenCode());
        assertEquals("VALID", logService.saved.get(0).getAuthPhase());
        assertEquals(Long.valueOf(12L), logService.saved.get(0).getRevisionId());
        assertEquals("server-artifact-digest", logService.saved.get(0).getArtifactDigest());
        assertEquals(1, billingService.billed.size());
        assertEquals("RC_TEST", billingService.billed.get(0).getRuleCode());
        assertEquals("BASIC_MAIN", billingService.authContext.getAuthCode());
    }

    @Test
    public void registersClientRootAndChildTraceWithDatabaseUniqueness() {
        CapturingTraceRegistryService traceRegistryService = new CapturingTraceRegistryService();
        LogReportController controller = newController(
                new CapturingLogService(), new CapturingBillingService(), traceRegistryService);
        RuleTraceFrame root = trace("SCRIPT", "RC_TEST", "QL", null);
        RuleTraceFrame child = trace("RULE_SET", "RC_CHILD", "RS", root.getTraceId());
        root.getChildren().add(child);
        RuleExecutionLog log = new RuleExecutionLog();
        log.setRuleCode("RC_TEST");
        log.setTraceId(root.getTraceId());
        log.setTraceInfo(JSON.toJSONString(Collections.singletonList(root)));

        MockHttpServletRequest request = requestWithProject("RISK_DEMO");
        ProjectAuthContext.direct(1L, "RISK_DEMO", 11L,
                "BASIC_MAIN", ProjectAuthType.BASIC).attach(request);
        ApiResponse<Void> result = controller.report(Collections.singletonList(log), request);

        assertEquals("000000", result.getCode());
        assertEquals(2, traceRegistryService.saved.size());
        assertEquals(1, traceRegistryService.saved.stream().filter(row -> root.getTraceId().equals(row.getTraceId())).count());
        assertEquals(root.getTraceId(), traceRegistryService.saved.stream()
                .filter(row -> child.getTraceId().equals(row.getTraceId())).findFirst().orElseThrow().getParentTraceId());
    }

    @Test
    public void validatesWholeBatchBeforeRegisteringAnyClientTrace() {
        CapturingTraceRegistryService traceRegistryService = new CapturingTraceRegistryService();
        LogReportController controller = newController(
                new CapturingLogService(), new CapturingBillingService(), traceRegistryService);
        RuleTraceFrame root = trace("SCRIPT", "RC_TEST", "QL", null);
        RuleExecutionLog valid = new RuleExecutionLog();
        valid.setRuleCode("RC_TEST");
        valid.setTraceId(root.getTraceId());
        valid.setTraceInfo(JSON.toJSONString(Collections.singletonList(root)));
        RuleExecutionLog invalid = new RuleExecutionLog();
        invalid.setRuleCode("RC_OTHER");
        invalid.setProjectCode("OTHER_PROJECT");

        MockHttpServletRequest request = requestWithProject("RISK_DEMO");
        ProjectAuthContext.direct(1L, "RISK_DEMO", 11L,
                "BASIC_MAIN", ProjectAuthType.BASIC).attach(request);
        ApiResponse<Void> result = controller.report(java.util.Arrays.asList(valid, invalid), request);

        assertEquals("301002", result.getCode());
        assertEquals(0, traceRegistryService.saved.size());
    }

    private RuleTraceFrame trace(String modelType, String ruleCode, String typeCode, String parentTraceId) {
        RuleTraceFrame trace = new RuleTraceFrame();
        trace.setTraceId(TraceIdGenerator.generate(typeCode, "P", "0001"));
        trace.setModelType(modelType);
        trace.setRuleCode(ruleCode);
        trace.setScope("PROJECT");
        return trace;
    }

    private static MockHttpServletRequest requestWithProject(String projectCode) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute("projectId", 1L);
        request.setAttribute("projectCode", projectCode);
        return request;
    }

    private static LogReportController newController(RuleExecutionLogService logService,
                                                     RuleBillingService billingService) {
        return newController(logService, billingService, new CapturingTraceRegistryService());
    }

    private static LogReportController newController(RuleExecutionLogService logService,
                                                     RuleBillingService billingService,
                                                     RuleTraceRegistryService traceRegistryService) {
        LogReportController controller = new LogReportController();
        ClientExecutionLogIngestionService ingestion = new ClientExecutionLogIngestionService();
        setField(ingestion, "logService", logService);
        setField(ingestion, "billingService", billingService);
        setField(ingestion, "traceRegistryService", traceRegistryService);
        setField(controller, "ingestionService", ingestion);
        return controller;
    }

    private static void setField(Object target, String name, Object value) {
        try {
            Field field = target.getClass().getDeclaredField(name);
            field.setAccessible(true);
            field.set(target, value);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static class CapturingLogService extends RuleExecutionLogService {
        private final List<RuleExecutionLog> saved = new ArrayList<>();

        @Override
        public void applyPublishedAttribution(RuleExecutionLog log, String authenticatedProjectCode) {
            log.setRuleVersion(4);
            log.setRevisionId(12L);
            log.setArtifactDigest("server-artifact-digest");
        }

        @Override
        public boolean saveBatch(Collection<RuleExecutionLog> entityList) {
            saved.addAll(entityList);
            return true;
        }
    }

    private static class CapturingBillingService extends RuleBillingService {
        private final List<RuleExecutionLog> billed = new ArrayList<>();
        private boolean ruleAccessible = true;
        private ProjectAuthContext authContext;

        @Override
        public boolean isRuleAccessible(Long projectId, String ruleCode) {
            return ruleAccessible;
        }

        @Override
        protected RuleDefinition findDefinitionByRuleCode(String code, Long projectId) {
            RuleDefinition rule = new RuleDefinition();
            rule.setId("RC_CHILD".equals(code) ? 2L : 1L);
            rule.setRuleCode(code);
            rule.setScope("PROJECT");
            rule.setModelType("RC_CHILD".equals(code) ? "RULE_SET" : "SCRIPT");
            return rule;
        }

        @Override
        public void recordEngineExecutionLog(RuleExecutionLog log, ProjectAuthContext context) {
            billed.add(log);
            authContext = context;
        }
    }

    private static class CapturingTraceRegistryService extends RuleTraceRegistryService {
        private final List<RuleTraceRegistry> saved = new ArrayList<>();

        @Override
        public boolean registerClientTrace(RuleTraceRegistry registry) {
            saved.add(registry);
            return true;
        }
    }
}
