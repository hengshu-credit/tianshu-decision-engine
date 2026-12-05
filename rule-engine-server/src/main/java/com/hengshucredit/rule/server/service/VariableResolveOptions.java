package com.hengshucredit.rule.server.service;

import lombok.Data;
import com.hengshucredit.rule.core.engine.RequestContext;
import com.hengshucredit.rule.core.engine.RuntimeContextBridge;
import com.hengshucredit.rule.server.auth.ProjectAuthContext;

import java.time.LocalDateTime;
import java.util.Set;
import java.util.LinkedHashMap;
import java.util.Map;

@Data
public class VariableResolveOptions {
    public com.hengshucredit.rule.core.engine.RequestContext.SourceExecutionPolicy sourceExecutionPolicy() {
        return new com.hengshucredit.rule.core.engine.RequestContext.SourceExecutionPolicy(
                offlineReplay, dryRun, skipApiSources, forceRefreshSource, listMatchTime);
    }

    public static VariableResolveOptions fromSourceExecutionPolicy(
            com.hengshucredit.rule.core.engine.RequestContext.SourceExecutionPolicy policy) {
        VariableResolveOptions options = defaults();
        options.setOfflineReplay(policy.offlineReplay());
        options.setDryRun(policy.dryRun());
        options.setSkipApiSources(policy.skipApiSources());
        options.setForceRefreshSource(policy.forceRefreshSource());
        options.setListMatchTime(policy.listMatchTime());
        return options;
    }

    private boolean skipApiSources;
    /** 影子/空跑执行只允许计算，不提交名单等规则副作用。 */
    private boolean dryRun;
    public record ExperimentGroup(Long experimentId, Long groupId, String groupType, String traceId) {}
    private ExperimentGroup experimentGroup;
    /** 仅使用已装载的历史来源结果；缺失来源写入 null，禁止访问线上数据源。 */
    private boolean offlineReplay;
    private boolean forceRefreshSource;
    /** 仅沿直接引用向上游展开依赖，不根据已满足输入推导无关的下游模型。 */
    private boolean requiredNamesUpstreamOnly;
    private LocalDateTime listMatchTime;
    private Set<String> requiredScriptNames;
    /** 模型中显式使用来源状态操作符的 refType:refId 集合。 */
    private Set<String> statusReferenceKeys;
    /** 本次执行的来源状态 sidecar，键严格为 refType:refId。 */
    private Map<String, Map<String, Object>> sourceStates = new LinkedHashMap<>();
    /** 本次执行使用的冻结变量路径；null 表示尚未装载，不得将空快照回退为主表。 */
    private Map<String, String> variableReferencePaths;
    /** 衍生表达式使用的 ID 路径与函数快照，历史侧字段不参与本次请求的上游计算。 */
    private Map<String, String> derivedReferencePaths;
    /** 对象本身的路径，用于已有子字段优先；不改变冻结的字段 ID。 */
    private Map<String, String> dataObjectReferencePaths;
    private Map<Long, com.hengshucredit.rule.model.entity.RuleFunction> derivedFunctions;
    /** 同一根规则请求（含子规则）共享的外数调用 single-flight/cache。 */
    private VariableResolutionInvocationCache invocationCache;
    private Map<String, com.hengshucredit.rule.server.derived.HistoricalFieldDefinition> historyFieldDefinitions;
    private boolean captureDatabasePreview;
    private boolean explainTestValue;
    /** 外数请求配置沿用无副作用函数限制，固定版本也不能绕过。 */
    private boolean apiExpression;
    private java.util.List<Map<String, Object>> databasePreviewRows;
    private com.hengshucredit.rule.server.artifact.ArtifactRuntimeSnapshotService.RuntimeSnapshot runtimeSnapshot;
    /** 控制台单独按草稿身份记录根模型测试，依赖仍沿用各自的实际调用记录。 */
    private Long draftTestModelId;
    /** 仅显式的草稿/历史试跑允许在调用前恢复目标精确版本。 */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private boolean pythonPreview;
    /** 单模型试跑只向该根模型传递用户提交的原生参数，依赖模型仍只接收自己的绑定。 */
    private Long testedModelId;
    private Map<String, Object> testedModelInput;
    private Long executionProjectId;
    @com.fasterxml.jackson.annotation.JsonIgnore
    private ProjectAuthContext projectAuthContext;

    private record VerifiedIdentity(ProjectAuthContext auth) implements RequestContext.CallIdentity {}

    void installCallIdentity(RequestContext context) {
        context.setCallIdentity(projectAuthContext == null ? null : new VerifiedIdentity(projectAuthContext));
    }

    static ProjectAuthContext projectAuthContext(RequestContext context) {
        return context.callIdentity() instanceof VerifiedIdentity identity ? identity.auth() : null;
    }

    public static ProjectAuthContext currentProjectAuthContext() {
        return projectAuthContext(RuntimeContextBridge.currentContext());
    }
    /** Freeze business-version heads for one execution, including nested resource resolutions. */
    private Map<String, com.hengshucredit.rule.model.entity.GovernedResourceVersion> businessVersionHeads = new java.util.concurrent.ConcurrentHashMap<>();

    public boolean requiresSourceStatus(String refType, Long refId) {
        return refId != null && refType != null && statusReferenceKeys != null
                && statusReferenceKeys.contains(statusKey(refType, refId));
    }

    public void recordSourceState(String refType, Long refId, String dimension, Object value) {
        if (refType == null || refId == null || dimension == null) return;
        String key = statusKey(refType, refId);
        Map<String, Object> state = sourceStates.get(key);
        if (state == null) {
            state = new LinkedHashMap<>();
            sourceStates.put(key, state);
        }
        state.put(dimension.trim().toUpperCase(), value);
    }

    public void mergeSourceStates(Map<String, Map<String, Object>> states) {
        if (states == null || states.isEmpty()) return;
        for (Map.Entry<String, Map<String, Object>> entry : states.entrySet()) {
            Map<String, Object> state = sourceStates.get(entry.getKey());
            if (state == null) {
                state = new LinkedHashMap<>();
                sourceStates.put(entry.getKey(), state);
            }
            if (entry.getValue() != null) {
                state.putAll(entry.getValue());
            }
        }
    }

    private String statusKey(String refType, Long refId) {
        return refType.trim().toUpperCase() + ":" + refId;
    }

    public static VariableResolveOptions defaults() {
        return new VariableResolveOptions();
    }

    public static VariableResolveOptions consoleTest() {
        var options = defaults();
        options.setPythonPreview(true);
        return options;
    }
}
