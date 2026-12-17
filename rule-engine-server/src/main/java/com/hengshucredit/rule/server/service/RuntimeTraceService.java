package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.core.engine.RuntimeContextBridge;
import com.hengshucredit.rule.core.trace.TraceIdGenerator;
import com.hengshucredit.rule.model.entity.RuleProject;
import org.springframework.stereotype.Service;

import jakarta.annotation.Resource;
import java.util.LinkedHashMap;
import java.util.Map;

/** 建立资源调用追踪，串联根请求、当前规则和单次模块调用的日志。 */
@Service
public class RuntimeTraceService {

    @Resource
    private RuleTraceRegistryService traceRegistryService;

    @Resource
    private RuleProjectService projectService;

    /**
     * 建立当前模块调用与根规则追踪的关联。调用入口见 {@code ExternalApiInvokeService.invokeSelected}。
     *
     * @param moduleType 业务模块类型
     * @param projectId 业务所属项目的主键
     * @param resourceId 资源在所属类型下的主键
     * @param resourceCode 资源编码
     * @return 模块追踪
     */
    public ModuleTrace startModule(String moduleType, Long projectId,
                                   Long resourceId, String resourceCode) {
        boolean global = projectId == null || projectId <= 0;
        String scopeType = global ? "G" : "P";
        String scopeCode = global
                ? TraceIdGenerator.GLOBAL_SCOPE_CODE : resolveProjectScopeCode(projectId);
        String typeCode = TraceIdGenerator.moduleTypeCode(moduleType);
        Object currentRuleTrace = RuntimeContextBridge.currentRule().get("traceId");
        String ruleTraceId = currentRuleTrace == null ? null : String.valueOf(currentRuleTrace);
        String traceId = traceRegistryService == null
                ? TraceIdGenerator.generate(typeCode, scopeType, scopeCode)
                : traceRegistryService.allocate(typeCode, scopeType, scopeCode, projectId,
                        moduleType, resourceId, resourceCode, ruleTraceId);

        Map<String, Object> event = new LinkedHashMap<>();
        event.put("type", "MODULE_CALL");
        event.put("traceId", traceId);
        event.put("ruleTraceId", ruleTraceId);
        event.put("moduleType", moduleType);
        event.put("resourceId", resourceId);
        event.put("resourceCode", resourceCode);
        event.put("status", "RUNNING");
        RuntimeContextBridge.addTraceEvent(event);
        return new ModuleTrace(traceId, ruleTraceId, System.currentTimeMillis(), event);
    }

    /**
     * 补充调用耗时、执行结果和失败信息。调用入口见 {@code VariableSourceResolver.resolveOneModel}。
     *
     * @param trace 当前追踪信息
     * @param success 本次处理是否成功
     * @param errorMessage 失败的具体说明
     * @param durationMs 耗时，单位为毫秒
     */
    public void completeModule(ModuleTrace trace, boolean success,
                               String errorMessage, Long durationMs) {
        if (trace == null) {
            return;
        }
        trace.event.put("status", success ? "SUCCESS" : "FAILED");
        trace.event.put("durationMs", durationMs == null
                ? System.currentTimeMillis() - trace.startTime : durationMs);
        if (errorMessage != null) {
            trace.event.put("errorMessage", errorMessage);
        }
    }

    /**
     * 更新模块调用的结构化诊断信息；与规则表达式追踪共用同一个模块事件。
     *
     * @param trace 当前追踪信息
     * @param details 明细
     */
    public void updateModuleDetails(ModuleTrace trace, Map<String, Object> details) {
        if (trace == null || details == null || details.isEmpty()) return;
        trace.event.putAll(details);
    }

    /**
     * 取得模块调用用于追踪的项目范围编码。供 {@code startModule} 使用。
     *
     * @param projectId 业务所属项目的主键
     * @return 模块调用用于追踪的项目范围编码
     */
    private String resolveProjectScopeCode(Long projectId) {
        if (projectService != null) {
            RuleProject project = projectService.getById(projectId);
            if (project != null && hasText(project.getTraceScopeCode())) {
                return project.getTraceScopeCode();
            }
        }
        return TraceIdGenerator.projectScopeCode(projectId);
    }

    /**
     * 判断文本是否包含非空白字符。
     *
     * @param value 待检查的文本，可为 null
     * @return 文本非空且含有非空白字符时返回true
     */
    private boolean hasText(String value) {
        return value != null && !value.trim().isEmpty();
    }

    /** 运行追踪使用的模块追踪。 */
    public static class ModuleTrace {
        private final String traceId;
        private final String ruleTraceId;
        private final long startTime;
        private final Map<String, Object> event;

        /**
         * 构造模块追踪，供运行追踪使用。
         *
         * @param traceId 执行追踪号
         * @param ruleTraceId 当前规则调用的追踪号
         * @param startTime 时间范围起点
         * @param event 当前处理的事件
         */
        private ModuleTrace(String traceId, String ruleTraceId, long startTime,
                            Map<String, Object> event) {
            this.traceId = traceId;
            this.ruleTraceId = ruleTraceId;
            this.startTime = startTime;
            this.event = event;
        }

        /**
         * 读取执行追踪号。
         *
         * @return 执行追踪号
         */
        public String getTraceId() {
            return traceId;
        }

        /**
         * 读取规则追踪主键。
         *
         * @return 当前规则调用的追踪号
         */
        public String getRuleTraceId() {
            return ruleTraceId;
        }
    }
}
