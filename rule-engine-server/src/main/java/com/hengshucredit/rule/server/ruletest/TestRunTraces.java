package com.hengshucredit.rule.server.ruletest;

import com.hengshucredit.rule.core.trace.TraceIdGenerator;
import com.hengshucredit.rule.model.dto.RuleTestSchema;
import com.hengshucredit.rule.server.service.RuleDefinitionService;
import com.hengshucredit.rule.server.service.RuleExperimentService;
import com.hengshucredit.rule.server.service.RuleProjectService;
import com.hengshucredit.rule.server.service.RuleTraceRegistryService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import java.util.function.Supplier;

/** 生产测试由服务端统一分配原始追踪号。在批准后、首次派发前登记，断电也可按号定位。 */
@Component
@RequiredArgsConstructor
class TestRunTraces {
    private final RuleTraceRegistryService registry;
    private final RuleProjectService projects;
    private final RuleDefinitionService definitions;
    private final RuleExperimentService experiments;

    Supplier<String> allocator(TestRunRequest request, RuleTestSchema schema) {
        if (request.offline()) throw new IllegalArgumentException("离线测试不登记订单");
        Long projectId = request.projectId();
        boolean global = projectId == null || projectId <= 0;
        String type = request.experiment() ? TraceIdGenerator.moduleTypeCode("EXPERIMENT")
                : TraceIdGenerator.ruleTypeCode(schema.getExecutionIdentity().getModelType());
        String scope = global ? TraceIdGenerator.GLOBAL_SCOPE_CODE : projectScope(projectId);
        String code = request.experiment() ? experiments.getById(request.targetId()).getExperimentCode()
                : definitions.getById(request.targetId()).getRuleCode();
        return () -> registry.allocate(type,global ? "G" : "P",scope,projectId,request.targetType(),
                request.targetId(),code,null);
    }

    private String projectScope(Long projectId) {
        var project = projects.getById(projectId);
        if (project == null) throw new IllegalArgumentException("执行项目不可用");
        return project.getTraceScopeCode()!=null ? project.getTraceScopeCode()
                : TraceIdGenerator.projectScopeCode(projectId);
    }
}
