package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.model.dto.RuleTraceFrame;
import com.hengshucredit.rule.server.artifact.ArtifactRuntimeSnapshotService;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 维护一次根规则执行和嵌套调用的现场。根制品、原始输入和输出契约保持根规则的归属，
 * 当前项目、制品和追踪栈则随子规则切换。会话只服务于本次调用。
 */
public class RuleExecutionSession {
    private final com.hengshucredit.rule.core.engine.RequestContext requestContext =
            new com.hengshucredit.rule.core.engine.RequestContext();
    private com.hengshucredit.rule.core.engine.RuntimeContextBridge.ContextScope contextScope;

    /** {@return 本次会话绑定的引擎请求上下文} */
    public com.hengshucredit.rule.core.engine.RequestContext getRequestContext() { return requestContext; }
    /** 安装本次请求的内置函数上下文。退出时须配对调用 closeContext 恢复先前绑定。 */
    void bindContext() { contextScope = com.hengshucredit.rule.core.engine.RuntimeContextBridge.install(requestContext); }
    /** 关闭本次规则请求的上下文绑定，恢复先前的执行现场。 */
    void closeContext() { contextScope.close(); }


    private Long currentProjectId;
    private String currentProjectCode;
    private final Map<String, Object> values;
    private final Map<String, Object> originalInput;
    private final boolean testMode;
    private final RuleExecutionSession previousSession;

    /**
     * 为嵌套执行结束后的恢复取得外层会话。
     *
     * @return 切入前的会话，没有上层调用时为空
     */
    RuleExecutionSession getPreviousSession() { return previousSession; }

    /**
     * 将当前来源访问策略及调用人身份安装到执行请求上下文。
     *
     * @param options 本次执行的变量来源解析选项
     */
    void setSourceExecutionPolicy(VariableResolveOptions options) {
        requestContext.setSourceExecutionPolicy(options.sourceExecutionPolicy());
        options.installCallIdentity(requestContext);
    }

    /**
     * 为子规则复制来源策略和项目鉴权身份，避免其字段选择污染父规则。
     *
     * @return 独立的变量取值选项，保留本次请求的访问约束
     */
    VariableResolveOptions childSourceOptions() {
        var options = VariableResolveOptions.fromSourceExecutionPolicy(requestContext.sourceExecutionPolicy());
        options.setProjectAuthContext(VariableResolveOptions.projectAuthContext(requestContext));
        return options;
    }
    private final List<String> rootOutputScriptNames;
    private final Deque<String> ruleStack = new ArrayDeque<>();
    private final Map<String, com.hengshucredit.rule.model.entity.RulePublished> resolvedRules = new LinkedHashMap<>();
    private VariableResolutionInvocationCache invocationCache = new VariableResolutionInvocationCache();
    private OfflineRuleRuntime.Row offlineRow;
    private String pendingCallSite;

    void markCallSite(String site) { pendingCallSite = site; }

    /** 调用点只属于当前执行会话，已执行的子规则才会消费对应位置。 */
    void recordCallSite(RuleTraceFrame frame) {
        if (pendingCallSite == null) return;
        frame.getEvents().add(Map.of("type", "CALL_SITE", "site", pendingCallSite,
                "siteName", "脚本位置 " + pendingCallSite.substring(3)));
        pendingCallSite = null;
    }
    void bindOfflineRow(OfflineRuleRuntime.Row row) {
        requestContext.startOffline(row.businessTime());
        offlineRow = row;
    }
    OfflineRuleRuntime.Row offlineRow() { return offlineRow; }
    /**
     * 接入实验分流阶段的调用缓存，保留本次根规则变量，复用已完成的来源调用。
     *
     * @param cache 同一根请求内共享的取值缓存
     */
    void useInvocationCache(VariableResolutionInvocationCache cache) {
        cache.setRootVariables(invocationCache.rootVariables());
        this.invocationCache = cache;
    }

    /**
     * 获取当前调用已定位的规则，供嵌套调用复用。
     *
     * @return 本会话持有的发布规则索引
     */
    Map<String, com.hengshucredit.rule.model.entity.RulePublished> getResolvedRules() { return resolvedRules; }
    /**
     * 取得各来源共享的请求级缓存。
     *
     * @return 当前执行使用的变量调用缓存
     */
    VariableResolutionInvocationCache getInvocationCache() { return invocationCache; }
    private final Deque<RuleTraceFrame> traceStack = new ArrayDeque<>();
    private final RuleTraceFrame rootTrace;
    private final ArtifactRuntimeSnapshotService.RuntimeSnapshot artifactRuntimeSnapshot;
    private ArtifactRuntimeSnapshotService.RuntimeSnapshot currentArtifactSnapshot;
    /**
     * 读取正在执行的规则对应的冻结依赖。
     *
     * @return 当前层的制品快照，无制品时可为空
     */
    ArtifactRuntimeSnapshotService.RuntimeSnapshot getCurrentArtifactSnapshot() { return currentArtifactSnapshot; }
    /**
     * 在进入或退出子规则时切换当前制品，根制品保持不变。
     *
     * @param snapshot 当前执行目标的冻结运行时快照
     */
    void setCurrentArtifactSnapshot(ArtifactRuntimeSnapshotService.RuntimeSnapshot snapshot) { currentArtifactSnapshot = snapshot; }

    /**
     * 在进入根规则时建立执行现场。
     *
     * @param projectId 当前执行项目主键
     * @param projectCode 对应项目编码，用于调用记录
     * @param values 可变执行参数，调用方与会话共享
     * @param originalInput 运行前快照。此处仅复制顶层，嵌套隔离由调用方完成
     * @param testMode 是否以测试模式进入
     * @param rootRuleCode 根规则编码，用作调用栈起点
     * @param rootTrace 根追踪帧，作为子规则追踪的父节点
     * @param rootOutputScriptNames 汇总根规则输出时使用的脚本名
     * @param artifactRuntimeSnapshot 已校验的根制品快照，实时执行时可为空
     * @param previousSession 进入前的外层会话，用于退出时恢复
     */
    RuleExecutionSession(Long projectId, String projectCode, Map<String, Object> values,
                         Map<String, Object> originalInput, boolean testMode,
                         String rootRuleCode, RuleTraceFrame rootTrace,
                         List<String> rootOutputScriptNames,
                         ArtifactRuntimeSnapshotService.RuntimeSnapshot artifactRuntimeSnapshot,
                         RuleExecutionSession previousSession) {
        requestContext.setRuleTraceEnabled(true);
        this.previousSession = previousSession;
        this.currentProjectId = projectId;
        this.currentProjectCode = projectCode;
        this.values = values == null ? new LinkedHashMap<String, Object>() : values;
        this.originalInput = originalInput == null
                ? new LinkedHashMap<>(this.values) : new LinkedHashMap<>(originalInput);
        this.testMode = testMode;
        this.rootOutputScriptNames = rootOutputScriptNames;
        this.rootTrace = rootTrace;
        this.artifactRuntimeSnapshot = artifactRuntimeSnapshot;
        this.currentArtifactSnapshot = artifactRuntimeSnapshot;
        if (rootRuleCode != null && !rootRuleCode.trim().isEmpty()) {
            this.ruleStack.addLast(rootRuleCode);
        }
        this.traceStack.addLast(rootTrace);
    }

    /** {@return 当前调用帧使用的执行项目主键，全局上下文中可能为空} */
    public Long getCurrentProjectId() {
        return currentProjectId;
    }

    /**
     * 更新当前调用层的项目主键，供嵌套资源取值使用。
     *
     * @param currentProjectId 本层实际执行项目
     */
    void setCurrentProjectId(Long currentProjectId) {
        this.currentProjectId = currentProjectId;
    }

    /** {@return 当前调用帧的项目编码，用于展示和日志关联} */
    public String getCurrentProjectCode() {
        return currentProjectCode;
    }

    /**
     * 切换当前规则所处的项目编码，供后续追踪和调用使用。
     *
     * @param currentProjectCode 当前调用层项目编码
     */
    void setCurrentProjectCode(String currentProjectCode) {
        this.currentProjectCode = currentProjectCode;
    }

    /** {@return 会随变量解析和动作写入而变化的共享执行参数} */
    public Map<String, Object> getValues() {
        return values;
    }

    /** {@return 初始化时保留的输入快照，调用方应按只读数据处理} */
    public Map<String, Object> getOriginalInput() {
        return originalInput;
    }

    /** {@return 是否通过测试入口建立会话} */
    public boolean isTestMode() {
        return testMode;
    }

    /** {@return 本次请求是否采集规则追踪} */
    public boolean isTraceEnabled() {
        return requestContext.isRuleTraceEnabled();
    }

    /** {@return 当前来源策略是否按离线回放处理} */
    public boolean isOfflineReplay() {
        return requestContext.sourceExecutionPolicy().offlineReplay();
    }

    /**
     * 标记本次运行是否按历史数据离线重放。
     *
     * @param offlineReplay 是否禁止重新访问真实外部来源
     */
    void setOfflineReplay(boolean offlineReplay) {
        VariableResolveOptions options = childSourceOptions();
        options.setOfflineReplay(offlineReplay);
        setSourceExecutionPolicy(options);
    }

    /**
     * 控制本次执行的轨迹采集。
     *
     * @param traceEnabled 是否记录追踪信息
     */
    void setTraceEnabled(boolean traceEnabled) {
        requestContext.setRuleTraceEnabled(traceEnabled);
    }

    /** {@return 根规则声明的输出名，用于汇总子规则调用完成后的结果} */
    public List<String> getRootOutputScriptNames() {
        return rootOutputScriptNames;
    }

    /**
     * 供规则调用进入和退出时维护当前路径。
     *
     * @return 会话的规则调用栈
     */
    Deque<String> getRuleStack() {
        return ruleStack;
    }

    /**
     * 读取嵌套规则使用的追踪层级。
     *
     * @return 当前会话的追踪节点栈
     */
    Deque<RuleTraceFrame> getTraceStack() {
        return traceStack;
    }

    /** {@return 整次执行的根追踪帧，子规则切换不会替换它} */
    public RuleTraceFrame getRootTrace() {
        return rootTrace;
    }

    /** {@return 根规则的冻结快照，使用实时元数据时可能为空} */
    public ArtifactRuntimeSnapshotService.RuntimeSnapshot getArtifactRuntimeSnapshot() {
        return artifactRuntimeSnapshot;
    }

    /**
     * 获取当前调用要追加事件的追踪节点。
     *
     * @return 追踪栈顶节点，未开始追踪时可为空
     */
    RuleTraceFrame currentTrace() {
        return traceStack.peekLast();
    }
}
