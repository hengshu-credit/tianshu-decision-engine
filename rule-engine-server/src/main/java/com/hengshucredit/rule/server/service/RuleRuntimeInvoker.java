package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.core.engine.ExecutionCapacityException;

import com.alibaba.fastjson.JSONObject;
import com.alibaba.qlexpress4.Express4Runner;
import com.alibaba.qlexpress4.runtime.function.CustomFunction;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.hengshucredit.rule.core.engine.QLExpressEngine;
import com.hengshucredit.rule.core.engine.RuleTerminationResultCollector;
import com.hengshucredit.rule.core.engine.RuleTerminationSignal;
import com.hengshucredit.rule.core.engine.RuleSuspensionSignal;
import com.hengshucredit.rule.core.engine.RuntimeContextBridge;
import com.hengshucredit.rule.core.trace.TraceIdGenerator;
import com.hengshucredit.rule.model.dto.RuleResult;
import com.hengshucredit.rule.model.dto.RuleTraceFrame;
import com.hengshucredit.rule.model.entity.RuleDefinition;
import com.hengshucredit.rule.model.entity.RuleDefinitionContent;
import com.hengshucredit.rule.model.entity.RuleDefinitionInputField;
import com.hengshucredit.rule.model.entity.RuleDefinitionOutputField;
import com.hengshucredit.rule.model.entity.RuleProject;
import com.hengshucredit.rule.model.entity.RulePublished;
import com.hengshucredit.rule.model.entity.RuleFunction;
import com.hengshucredit.rule.server.artifact.ArtifactRuntimeSnapshotService;
import com.hengshucredit.rule.server.mapper.RulePublishedMapper;
import com.hengshucredit.rule.server.ruletest.TestRunBindings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import jakarta.annotation.Resource;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/** 向 QL 执行器提供嵌套规则调用、版本选择与提前终止。进入根规则后绑定线程上下文，调用结束须在 finally 中退出会话。 */
@Service
public class RuleRuntimeInvoker {
    @Resource private RuleActionRuntimeService ruleActions;
    @Resource private PythonTraceValueFields pythonTraceValueFields;

    private static final Logger log = LoggerFactory.getLogger(RuleRuntimeInvoker.class);

    /** 生产测试与离线测试使用相同的原脚本位置，常规业务执行仍使用原编译脚本。 */
    static QLExpressEngine.PreparedScript prepareTestScript(QLExpressEngine engine,String script) {
        return engine.prepare(TestRunBindings.active() ? OfflineRuleRuntime.withCallSites(engine,script) : script);
    }
    private static final Class<?>[] ONE_STRING = new Class<?>[]{String.class};
    private static final Class<?>[] TWO_STRINGS = new Class<?>[]{String.class, String.class};
    private static final Class<?>[] THREE_STRINGS = new Class<?>[]{String.class, String.class, String.class};
    @Resource private RuleVersionBindingService versionBindingService;
    private static final Class<?>[] NO_ARGS = new Class<?>[]{};

    @Resource
    private RulePublishedMapper publishedMapper;

    @Resource
    private RuleDefinitionService definitionService;

    @Resource
    private RuleProjectService projectService;

    @Resource
    private VariableSourceResolver variableSourceResolver;

    @Resource
    private QLExpressEngine qlExpressEngine;

    @Resource
    private ExecutionParameterBinder executionParameterBinder;

    @Resource
    private RuleTraceRegistryService traceRegistryService;

    @Resource
    private ArtifactRuntimeSnapshotService artifactRuntimeSnapshotService;

    @Resource
    private FunctionRegistrar functionRegistrar;

    @Resource
    private RuleFunctionService functionService;

    @Resource
    private RuleFieldAnalyzer ruleFieldAnalyzer;

    @Resource
    private DataObjectFieldReferenceResolver dataObjectFieldReferenceResolver;

    @Resource
    private DataObjectSourceResolver dataObjectSourceResolver;

    private final AtomicBoolean registered = new AtomicBoolean(false);
    private final ThreadLocal<RuleExecutionSession> currentSession = new ThreadLocal<>();

    /**
     * 在首次使用时向指定运行器注册规则调用与受控终止函数。
     *
     * @param runner 接收规则内置方法的QL执行器
     */
    public void register(Express4Runner runner) {
        if (runner == null || !registered.compareAndSet(false, true)) {
            return;
        }
        try {
            registerRuleFunctions(runner);
        } catch (Exception e) {
            registered.set(false);
            log.warn("Register rule runtime functions failed: {}", e.getMessage());
        }
    }

    /** 生产和离线运行器各注册一次，规则调用仍由当前会话决定。 */
    void registerRuleFunctions(Express4Runner runner) {
        runner.addFunction("__testCallSite", (context, args) -> {
            Object value = args.getValue(0);
            var session = currentSession();
            if (session!=null && (session.offlineRow()!=null || TestRunBindings.active())
                    && args.getValue(1) instanceof String site && site.matches("QL:[0-9]+:[0-9]+")) {
                session.markCallSite(site);
            }
            return value;
        });
        runner.addFunctionOfServiceMethod("executeRule", this, "executeRule", ONE_STRING);
        runner.addFunctionOfServiceMethod("executeRuleField", this, "executeRuleField", TWO_STRINGS);
        runner.addFunctionOfServiceMethod("executeRuleById", this, "executeRuleById", ONE_STRING);
        runner.addFunctionOfServiceMethod("executeRuleFieldById", this, "executeRuleFieldById", TWO_STRINGS);
        runner.addFunctionOfServiceMethod("executeRuleVersionById", this, "executeRuleVersionById", TWO_STRINGS);
        runner.addFunctionOfServiceMethod("executeRuleVersionFieldById", this, "executeRuleVersionFieldById", THREE_STRINGS);
        runner.addFunctionOfServiceMethod("terminateAllRules", this, "terminateAllRules", NO_ARGS);
    }

    /**
     * 兼容只有规则编码和上下文的入口，按正式模式绑定根执行会话。
     *
     * @param ruleCode 规则编码，用于展示和兼容旧调用
     * @param projectId 业务所属项目主键，空值表示全局
     * @param projectCode 调用项目编码
     * @param context 当前脚本的可写运行上下文
     */
    public void enter(String ruleCode, Long projectId, String projectCode, Map<String, Object> context) {
        enter(ruleCode, projectId, projectCode, context, false);
    }

    /**
     * 为旧式调用构建临时规则描述，再按试算标识进入统一执行入口。
     *
     * @param ruleCode 规则编码，用于展示和兼容旧调用
     * @param projectId 业务所属项目主键，空值表示全局
     * @param projectCode 调用项目编码
     * @param context 当前脚本的可写运行上下文
     * @param testMode 是否使用试算执行路径
     */
    public void enter(String ruleCode, Long projectId, String projectCode,
                      Map<String, Object> context, boolean testMode) {
        RuleDefinition definition = new RuleDefinition();
        definition.setRuleCode(ruleCode);
        definition.setRuleName(ruleCode);
        definition.setProjectId(projectId);
        definition.setModelType("SCRIPT");
        definition.setScope(projectId != null && projectId > 0 ? "PROJECT" : "GLOBAL");
        enter(definition, projectCode, context, context, testMode);
    }

    /**
     * 使用定义所属项目和当前设计内容创建会话，分别保留可写字段与原始请求。
     *
     * @param definition 规则定义及其项目归属
     * @param projectCode 调用项目编码
     * @param values 本次运行共享的字段值映射
     * @param originalInput 进入规则前保存的原始输入
     * @param testMode 是否使用试算执行路径
     */
    public void enter(RuleDefinition definition, String projectCode,
                      Map<String, Object> values, Map<String, Object> originalInput,
                      boolean testMode) {
        enter(definition, definition == null ? null : definition.getProjectId(), projectCode,
                values, originalInput, testMode, resolveDefinitionModelJson(definition));
    }

    /**
     * 用调用方已经选定的设计内容建立根会话，项目身份沿用定义归属。
     *
     * @param definition 规则定义及其项目归属
     * @param projectCode 调用项目编码
     * @param values 本次运行共享的字段值映射
     * @param originalInput 进入规则前保存的原始输入
     * @param testMode 是否使用试算执行路径
     * @param modelJson 规则设计内容JSON
     */
    public void enter(RuleDefinition definition, String projectCode,
                      Map<String, Object> values, Map<String, Object> originalInput,
                      boolean testMode, String modelJson) {
        enter(definition, definition == null ? null : definition.getProjectId(), projectCode,
                values, originalInput, testMode, modelJson);
    }

    /**
     * 允许当前执行项目与定义归属不同，按实际请求项目建立会话。
     *
     * @param definition 规则定义及其项目归属
     * @param executionProjectId 根请求的实际执行项目主键
     * @param projectCode 调用项目编码
     * @param values 本次运行共享的字段值映射
     * @param originalInput 进入规则前保存的原始输入
     * @param testMode 是否使用试算执行路径
     */
    public void enter(RuleDefinition definition, Long executionProjectId, String projectCode,
                      Map<String, Object> values, Map<String, Object> originalInput,
                      boolean testMode) {
        enter(definition, executionProjectId, projectCode, values, originalInput,
                testMode, resolveDefinitionModelJson(definition));
    }

    /**
     * 以当前字段投影确定根输出列表，绑定传入的模型和运行上下文。
     *
     * @param definition 规则定义及其项目归属
     * @param executionProjectId 根请求的实际执行项目主键
     * @param projectCode 调用项目编码
     * @param values 本次运行共享的字段值映射
     * @param originalInput 进入规则前保存的原始输入
     * @param testMode 是否使用试算执行路径
     * @param modelJson 规则设计内容JSON
     */
    public void enter(RuleDefinition definition, Long executionProjectId, String projectCode,
                      Map<String, Object> values, Map<String, Object> originalInput,
                      boolean testMode, String modelJson) {
        enterInternal(definition, executionProjectId, projectCode, values, originalInput,
                testMode, modelJson, resolveOutputScriptNames(definition == null ? null : definition.getId()),
                null, null);
    }

    /**
     * 恢复请求时沿用已分配的根追踪号，其他配置与普通执行入口一致。
     *
     * @param definition 规则定义及其项目归属
     * @param executionProjectId 根请求的实际执行项目主键
     * @param projectCode 调用项目编码
     * @param values 本次运行共享的字段值映射
     * @param originalInput 进入规则前保存的原始输入
     * @param testMode 是否使用试算执行路径
     * @param modelJson 规则设计内容JSON
     * @param rootTraceId 根执行追踪标识
     */
    public void enter(RuleDefinition definition, Long executionProjectId, String projectCode,
                      Map<String, Object> values, Map<String, Object> originalInput,
                      boolean testMode, String modelJson, String rootTraceId) {
        enterInternal(definition, executionProjectId, projectCode, values, originalInput,
                testMode, modelJson, resolveOutputScriptNames(definition == null ? null : definition.getId()),
                null, rootTraceId);
    }

    /**
     * 以制品冻结的输出字段及依赖建立会话，避免运行中重读工作区字段。
     *
     * @param definition 规则定义及其项目归属
     * @param executionProjectId 根请求的实际执行项目主键
     * @param projectCode 调用项目编码
     * @param values 本次运行共享的字段值映射
     * @param originalInput 进入规则前保存的原始输入
     * @param testMode 是否使用试算执行路径
     * @param modelJson 规则设计内容JSON
     * @param runtimeSnapshot 本次规则绑定的冻结制品依赖
     */
    public void enterArtifact(RuleDefinition definition, Long executionProjectId, String projectCode,
                              Map<String, Object> values, Map<String, Object> originalInput,
                              boolean testMode, String modelJson,
                              ArtifactRuntimeSnapshotService.RuntimeSnapshot runtimeSnapshot) {
        enterInternal(definition, executionProjectId, projectCode, values, originalInput,
                testMode, modelJson, resolveOutputScriptNames(runtimeSnapshot == null
                        ? Collections.emptyList() : runtimeSnapshot.getOutputFields()), runtimeSnapshot, null);
    }

    /**
     * 为试算目标使用单独解析的输出定义，提前终止时也按此次试算结果收集输出。
     *
     * @param definition 规则定义及其项目归属
     * @param executionProjectId 根请求的实际执行项目主键
     * @param projectCode 调用项目编码
     * @param values 本次运行共享的字段值映射
     * @param originalInput 进入规则前保存的原始输入
     * @param modelJson 规则设计内容JSON
     * @param outputFields 已解析的输出字段
     */
    public void enterTest(RuleDefinition definition, Long executionProjectId, String projectCode,
                          Map<String, Object> values, Map<String, Object> originalInput, String modelJson,
                          List<RuleDefinitionOutputField> outputFields) {
        enterTest(definition, executionProjectId, projectCode, values, originalInput, modelJson, outputFields, null);
    }

    /** 工作区和草稿也必须沿用审批行的追踪号，仍按试算定义收集输出。 */
    void enterTest(RuleDefinition definition, Long executionProjectId, String projectCode,
                   Map<String,Object> values, Map<String,Object> originalInput, String modelJson,
                   List<RuleDefinitionOutputField> outputFields, String traceId) {
        enterInternal(definition, executionProjectId, projectCode, values, originalInput,
                true, modelJson, resolveOutputScriptNames(outputFields), null, traceId);
    }

    /**
     * 在恢复制品执行时同时绑定冻结依赖和原始根追踪号，保证嵌套调用归属一致。
     *
     * @param definition 规则定义及其项目归属
     * @param executionProjectId 根请求的实际执行项目主键
     * @param projectCode 调用项目编码
     * @param values 本次运行共享的字段值映射
     * @param originalInput 进入规则前保存的原始输入
     * @param testMode 是否使用试算执行路径
     * @param modelJson 规则设计内容JSON
     * @param runtimeSnapshot 本次规则绑定的冻结制品依赖
     * @param rootTraceId 根执行追踪标识
     */
    public void enterArtifact(RuleDefinition definition, Long executionProjectId, String projectCode,
                              Map<String, Object> values, Map<String, Object> originalInput,
                              boolean testMode, String modelJson,
                              ArtifactRuntimeSnapshotService.RuntimeSnapshot runtimeSnapshot,
                              String rootTraceId) {
        enterInternal(definition, executionProjectId, projectCode, values, originalInput,
                testMode, modelJson, resolveOutputScriptNames(runtimeSnapshot == null
                        ? Collections.emptyList() : runtimeSnapshot.getOutputFields()), runtimeSnapshot, rootTraceId);
    }

    /**
     * 创建根追踪帧并登记恢复身份，保存外层会话、绑定运行值与事件回调，退出时须由 exit 成对释放。
     *
     * @param definition 规则定义及其项目归属
     * @param executionProjectId 根请求的实际执行项目主键
     * @param projectCode 调用项目编码
     * @param values 本次运行共享的字段值映射
     * @param originalInput 进入规则前保存的原始输入
     * @param testMode 是否使用试算执行路径
     * @param modelJson 规则设计内容JSON
     * @param rootOutputScriptNames 提前终止时需要收集的根输出脚本名
     * @param runtimeSnapshot 本次规则绑定的冻结制品依赖
     * @param forcedRootTraceId 恢复时指定的根追踪号，空时生成
     */
    private void enterInternal(RuleDefinition definition, Long executionProjectId, String projectCode,
                               Map<String, Object> values, Map<String, Object> originalInput,
                               boolean testMode, String modelJson,
                               List<String> rootOutputScriptNames,
                               ArtifactRuntimeSnapshotService.RuntimeSnapshot runtimeSnapshot,
                               String forcedRootTraceId) {
        enterInternal(definition, executionProjectId, projectCode, values, originalInput, testMode, modelJson,
                rootOutputScriptNames, runtimeSnapshot, forcedRootTraceId, null);
    }

    void enterOffline(RuleTestTargetResolver.Target target, Map<String, Object> values, OfflineRuleRuntime.Row row) {
        var original = target.definition();
        var rule = new RuleDefinition();
        rule.setId(original.getId());
        rule.setScope(original.getScope());
        rule.setProjectId(original.getProjectId());
        rule.setRuleCode(original.getRuleCode());
        rule.setRuleName(original.getRuleName());
        rule.setModelType(target.modelType());
        var published = target.published();
        if (published != null) {
            rule.setExecutionVersion(published.getVersion());
            rule.setExecutionRevisionId(published.getRevisionId());
            rule.setExecutionArtifactDigest(published.getArtifactDigest());
        } else if (target.identity() != null) {
            var identity = target.identity();
            rule.setExecutionVersion(identity.getVersionNo());
            if (identity.getRevisionId() != null) rule.setExecutionRevisionId(Long.valueOf(identity.getRevisionId()));
            rule.setExecutionArtifactDigest(identity.getArtifactDigest());
        }
        enterInternal(rule, target.projectId(), published == null ? null : published.getProjectCode(),
                values, values, true, target.modelJson(), resolveOutputScriptNames(target.fields().getOutputFields()),
                target.snapshot(), row.traceId(), row);
        if (published != null) {
            var trace = currentSession().getRootTrace();
            trace.setVersionBindingId(published.getVersionBindingId());
            trace.setBindingGeneration(published.getBindingGeneration());
        }
    }

    private void enterInternal(RuleDefinition definition, Long executionProjectId, String projectCode,
                               Map<String, Object> values, Map<String, Object> originalInput,
                               boolean testMode, String modelJson, List<String> rootOutputScriptNames,
                               ArtifactRuntimeSnapshotService.RuntimeSnapshot runtimeSnapshot,
                               String forcedRootTraceId, OfflineRuleRuntime.Row offlineRow) {
        if (definition == null) {
            throw new IllegalArgumentException("规则定义不能为空");
        }
        RuleTraceFrame rootTrace = createTraceFrame(definition, projectCode, null, modelJson,
                forcedRootTraceId);
        rootTrace.setRuleVersion(definition.getExecutionVersion());
        rootTrace.setRevisionId(definition.getExecutionRevisionId());
        rootTrace.setArtifactDigest(definition.getExecutionArtifactDigest());
        var testAttempt = forcedRootTraceId == null || offlineRow != null ? null
                : com.hengshucredit.rule.server.ruletest.ProductionTestRecovery.current();
        if (offlineRow == null && forcedRootTraceId != null && !forcedRootTraceId.isBlank()) {
            if (forcedRootTraceId.length() < 7) {
                throw new IllegalArgumentException("恢复执行的 trace_id 格式无效");
            }
            rootTrace.setTraceId(forcedRootTraceId);
            // 生产测试的根与实验组在首次执行前已登记，不能再次插入或覆盖父追踪号。
            if (traceRegistryService != null && testAttempt == null) {
                com.hengshucredit.rule.model.entity.RuleTraceRegistry registry =
                        new com.hengshucredit.rule.model.entity.RuleTraceRegistry();
                registry.setTraceId(forcedRootTraceId);
                registry.setTraceType(forcedRootTraceId.substring(0, 2));
                registry.setScopeType(forcedRootTraceId.substring(2, 3));
                registry.setScopeCode(forcedRootTraceId.substring(3, 7));
                registry.setProjectId(executionProjectId);
                registry.setResourceType("RULE");
                registry.setResourceId(definition.getId());
                registry.setResourceCode(definition.getRuleCode());
                try {
                    traceRegistryService.registerExisting(registry);
                } catch (IllegalArgumentException duplicate) {
                    if (duplicate.getMessage() == null || !duplicate.getMessage().contains("已存在")) {
                        throw duplicate;
                    }
                }
            }
        }
        RuleExecutionSession session = new RuleExecutionSession(
                executionProjectId, projectCode, values, originalInput, testMode,
                definition.getRuleCode(), rootTrace, rootOutputScriptNames, runtimeSnapshot, currentSession.get());
        if (runtimeSnapshot != null) session.getInvocationCache().setRootVariables(runtimeSnapshot.getVariables());
        if (offlineRow != null) session.bindOfflineRow(offlineRow);
        else if (testAttempt != null) session.getRequestContext().restoreStartedAt(testAttempt.time());
        currentSession.set(session);
        session.bindContext();
        session.getRequestContext().setRootInput(session.getOriginalInput());
        RuntimeContextBridge.bind(this::writeRuntimeValue);
        RuntimeContextBridge.bindTraceEventListener(event -> {
            RuleTraceFrame currentTrace = session.currentTrace();
            if (session.isTraceEnabled() && currentTrace != null) {
                currentTrace.getEvents().add(event);
            }
        });
        Map<String, Object> ruleContext = new LinkedHashMap<>();
        ruleContext.put("id", definition.getId());
        ruleContext.put("code", definition.getRuleCode());
        ruleContext.put("name", hasText(definition.getRuleName())
                ? definition.getRuleName() : definition.getRuleCode());
        ruleContext.put("projectId", executionProjectId);
        ruleContext.put("projectCode", projectCode);
        ruleContext.put("traceId", rootTrace.getTraceId());
        ruleContext.put("modelType", definition.getModelType());
        ruleContext.put("version", definition.getExecutionVersion());
        ruleContext.put("revisionId", definition.getExecutionRevisionId());
        ruleContext.put("artifactDigest", definition.getExecutionArtifactDigest());
        RuntimeContextBridge.setRuleContext(ruleContext, Collections.<String>emptyList());
    }

    /**
     * 供变量解析和子规则调用复用当前线程上下文。
     *
     * @return 活动会话，未进入规则时为空
     */
    public RuleExecutionSession currentSession() {
        return currentSession.get();
    }

    /**
     * 在已绑定会话上调整表达式追踪开关，不改变执行身份。
     *
     * @param traceEnabled 是否采集追踪明细
     */
    public void setTraceEnabled(boolean traceEnabled) {
        RuleExecutionSession session = currentSession.get();
        if (session != null) session.setTraceEnabled(traceEnabled);
    }

    /**
     * 为回溯执行标记离线模式，供来源取值逻辑决定是否允许请求真实资源。
     *
     * @param offlineReplay 是否使用离线回放策略
     */
    public void setOfflineReplay(boolean offlineReplay) {
        RuleExecutionSession session = currentSession.get();
        if (session != null) session.setOfflineReplay(offlineReplay);
    }

    /**
     * 将当前来源调用的策略与授权上下文保存到会话，供子规则沿用。
     *
     * @param options 本次变量取值及调用策略
     */
    public void setSourceExecutionPolicy(VariableResolveOptions options) {
        RuleExecutionSession session = currentSession.get();
        if (session != null) session.setSourceExecutionPolicy(options);
    }

    /**
     * 结束根调用前汇总状态、耗时与表达式追踪，将根标识和可选的追踪树写回结果。
     *
     * @param result 本次规则运行的结果对象
     */
    public void completeRoot(RuleResult result) {
        RuleExecutionSession session = currentSession.get();
        if (session == null || result == null) {
            return;
        }
        RuleTraceFrame rootTrace = session.getRootTrace();
        rootTrace.setExpressionTrace(result.getTraces() == null
                ? Collections.<Object>emptyList() : result.getTraces());
        rootTrace.setStatus(result.isSuccess() ? "SUCCESS"
                : "WAITING_EXTERNAL".equals(result.getExecutionStatus()) ? "WAITING_EXTERNAL"
                : "THROTTLED".equals(result.getExecutionStatus()) ? "THROTTLED" : "FAILED");
        rootTrace.setDurationMs(result.getExecuteTimeMs());
        if (!session.isOfflineReplay() && session.isTraceEnabled() && pythonTraceValueFields != null) pythonTraceValueFields.publish(rootTrace);
        result.setTraceId(rootTrace.getTraceId());
        result.setTraces(session.isTraceEnabled() ? Collections.<Object>singletonList(rootTrace) : null);
    }

    /** 关闭当前请求的上下文，恢复前一层会话。最外层退出时移除线程绑定。 */
    public void exit() {
        RuleExecutionSession session = currentSession.get();
        if (session == null) return;
        session.closeContext();
        if (session.getPreviousSession() == null) currentSession.remove();
        else currentSession.set(session.getPreviousSession());
    }

    /**
     * 兼容按编码调用子规则的历史脚本，新的关联应使用定义主键。
     *
     * @param ruleCode 规则编码，用于展示和兼容旧调用
     * @return 子规则的业务输出
     */
    public Object executeRule(String ruleCode) {
        return doExecuteRule(ruleCode);
    }

    /**
     * 执行旧式编码引用的子规则并取指定结果。
     *
     * @param ruleCode 规则编码，用于展示和兼容旧调用
     * @param outputField 需要读取的返回字段名
     * @return 命中的输出字段值，结果缺失时为空
     */
    public Object executeRuleField(String ruleCode, String outputField) {
        Object result = doExecuteRule(ruleCode);
        return extractOutput(result, outputField);
    }

    /**
     * 按稳定定义主键执行子规则，避免规则编码修改影响引用。
     *
     * @param ruleId 脚本传入的规则定义主键文本
     * @return 子规则的执行结果
     */
    public Object executeRuleById(String ruleId) {
        return doExecuteRule(parseRuleId(ruleId), null);
    }

    /**
     * 按定义主键执行目标规则并读取一个字段。
     *
     * @param ruleId 脚本传入的规则定义主键文本
     * @param outputField 需要读取的返回字段名
     * @return 所选输出的值，未取得时为空
     */
    public Object executeRuleFieldById(String ruleId, String outputField) {
        Object result = doExecuteRule(parseRuleId(ruleId), null);
        return extractOutput(result, outputField);
    }

    /**
     * 按子规则主键与业务版本绑定定位确切的执行快照。
     *
     * @param ruleId 脚本传入的规则定义主键文本
     * @param bindingId 目标规则的业务版本绑定主键
     * @return 指定版本的业务输出
     */
    public Object executeRuleVersionById(String ruleId, String bindingId) {
        return doExecuteRule(parseRuleId(ruleId), null, parseRuleId(bindingId));
    }

    /**
     * 运行指定绑定版本后提取子规则的单个字段。
     *
     * @param ruleId 脚本传入的规则定义主键文本
     * @param bindingId 目标规则的业务版本绑定主键
     * @param field 待提取的输出字段名
     * @return 所选版本的对应输出值
     */
    public Object executeRuleVersionFieldById(String ruleId, String bindingId, String field) {
        return extractOutput(executeRuleVersionById(ruleId, bindingId), field);
    }

    /**
     * 脚本要求结束所有规则时抛出受控终止信号，根执行层负责收集已有输出。
     *
     * @return 此入口通过终止信号离开，不会正常返回
     */
    public Object terminateAllRules() {
        if (currentSession.get() == null) {
            throw new IllegalStateException("terminateAllRules 只能在规则执行过程中调用");
        }
        throw new RuleTerminationSignal();
    }

    /**
     * 提前终止时按根规则的输出声明从现有上下文提取结果。
     *
     * @return 已写入的根输出，无活动会话时为空映射
     */
    public Map<String, Object> collectTerminationResult() {
        RuleExecutionSession session = currentSession.get();
        if (session == null) {
            return Collections.emptyMap();
        }
        return RuleTerminationResultCollector.collect(
                session.getValues(), session.getRootOutputScriptNames());
    }

    /**
     * 从子规则的映射结果提取指定字段，未指定字段时沿用完整结果。
     *
     * @param result 子规则执行结果
     * @param outputField 需要读取的返回字段名
     * @return 匹配值或可直接返回的结果
     */
    private Object extractOutput(Object result, String outputField) {
        if (!hasText(outputField) || result == null) {
            return result;
        }
        if (result instanceof Map) {
            return ((Map<?, ?>) result).get(outputField);
        }
        if (result instanceof JSONObject) {
            return ((JSONObject) result).get(outputField);
        }
        return null;
    }

    /**
     * 将历史编码调用交由统一子规则执行路径处理。
     *
     * @param ruleCode 规则编码，用于展示和兼容旧调用
     * @return 调用返回的业务结果
     */
    private Object doExecuteRule(String ruleCode) {
        return doExecuteRule(null, ruleCode);
    }

    /**
     * 未指定固定版本时执行当前目标规则，保留主键与历史编码两种入口。
     *
     * @param definitionId 规则定义主键
     * @param ruleCode 规则编码，用于展示和兼容旧调用
     * @return 子规则结果
     */
    private Object doExecuteRule(Long definitionId, String ruleCode) {
        return doExecuteRule(definitionId, ruleCode, null);
    }

    /**
     * 解析导入制品的显式映射或当前可用版本，核对授权及递归调用环后进入子规则。完成时恢复父规则现场。
     *
     * @param definitionId 规则定义主键
     * @param ruleCode 规则编码，用于展示和兼容旧调用
     * @param bindingId 目标规则的业务版本绑定主键
     * @return 本次子规则的业务输出
     */
    private Object doExecuteRule(Long definitionId, String ruleCode, Long bindingId) {
        if (definitionId == null && !hasText(ruleCode)) {
            throw new IllegalArgumentException("调用规则标识不能为空");
        }
        RuleExecutionSession session = currentSession.get();
        if (session == null) {
            throw new IllegalStateException("executeRule 只能在规则执行过程中调用");
        }
        if (session.offlineRow() != null && !ModelFileStore.isLocalOnly()) {
            throw new IllegalStateException("离线子规则缺少本地只读制品上下文");
        }
        ArtifactRuntimeSnapshotService.RuntimeSnapshot callerArtifact = session.getCurrentArtifactSnapshot();
        if (callerArtifact != null && callerArtifact.isImported()) {
            if (definitionId == null) throw new IllegalStateException("导入制品的规则调用必须使用显式 ID 绑定");
            Long mapped = callerArtifact.getBindings().get("RULE:" + definitionId);
            if (mapped == null) throw new IllegalStateException("导入制品缺少规则绑定: " + definitionId);
            definitionId = mapped;
            if (bindingId != null) {
                Long mappedVersion = callerArtifact.getBindings().get("RULE_VERSION:" + bindingId);
                if (mappedVersion == null) throw new IllegalStateException("导入制品缺少指定版本绑定");
                bindingId = mappedVersion;
            }
        }
        var caller = VariableResolveOptions.currentProjectAuthContext();
        boolean institution = caller != null && caller.isInstitutionAccess();
        RuleDefinition definition = definitionId != null ? definitionService.getById(definitionId)
                : institution ? null : findDefinitionForTest(ruleCode, session.getCurrentProjectId());
        String targetRuleCode = definition != null && hasText(definition.getRuleCode())
                ? definition.getRuleCode() : ruleCode;
        if (session.getRuleStack().contains(targetRuleCode)) {
            throw new IllegalStateException("规则调用存在循环: "
                    + buildCyclePath(session.getRuleStack(), targetRuleCode));
        }
        // Resolve once per execution; never use the parent artifact's old bundled child.
        String referenceKey = (definitionId == null ? "legacy:" + ruleCode : definitionId.toString()) + ":" + (bindingId == null ? "LATEST" : bindingId);
        RulePublished published = session.getResolvedRules().get(referenceKey);
        if (published == null) {
            published = definitionId == null
                    ? findPublishedRule(ruleCode, session.getCurrentProjectId(), session.getCurrentProjectCode())
                    : findPublishedRule(definitionId, session.getCurrentProjectId(), session.getCurrentProjectCode());
            if (published != null && versionBindingService != null) published = versionBindingService.resolvePublished(published, bindingId);
            else if (bindingId != null) throw new IllegalStateException("版本解析服务不可用");
            if (published != null) session.getResolvedRules().put(referenceKey, published);
        }
        if (published == null) {
            throw new IllegalArgumentException("调用规则不存在、未编译或未发布: "
                    + (definitionId == null ? ruleCode : definitionId));
        }
        TestRunBindings.verify(published,bindingId);
        String compiledScript = published.getCompiledScript();
        Long targetDefinitionId = published.getDefinitionId();
        if (definition == null) {
            definition = definitionService.getById(targetDefinitionId);
            targetRuleCode = definition != null && hasText(definition.getRuleCode())
                    ? definition.getRuleCode() : published.getRuleCode();
        }
        if (institution && (definition == null
                || !java.util.Objects.equals(targetDefinitionId, definition.getId())
                || !caller.allowsDependency(definition.getScope(), definition.getProjectId())))
            throw new IllegalArgumentException("调用规则不可用");
        String publishedProjectCode = published == null ? null : published.getProjectCode();
        Long previousProjectId = session.getCurrentProjectId();
        String previousProjectCode = session.getCurrentProjectCode();
        var parentFrame = RuntimeContextBridge.currentContext().preserveRuleFrame();
        Long projectId = institution ? caller.getExecutionProjectId()
                : TestRunBindings.projectOr(definition != null ? definition.getProjectId() : previousProjectId);
        String projectCode = hasText(publishedProjectCode)
                ? publishedProjectCode : resolveProjectCode(projectId);
        ArtifactRuntimeSnapshotService.RuntimeSnapshot runtimeSnapshot = published.getArtifactId() == null ? null
                : artifactRuntimeSnapshotService.load(
                        published.getArtifactId(), targetDefinitionId, projectId);
        if (runtimeSnapshot != null) {
            if (hasText(runtimeSnapshot.getCompiledScript())) {
                compiledScript = runtimeSnapshot.getCompiledScript();
            }
            if (definition != null && hasText(runtimeSnapshot.getModelType())) {
                definition.setModelType(runtimeSnapshot.getModelType());
            }
        }
        String childModelJson = runtimeSnapshot != null && runtimeSnapshot.getModelJson() != null
                ? runtimeSnapshot.getModelJson() : published.getModelJson();
        RuleTraceFrame childTrace = createTraceFrame(definition, projectCode,
                session.currentTrace().getTraceId(), childModelJson, session.offlineRow() == null ? null : session.offlineRow().traceId());
        session.recordCallSite(childTrace);
        if (published != null) {
            childTrace.setRuleVersion(published.getVersion()); childTrace.setRevisionId(published.getRevisionId());
            childTrace.setArtifactDigest(published.getArtifactDigest()); childTrace.setVersionBindingId(published.getVersionBindingId());
            childTrace.setBindingGeneration(published.getBindingGeneration());
        }
        session.currentTrace().getChildren().add(childTrace);
        session.getTraceStack().addLast(childTrace);
        session.getRuleStack().addLast(targetRuleCode);
        long childStart = System.currentTimeMillis();
        com.hengshucredit.rule.core.engine.RequestContext.FunctionScope functionScope = null;
        try {
            Map<String, CustomFunction> functionBindings = Collections.emptyMap();
            if (session.offlineRow() == null && functionRegistrar != null) {
                List<RuleFunction> functions = runtimeSnapshot == null
                        ? functionService == null ? Collections.emptyList() : functionService.listByProject(projectId)
                        : runtimeSnapshot.getFunctions();
                functionBindings = functionRegistrar.prepareFunctions(functions, qlExpressEngine.getRunner());
                functionScope = session.getRequestContext().bindFunctions(functionBindings);
            }
            QLExpressEngine.PreparedScript preparedScript = session.offlineRow() == null
                    ? prepareTestScript(qlExpressEngine,compiledScript) : null;
            if (session.offlineRow() == null && functionRegistrar != null) {
                functionRegistrar.validateFunctionBindings(preparedScript.functionNames(), functionBindings,
                        qlExpressEngine.getRunner());
            }
            session.setCurrentArtifactSnapshot(runtimeSnapshot);
            session.setCurrentProjectId(projectId);
            session.setCurrentProjectCode(projectCode);
            Map<String, Object> childRule = new LinkedHashMap<>();
            childRule.put("id", targetDefinitionId);
            childRule.put("code", targetRuleCode);
            childRule.put("name", definition != null && hasText(definition.getRuleName())
                    ? definition.getRuleName() : targetRuleCode);
            childRule.put("projectId", projectId);
            childRule.put("projectCode", projectCode);
            childRule.put("traceId", childTrace.getTraceId());
            childRule.put("version", published.getVersion());
            childRule.put("revisionId", published.getRevisionId());
            childRule.put("artifactDigest", published.getArtifactDigest());
            childRule.put("modelType", definition == null ? published.getModelType() : definition.getModelType());
            RuntimeContextBridge.setRuleContext(childRule, Collections.<String>emptyList());

            List<RuleDefinitionInputField> childFields = runtimeSnapshot != null ? runtimeSnapshot.getInputFields()
                    : session.offlineRow() == null ? definitionService.listInputFields(targetDefinitionId) : List.of();
            List<RuleDefinitionInputField> directFields = runtimeSnapshot == null
                    ? directInputFields(childModelJson, definition == null ? null : definition.getModelType(), projectId)
                    : frozenDirectInputFields(childModelJson, runtimeSnapshot, childFields,
                            published.getModelType());
            DataObjectFieldReferenceResolver.ReferencePlan referencePlan =
                    referencePlan(runtimeSnapshot, directFields);
            Set<String> explicitReferenceTargets =
                    referencePlan.captureExplicitTargets(session.getValues());
            if (session.offlineRow() != null) {
                referencePlan.apply(session.getValues(), explicitReferenceTargets);
                RuleResult child = session.offlineRow().evaluate(projectId, compiledScript, childTrace.getModelType(),
                        runtimeSnapshot, session.getValues(), false);
                return finishChild(childTrace, child, targetRuleCode);
            }
            VariableResolveOptions options = session.childSourceOptions();
            options.setInvocationCache(session.getInvocationCache());
            options.setStatusReferenceKeys(SourceStatusUsage.scan(childModelJson));
            Set<String> requiredNames = requiredInputNames(childFields);
            requiredNames.addAll(requiredInputNames(directFields));
            requiredNames.addAll(referencePlan.requiredSourceNames());
            if (childModelJson != null && !childModelJson.trim().isEmpty()) {
                try {
                    requiredNames.addAll(OperandDependencyCollector.collectReferenceDisplayCodes(
                            JSONObject.parseObject(childModelJson), "VARIABLE"));
                } catch (RuntimeException ignored) {
                    // 模型快照已在发布阶段校验；运行时不替换已记录的编译错误。
                }
            }
            options.setRequiredScriptNames(requiredNames);
            if (runtimeSnapshot != null) {
                com.hengshucredit.rule.server.derived.DerivedVariableService.prepareSnapshot(
                        options, childModelJson, runtimeSnapshot);
            }
            executionParameterBinder.bindRuleInputsInPlace(
                    referencePlan.mergeBindingFields(childFields),
                    session.getValues(), options);
            RuleResult result;
            try (var external = ruleActions == null ? null : ruleActions.bindExternalValues(projectId, session.getValues(), options, runtimeSnapshot);
                 var listWrites = ruleActions == null ? null : ruleActions.bindListWrites(projectId, options, runtimeSnapshot);
                 var context = RuleVariableExecutionContext.prepare(
                    runtimeSnapshot == null ? published.getModelType() : runtimeSnapshot.getModelType(),
                    session.getValues(), options, referencePlan, explicitReferenceTargets, () -> {
                        options.setRuntimeSnapshot(runtimeSnapshot);
                        options.setExecutionProjectId(projectId);
                        if (dataObjectSourceResolver != null) {
                            dataObjectSourceResolver.resolve(projectId, directFields, session.getValues(), options,
                                    runtimeSnapshot == null ? null : runtimeSnapshot.getDataObjectFields());
                        }
                        if (runtimeSnapshot == null) {
                            variableSourceResolver.resolveInto(projectId, session.getValues(), options);
                        } else {
                            variableSourceResolver.resolveIntoSnapshot(runtimeSnapshot.getVariables(),
                                    runtimeSnapshot.getModels(), runtimeSnapshot.getFunctions(), session.getValues(), options);
                        }
                    })) {
                result = qlExpressEngine.execute(preparedScript,
                        context, session.isTraceEnabled(), session.getRequestContext());
            }
            return finishChild(childTrace, result, targetRuleCode);
        } catch (RuleTerminationSignal e) {
            childTrace.setStatus("SUCCESS");
            throw e;
        } catch (RuleSuspensionSignal e) {
            childTrace.setStatus("WAITING_EXTERNAL");
            throw e;
        } catch (RuntimeException e) {
            ExecutionCapacityException capacity = ExecutionCapacityException.find(e);
            if (capacity != null) {
                childTrace.setStatus("THROTTLED");
                throw capacity;
            }
            childTrace.setStatus("FAILED");
            throw e;
        } finally {
            if (functionScope != null) functionScope.close();
            childTrace.setDurationMs(System.currentTimeMillis() - childStart);
            session.getRuleStack().removeLast();
            session.getTraceStack().removeLast();
            session.setCurrentProjectId(previousProjectId);
            session.setCurrentProjectCode(previousProjectCode);
            session.setCurrentArtifactSnapshot(callerArtifact);
            parentFrame.close();
        }
    }

    private Object finishChild(RuleTraceFrame childTrace, RuleResult result, String targetRuleCode) {
        childTrace.setExpressionTrace(result.getTraces() == null ? Collections.emptyList() : result.getTraces());
        childTrace.setStatus(result.isSuccess() ? "SUCCESS" : "FAILED");
        if (!result.isSuccess()) {
            throw new IllegalStateException("执行调用规则失败[" + targetRuleCode + "]: " + result.getErrorMessage());
        }
        return result.getResult();
    }

    /**
     * 为旧脚本按编码与当前项目范围选取发布记录。
     *
     * @param ruleCode 规则编码，用于展示和兼容旧调用
     * @param projectId 业务所属项目主键，空值表示全局
     * @param projectCode 调用项目编码
     * @return 可用的正式规则记录
     */
    private RulePublished findPublishedRule(String ruleCode, Long projectId, String projectCode) {
        LambdaQueryWrapper<RulePublished> wrapper = new LambdaQueryWrapper<RulePublished>()
                .eq(RulePublished::getRuleCode, ruleCode)
                .eq(RulePublished::getStatus, 1);
        applyProjectScope(wrapper, projectId, projectCode);
        return publishedMapper.selectOne(wrapper);
    }

    /**
     * 按定义主键和执行作用域定位子规则正式版本。
     *
     * @param definitionId 规则定义主键
     * @param projectId 业务所属项目主键，空值表示全局
     * @param projectCode 调用项目编码
     * @return 目标规则在授权范围内的发布记录
     */
    private RulePublished findPublishedRule(Long definitionId, Long projectId, String projectCode) {
        LambdaQueryWrapper<RulePublished> wrapper = new LambdaQueryWrapper<RulePublished>()
                .eq(RulePublished::getDefinitionId, definitionId)
                .eq(RulePublished::getStatus, 1);
        applyProjectScope(wrapper, projectId, projectCode);
        return publishedMapper.selectOne(wrapper);
    }

    /**
     * 将当前项目授权约束加入发布查询，机构调用沿用根执行项目。
     *
     * @param wrapper 待限定范围的发布记录查询
     * @param projectId 业务所属项目主键，空值表示全局
     * @param projectCode 调用项目编码
     */
    private void applyProjectScope(LambdaQueryWrapper<RulePublished> wrapper,
                                   Long projectId, String projectCode) {
        var caller = VariableResolveOptions.currentProjectAuthContext();
        if (caller != null && caller.isInstitutionAccess()) {
            RulePublishedMapper.restrictToExecutionProject(wrapper, caller.getExecutionProjectId());
        } else if (TestRunBindings.active()) {
            RulePublishedMapper.restrictToExecutionProject(wrapper,TestRunBindings.projectOr(projectId));
        } else if (hasText(projectCode) || projectId != null && projectId > 0) {
            RulePublishedMapper.restrictToProject(wrapper, projectId);
        }
    }

    /**
     * 在试算路径中按规则编码查找可见定义。
     *
     * @param ruleCode 规则编码，用于展示和兼容旧调用
     * @param projectId 业务所属项目主键，空值表示全局
     * @return 找到的试算定义，未匹配时为空
     */
    private RuleDefinition findDefinitionForTest(String ruleCode, Long projectId) {
        if (!hasText(ruleCode)) {
            return null;
        }
        LambdaQueryWrapper<RuleDefinition> wrapper = new LambdaQueryWrapper<RuleDefinition>()
                .eq(RuleDefinition::getRuleCode, ruleCode)
                .eq(RuleDefinition::getStatus, 1);
        if (projectId != null && projectId > 0) {
            wrapper.and(w -> w.eq(RuleDefinition::getProjectId, projectId)
                    .or().eq(RuleDefinition::getScope, "GLOBAL"));
        }
        return definitionService.getOne(wrapper, false);
    }

    /**
     * 从直接输入字段提取取值阶段依赖的脚本名。
     *
     * @param fields 本次规则直接使用的输入定义
     * @return 去重后的必要输入名称
     */
    private Set<String> requiredInputNames(List<RuleDefinitionInputField> fields) {
        Set<String> names = new LinkedHashSet<>();
        if (fields == null) return names;
        for (RuleDefinitionInputField field : fields) {
            if (field != null && hasText(field.getScriptName())) {
                names.add(field.getScriptName().trim());
            }
        }
        return names;
    }

    /**
     * 在试算时按模型原文和项目范围分析当前规则直接读取的字段。
     *
     * @param modelJson 规则设计内容JSON
     * @param modelType 设计器模型类型
     * @param projectId 业务所属项目主键，空值表示全局
     * @return 直接输入字段列表，无法解析来源时可为空列表
     */
    private List<RuleDefinitionInputField> directInputFields(
            String modelJson, String modelType, Long projectId) {
        if (ruleFieldAnalyzer == null || modelJson == null || modelJson.trim().isEmpty()) {
            return Collections.emptyList();
        }
        return ruleFieldAnalyzer.resolveDirectModelInputFields(modelJson, modelType, projectId);
    }

    /**
     * 依据制品与规则类型提取当前层直接输入，避免把嵌套规则字段重复算到父层。
     *
     * @param modelJson 规则设计内容JSON
     * @param snapshot 当前版本的冻结执行快照
     * @param fallback 缺少分析器时可用的输入列表
     * @param definitionModelType 定义中的设计器类型
     * @return 基于冻结定义选出的直接输入字段
     */
    private List<RuleDefinitionInputField> frozenDirectInputFields(
            String modelJson, ArtifactRuntimeSnapshotService.RuntimeSnapshot snapshot,
            List<RuleDefinitionInputField> fallback, String definitionModelType) {
        return ruleFieldAnalyzer == null
                ? (fallback == null ? Collections.emptyList() : fallback)
                : ruleFieldAnalyzer.extractFrozenModelInputFields(
                        modelJson, snapshot.getModelType() == null
                                ? definitionModelType : snapshot.getModelType(), snapshot);
    }

    /**
     * 区分实时与冻结来源，构造数据对象字段到变量的解析计划。
     *
     * @param runtimeSnapshot 本次规则绑定的冻结制品依赖
     * @param directFields 当前层直接访问的字段
     * @return 本层需要的对象引用计划
     */
    private DataObjectFieldReferenceResolver.ReferencePlan referencePlan(
            ArtifactRuntimeSnapshotService.RuntimeSnapshot runtimeSnapshot,
            List<RuleDefinitionInputField> directFields) {
        if (dataObjectFieldReferenceResolver == null) {
            return DataObjectFieldReferenceResolver.ReferencePlan.empty();
        }
        if (runtimeSnapshot == null) {
            return dataObjectFieldReferenceResolver.resolveLive(directFields);
        }
        return dataObjectFieldReferenceResolver.resolveSnapshot(
                directFields, runtimeSnapshot.getDataObjectFields(),
                runtimeSnapshot.getVariables());
    }

    /**
     * 根据规则当前定义收集终止时需要返回的字段名。
     *
     * @param definitionId 规则定义主键
     * @return 非空输出脚本名列表
     */
    private List<String> resolveOutputScriptNames(Long definitionId) {
        if (definitionService == null || definitionId == null) {
            return Collections.emptyList();
        }
        List<RuleDefinitionOutputField> fields = definitionService.listOutputFields(definitionId);
        if (fields == null || fields.isEmpty()) {
            return Collections.emptyList();
        }
        List<String> names = new java.util.ArrayList<>();
        for (RuleDefinitionOutputField field : fields) {
            if (field != null && hasText(field.getScriptName())) {
                names.add(field.getScriptName().trim());
            }
        }
        return names;
    }

    /**
     * 依据本次提供的输出投影收集名称，适用于试算与制品路径。
     *
     * @param fields 当前运行版本的输出字段
     * @return 输出字段在上下文中的脚本名
     */
    private List<String> resolveOutputScriptNames(List<RuleDefinitionOutputField> fields) {
        if (fields == null || fields.isEmpty()) return Collections.emptyList();
        List<String> names = new java.util.ArrayList<>();
        for (RuleDefinitionOutputField field : fields) {
            if (field != null && hasText(field.getScriptName())) {
                names.add(field.getScriptName().trim());
            }
        }
        return names;
    }

    /**
     * 为嵌套执行补充项目展示信息。
     *
     * @param projectId 业务所属项目主键，空值表示全局
     * @return 项目编码，缺少主键或记录时为空
     */
    private String resolveProjectCode(Long projectId) {
        if (projectId == null) {
            return null;
        }
        RuleProject project = projectService.getById(projectId);
        return project == null ? null : project.getProjectCode();
    }

    /**
     * 进入规则时按层级创建新追踪帧，根帧不需要父标识。
     *
     * @param definition 规则定义及其项目归属
     * @param projectCode 调用项目编码
     * @param parentTraceId 父规则追踪标识，根执行时为空
     * @param modelJson 规则设计内容JSON
     * @return 带执行范围的初始追踪记录
     */
    private RuleTraceFrame createTraceFrame(RuleDefinition definition, String projectCode,
                                            String parentTraceId, String modelJson) {
        return createTraceFrame(definition, projectCode, parentTraceId, modelJson, null);
    }

    /**
     * 登记或沿用给定追踪身份，补充规则类型、归属和模型快照。
     *
     * @param definition 规则定义及其项目归属
     * @param projectCode 调用项目编码
     * @param parentTraceId 父规则追踪标识，根执行时为空
     * @param modelJson 规则设计内容JSON
     * @param forcedTraceId 需要复用的追踪号，空时生成
     * @return 可挂到父级调用树的追踪帧
     */
    private RuleTraceFrame createTraceFrame(RuleDefinition definition, String projectCode,
                                            String parentTraceId, String modelJson,
                                            String forcedTraceId) {
        String modelType = definition != null && hasText(definition.getModelType())
                ? definition.getModelType() : "SCRIPT";
        Long projectId = definition == null ? null : definition.getProjectId();
        String definitionScope = definition == null ? null : definition.getScope();
        boolean global = "GLOBAL".equalsIgnoreCase(definitionScope)
                || projectId == null || projectId <= 0;
        String scopeType = global ? "G" : "P";
        String scopeCode = global || hasText(forcedTraceId) ? TraceIdGenerator.GLOBAL_SCOPE_CODE : resolveTraceScopeCode(projectId);
        String typeCode = TraceIdGenerator.ruleTypeCode(modelType);
        String ruleCode = definition == null ? null : definition.getRuleCode();
        String traceId = forcedTraceId != null && !forcedTraceId.isBlank() ? forcedTraceId
                : traceRegistryService == null
                ? TraceIdGenerator.generate(typeCode, scopeType, scopeCode)
                : traceRegistryService.allocate(typeCode, scopeType, scopeCode, projectId,
                        "RULE", definition == null ? null : definition.getId(), ruleCode, parentTraceId);

        RuleTraceFrame trace = new RuleTraceFrame();
        trace.setTraceId(traceId);
        trace.setRuleId(definition == null ? null : definition.getId());
        trace.setRuleCode(ruleCode);
        trace.setRuleName(definition != null && hasText(definition.getRuleName())
                ? definition.getRuleName() : ruleCode);
        trace.setModelType(modelType);
        trace.setModelJson(modelJson);
        trace.setScope(global ? "GLOBAL" : "PROJECT");
        trace.setStatus("RUNNING");
        return trace;
    }

    /**
     * 未直接指定模型原文时查询规则的当前工作区。
     *
     * @param definition 规则定义及其项目归属
     * @return 规则设计 JSON，未保存时为空
     */
    private String resolveDefinitionModelJson(RuleDefinition definition) {
        if (definitionService == null || definition == null || definition.getId() == null) {
            return null;
        }
        RuleDefinitionContent content = definitionService.getContent(definition.getId());
        return content == null ? null : content.getModelJson();
    }

    /**
     * 优先沿用项目已分配的追踪范围码，缺失时按项目主键生成。
     *
     * @param projectId 业务所属项目主键，空值表示全局
     * @return 构造追踪标识所需的项目范围码
     */
    private String resolveTraceScopeCode(Long projectId) {
        if (projectService != null) {
            RuleProject project = projectService.getById(projectId);
            if (project != null && hasText(project.getTraceScopeCode())) {
                return project.getTraceScopeCode();
            }
        }
        return TraceIdGenerator.projectScopeCode(projectId);
    }

    /**
     * 将运行时写回值沿点分路径写入当前上下文，缺少中间对象时创建映射。
     *
     * @param path 相对于根上下文的字段路径
     * @param value 需要写入的实际值
     */
    @SuppressWarnings("unchecked")
    private void writeRuntimeValue(String path, Object value) {
        RuleExecutionSession session = currentSession.get();
        if (session == null || !hasText(path)) {
            return;
        }
        String[] parts = path.split("\\.");
        Map<String, Object> current = session.getValues();
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i].trim();
            if (part.isEmpty()) continue;
            if (i == parts.length - 1) {
                current.put(part, value);
            } else {
                Object child = current.get(part);
                if (!(child instanceof Map)) {
                    child = new LinkedHashMap<String, Object>();
                    current.put(part, child);
                }
                current = (Map<String, Object>) child;
            }
        }
    }

    /**
     * 报告循环调用时串联当前栈与即将进入的规则。
     *
     * @param stack 当前规则调用栈
     * @param next 下一个规则标识
     * @return 便于定位循环的调用顺序文本
     */
    private static String buildCyclePath(Deque<String> stack, String next) {
        StringBuilder sb = new StringBuilder();
        boolean started = false;
        for (String item : stack) {
            if (!started && item.equals(next)) {
                started = true;
            }
            if (started) {
                if (sb.length() > 0) sb.append(" -> ");
                sb.append(item);
            }
        }
        if (sb.length() > 0) sb.append(" -> ");
        sb.append(next);
        return sb.toString();
    }

    /**
     * 在解析规则编码与字段路径前检查非空内容。
     *
     * @param value 待检查文本
     * @return 输入是否为有效非空白文本
     */
    private static boolean hasText(String value) {
        return value != null && !value.trim().isEmpty();
    }

    /**
     * 把脚本参数转换为规则或绑定的主键，空白或格式错误时报告调用问题。
     *
     * @param value 脚本携带的主键文本
     * @return 解析出的长整型标识
     */
    private static Long parseRuleId(String value) {
        if (!hasText(value)) {
            throw new IllegalArgumentException("调用规则ID不能为空");
        }
        try {
            return Long.valueOf(value.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("调用规则ID格式错误: " + value, e);
        }
    }

}
