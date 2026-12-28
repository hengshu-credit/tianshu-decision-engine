package com.hengshucredit.rule.server.service;

import lombok.Data;
import com.hengshucredit.rule.core.engine.RequestContext;
import com.hengshucredit.rule.core.engine.RuntimeContextBridge;
import com.hengshucredit.rule.server.auth.ProjectAuthContext;

import java.time.LocalDateTime;
import java.util.Set;
import java.util.LinkedHashMap;
import java.util.Map;

/** 描述本次取值的项目身份、允许访问的来源和所需字段。执行期间会更新来源状态与调用缓存。 */
@Data
public class VariableResolveOptions implements com.hengshucredit.rule.core.engine.InputParameterBinder.SourceStatus {
    /**
     * 将当前选项转换为可供子规则继承的来源策略。调用入口见 {@code RuleExecutionSession.setSourceExecutionPolicy}。
     *
     * @return 来源执行策略
     */
    public com.hengshucredit.rule.core.engine.RequestContext.SourceExecutionPolicy sourceExecutionPolicy() {
        return new com.hengshucredit.rule.core.engine.RequestContext.SourceExecutionPolicy(
                offlineReplay, dryRun, skipApiSources, forceRefreshSource, listMatchTime);
    }

    /**
     * 根据父调用的取值策略初始化子规则选项。调用入口见 {@code RuleExecutionSession.childSourceOptions}。
     *
     * @param policy 本次生效的策略
     * @return 本次取值使用的选项
     */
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
    /**
     * 封装变量取值选项使用的分流实验分组。
     *
     * @param experimentId 分流实验主键
     * @param groupId 分组主键
     * @param groupType 分组类型
     * @param traceId 执行追踪号
     */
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

    /**
     * 封装变量取值选项使用的已核验身份。
     *
     * @param auth 已核验的调用身份、项目范围和凭据归属
     */
    private record VerifiedIdentity(ProjectAuthContext auth) implements RequestContext.CallIdentity {}

    /**
     * 将项目访问身份绑定到执行上下文。调用入口见 {@code RuleExecutionSession.setSourceExecutionPolicy}。
     *
     * @param context 请求上下文
     */
    void installCallIdentity(RequestContext context) {
        context.setCallIdentity(projectAuthContext == null ? null : new VerifiedIdentity(projectAuthContext));
    }

    /**
     * 从请求上下文取得项目身份。调用入口见 {@code currentProjectAuthContext}。
     *
     * @param context 请求上下文
     * @return 当前请求的访问身份及授权项目
     */
    static ProjectAuthContext projectAuthContext(RequestContext context) {
        return context.callIdentity() instanceof VerifiedIdentity identity ? identity.auth() : null;
    }

    /**
     * 获取当前线程绑定的项目调用身份。
     *
     * @return 当前请求的访问身份及授权项目
     */
    public static ProjectAuthContext currentProjectAuthContext() {
        return projectAuthContext(RuntimeContextBridge.currentContext());
    }
    /** Freeze business-version heads for one execution, including nested resource resolutions. */
    private Map<String, com.hengshucredit.rule.model.entity.GovernedResourceVersion> businessVersionHeads = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * 检查本次规则是否需要读取指定来源的状态。调用入口见 {@code DataObjectSourceResolver.resolve}。
     *
     * @param refType 与引用主键配套的资源类型
     * @param refId 被引用资源的主键
     * @return 本次规则是否需要读取指定来源的状态
     */
    public boolean requiresSourceStatus(String refType, Long refId) {
        return refId != null && refType != null && statusReferenceKeys != null
                && statusReferenceKeys.contains(statusKey(refType, refId));
    }

    /**
     * 记录本次取值的一个状态维度。调用入口见 {@code DataObjectSourceResolver.resolve}。
     *
     * @param refType 与引用主键配套的资源类型
     * @param refId 被引用资源的主键
     * @param dimension 要记录的来源状态维度
     * @param value 待处理的原值
     */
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

    /**
     * 把子任务取得的状态合入当前请求。调用入口见 {@code RuleIdempotencyService.restoreCheckpoint}。
     *
     * @param states 状态
     */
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

    /**
     * 按类型和主键生成来源状态索引。供 {@code recordSourceState} 使用。
     *
     * @param refType 与引用主键配套的资源类型
     * @param refId 被引用资源的主键
     * @return 状态键
     */
    private String statusKey(String refType, Long refId) {
        return refType.trim().toUpperCase() + ":" + refId;
    }

    /**
     * 建立常规规则执行的默认选项。
     *
     * @return 本次取值使用的选项
     */
    public static VariableResolveOptions defaults() {
        return new VariableResolveOptions();
    }

    /**
     * 生成控制台试算使用的变量解析选项。
     *
     * @return 本次取值使用的选项
     */
    public static VariableResolveOptions consoleTest() {
        var options = defaults();
        options.setPythonPreview(true);
        return options;
    }
}
