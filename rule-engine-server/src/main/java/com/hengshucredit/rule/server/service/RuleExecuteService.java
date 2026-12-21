package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.core.trace.ServiceTrace;
import com.hengshucredit.rule.core.engine.ExecutionCapacityException;

import com.alibaba.fastjson.JSON;
import com.alibaba.qlexpress4.runtime.function.CustomFunction;
import com.hengshucredit.rule.core.engine.QLExpressEngine;
import com.hengshucredit.rule.core.engine.RuntimeContextBridge;
import com.hengshucredit.rule.core.engine.RuleTerminationSignal;
import com.hengshucredit.rule.core.compiler.CompileResult;
import com.hengshucredit.rule.model.dto.RuleResult;
import com.hengshucredit.rule.model.dto.RuleTestExecutionIdentity;
import com.hengshucredit.rule.model.dto.RuleTestExecutionSource;
import com.hengshucredit.rule.model.dto.RuleTestSchema;
import com.hengshucredit.rule.model.entity.RuleDefinition;
import com.hengshucredit.rule.model.entity.RuleDefinitionContent;
import com.hengshucredit.rule.model.entity.RuleDefinitionInputField;
import com.hengshucredit.rule.model.entity.RuleDefinitionOutputField;
import com.hengshucredit.rule.model.entity.RuleExecutionLog;
import com.hengshucredit.rule.model.entity.RuleFunction;
import com.hengshucredit.rule.model.entity.RuleProject;
import com.hengshucredit.rule.model.entity.RulePublished;
import com.hengshucredit.rule.server.auth.ProjectAuthContext;
import com.hengshucredit.rule.server.artifact.ArtifactRuntimeSnapshotService;
import org.springframework.stereotype.Service;

import jakarta.annotation.Resource;
import java.lang.reflect.Array;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 服务端的规则执行入口。先决定运行哪一份设计，再绑定参数、变量来源和函数，
 * 最后收集业务输出、追踪与计费信息。排查线上与控制台差异时，先核对执行项目、修订和制品摘要。
 * <p>试算可能调用真实外部来源并写日志。预览脚本应走 RuleCompileService，
 * 仅需验证模型时无需进入这里。
 */
@Service
public class RuleExecuteService {
    @org.springframework.beans.factory.annotation.Autowired
    @org.springframework.context.annotation.Lazy
    private com.hengshucredit.rule.server.ruletest.TestRunDataService consoleTestData;
    @Resource @org.springframework.context.annotation.Lazy
    private com.hengshucredit.rule.server.ruletest.TestRunQueues testRunQueues;

    /** 旧控制台试算入口未持有执行授权，只能使用离线取值，禁止进入真实执行和计费链。 */
    public RuleResult consoleOffline(Long id, Map<String,Object> params, Long projectId, RuleTestTargetResolver.Target target) {
        java.util.function.Supplier<RuleResult> task = () ->
                ModelFileStore.localOnly(() -> runConsoleOffline(id, params, projectId, target));
        return testRunQueues == null ? task.get() : testRunQueues.callOffline(task);
    }

    private RuleResult runConsoleOffline(Long id, Map<String,Object> params, Long projectId, RuleTestTargetResolver.Target target) {
        if (target == null) {
            var source = new com.hengshucredit.rule.model.dto.RuleTestExecutionSource();
            source.setSourceType("WORKSPACE");
            target = resolveTestTarget(id, source, null, null, projectId);
        }
        var schema = consoleTestData.offlineSchema(target);
        var row = new LinkedHashMap<String, Object>(params == null ? Map.of() : params);
        row.putIfAbsent("trace_id", java.util.UUID.randomUUID().toString());
        row.putIfAbsent("create_time", LocalDateTime.now().format(java.time.format.DateTimeFormatter.ISO_LOCAL_DATE_TIME));
        return new com.hengshucredit.rule.server.ruletest.OfflineTestExecutor(this).execute(target,row,schema,false);
    }
    @Resource private RuleActionRuntimeService ruleActions;
    @Resource @org.springframework.context.annotation.Lazy private ResourceVersionService resourceVersions;
    @org.springframework.beans.factory.annotation.Value("${rule-engine.trace.max-persist-bytes:0}")
    private int maxPersistTraceBytes = 0;

    @org.springframework.beans.factory.annotation.Value("${rule-engine.trace.mask-paths:}")
    private String traceMaskPaths = "";

    @Resource
    private QLExpressEngine qlExpressEngine;

    @Resource
    private RuleDefinitionService definitionService;

    @Resource
    private RuleProjectService projectService;

    @Resource
    private RuleExecutionLogService logService;

    @Resource
    private RuleFunctionService functionService;

    @Resource
    private FunctionRegistrar functionRegistrar;

    @Resource
    private RuleBillingService billingService;

    @Resource
    private DecisionExecutionPersistence executionPersistence;

    @Resource
    private VariableSourceResolver variableSourceResolver;

    @Resource
    private ExternalApiConsumerService externalApiConsumerService;

    @Resource
    private RuleRuntimeInvoker runtimeRuleInvoker;

    @Resource
    private OfflineRuleRuntime offlineRuntime;

    @Resource
    private ExecutionParameterBinder executionParameterBinder;

    @Resource
    private RuleCompileService compileService;

    @Resource
    private RuleFieldAnalyzer ruleFieldAnalyzer;

    @Resource
    private RuleFieldValidationService fieldValidationService;

    @Resource
    private ArtifactRuntimeSnapshotService artifactRuntimeSnapshotService;
    @Resource
    private RuleTestTargetResolver testTargetResolver;
    @Resource
    private RuleReferenceNamespaceGuard namespaceGuard;

    @Resource
    private DataObjectFieldReferenceResolver dataObjectFieldReferenceResolver;

    @Resource
    private DataObjectSourceResolver dataObjectSourceResolver;

    @Resource
    private RuleIdempotencyService idempotencyService;

    @Resource
    private com.hengshucredit.rule.server.derived.DerivedVariableService derivedVariableService;

    /**
     * 在规则默认项目中试算已保存工作区。
     *
     * @param definitionId 规则定义主键
     * @param params 按规则字段组织的输入
     * @return 工作区试算结果
     */
    public RuleResult testExecute(Long definitionId, Map<String, Object> params) {
        return testExecute(definitionId, params, null);
    }

    /**
     * 在执行前固定控制台选中的测试来源，防止试算途中取到另一份设计。
     *
     * @param definitionId 规则定义主键
     * @param source 调用方已验证的 executionSource，指定草稿、快照、预览等来源
     * @param modelJson 未保存预览的模型文本，测试已保存目标时按来源协议省略
     * @param modelType 预览的模型类型
     * @param projectId 可选的执行项目，用于确定全局规则的调用范围
     * @return 目标身份、字段和可执行脚本，制品路径还带已校验的快照
     */
    public RuleTestTargetResolver.Target resolveTestTarget(Long definitionId, RuleTestExecutionSource source,
                                                          String modelJson, String modelType, Long projectId) {
        return testTargetResolver.resolve(definitionId, source, modelJson, modelType, projectId);
    }

    /**
     * 按已解析目标分派测试。冻结目标走制品执行路径，实时设计使用该目标自己的字段与脚本。
     *
     * @param target 同一次调用中 resolveTestTarget 返回的目标
     * @param params 业务输入，按规则字段原名传递
     * @return 带 executionIdentity 的执行结果，前端应与发起测试时的选择核对
     */
    public RuleResult testExecuteTarget(RuleTestTargetResolver.Target target, Map<String, Object> params) {
        var attempt = com.hengshucredit.rule.server.ruletest.ProductionTestRecovery.current();
        if (attempt == null) return executeTarget(target,params);
        var identity = target.identity();
        Long revision = identity.getRevisionId() == null ? null : Long.valueOf(identity.getRevisionId());
        String digest = identity.getArtifactDigest() == null ? identity.getModelDigest() : identity.getArtifactDigest();
        return attempt.rule("RULE",target.definition().getId(),revision,digest,
                attempt::traceId,null,() -> new ExecutionOutcome(executeTarget(target,params),Map.of())).getResult();
    }

    private RuleResult executeTarget(RuleTestTargetResolver.Target target, Map<String,Object> params) {
        RuleResult result;
        if (target.published() != null) {
            String projectCode = target.published().getProjectCode();
            if (projectCode == null && target.projectId() != null) {
                RuleProject project = projectService.getById(target.projectId());
                if (project != null) projectCode = project.getProjectCode();
                target.published().setProjectCode(projectCode);
            }
            ProjectAuthContext billingContext = target.projectId() == null ? null
                    : ProjectAuthContext.direct(target.projectId(), projectCode, null, null, null);
            result = executePublishedWithSnapshot(target.published(), params, target.projectId(), "CONSOLE_TEST",
                    VariableResolveOptions.consoleTest(), "SERVER", billingContext, true, true, true, target.snapshot()).getResult();
        } else {
            result = executeTest(target.definition(), target.compiledScript(), target.modelJson(), target.modelType(),
                    target.fields().getInputFields(), target.fields().getOutputFields(), params, target.projectId(), target.identity());
        }
        result.setExecutionIdentity(target.identity());
        return result;
    }

    /** 离线试算仅共享规则调用和输出语义，不进入来源、幂等恢复、日志或计费流程。 */
    public RuleResult executeOfflineTarget(RuleTestTargetResolver.Target target, Map<String, Object> params,
                                           RuleTestSchema schema, String traceId, LocalDateTime time, boolean collectTrace) {
        return ModelFileStore.localOnly(() -> runOfflineTarget(target, params, schema, traceId, time, collectTrace));
    }

    private RuleResult runOfflineTarget(RuleTestTargetResolver.Target target, Map<String, Object> params,
                                        RuleTestSchema schema, String traceId, LocalDateTime time, boolean collectTrace) {
        long start = System.nanoTime();
        var row = offlineRuntime.row(schema, traceId, time);
        Map<String, Object> values = snapshotMap(params);
        values.remove("__route_random");
        values.remove("create_time");
        values.remove("trace_id");
        runtimeRuleInvoker.enterOffline(target, values, row);
        try {
            runtimeRuleInvoker.setTraceEnabled(collectTrace);
            RuleResult result;
            try {
                values.putAll(RuntimeContextBridge.currentContext().engineFields());
                List<RuleDefinitionInputField> direct = target.snapshot() == null
                        ? directInputFields(target.modelJson(), target.modelType(), target.projectId())
                        : ruleFieldAnalyzer == null ? target.fields().getInputFields()
                        : ruleFieldAnalyzer.extractFrozenModelInputFields(target.modelJson(), target.modelType(), target.snapshot());
                var plan = referencePlan(target.snapshot(), direct);
                plan.apply(values, plan.captureExplicitTargets(values));
                if (fieldValidationService != null) fieldValidationService.validateInputFields(target.fields().getInputFields(), values);
                result = row.evaluate(target.projectId(), target.compiledScript(), target.modelType(),
                        target.snapshot(), values, target.published() == null);
            } catch (RuleTerminationSignal terminated) {
                result = new RuleResult();
                result.setSuccess(true);
                result.setResult(runtimeRuleInvoker.collectTerminationResult());
            } catch (RuntimeException failure) {
                result = failedResult(failure.getMessage());
                setFailureStatus(result, failure);
            }
            result.setExecutionIdentity(target.identity());
            if (target.published() != null) {
                result.setRevisionId(target.published().getRevisionId());
                result.setArtifactDigest(target.published().getArtifactDigest());
            }
            collectDeclaredOutputsIfNeeded(result, target.modelType());
            com.hengshucredit.rule.model.dto.ExecutionOutputCheck.apply(result);
            row.attachIssues(result);
            result.setExecuteTimeMs((System.nanoTime() - start) / 1_000_000);
            runtimeRuleInvoker.completeRoot(result);
            return result;
        } finally {
            runtimeRuleInvoker.exit();
        }
    }

    /**
     * 测试旧工作区最近一次编译成功的内容。没有成功的编译状态时直接返回失败。
     *
     * @param definitionId 规则定义主键
     * @param params 本次业务输入，可传空 Map
     * @param executionProjectId 显式指定的关联项目，省略时使用定义所属项目
     * @return 试算结果。需要指定修订或快照时使用 testExecuteTarget
     */
    public RuleResult testExecute(Long definitionId, Map<String, Object> params,
                                  Long executionProjectId) {
        RuleDefinition definition = definitionService.getById(definitionId);
        if (definition == null) {
            RuleResult r = new RuleResult();
            r.setSuccess(false);
            r.setErrorMessage("规则定义不存在");
            r.setPlatformCode(com.hengshucredit.rule.model.PlatformCode.RULE_NOT_FOUND.code());
            return r;
        }

        if (Integer.valueOf(-1).equals(definition.getStatus())) return failedResult("规则已删除，无法执行测试");
        if (!isValidTestProject(definition, executionProjectId)) {
            return failedResult("当前规则未关联到所选项目，无法按该项目执行测试");
        }

        RuleDefinitionContent content = definitionService.getContent(definitionId);
        namespaceGuard.requireLocalWorkspace(definition, content);
        if (content == null || content.getCompileStatus() == null || content.getCompileStatus() != 1) {
            RuleResult r = new RuleResult();
            r.setSuccess(false);
            r.setErrorMessage("规则尚未编译成功，请先编译");
            r.setPlatformCode(com.hengshucredit.rule.model.PlatformCode.RULE_COMPILE_ERROR.code());
            return r;
        }

        return executeTest(definition, content.getCompiledScript(), content.getModelJson(),
                definition.getModelType(),
                definitionService.listInputFields(definitionId), definitionService.listOutputFields(definitionId), params,
                effectiveProjectId(definition, executionProjectId), null);
    }

    /**
     * 按默认项目执行当前画布，避免创建临时草稿。
     *
     * @param definitionId 规则定义主键
     * @param modelJson 设计器中的模型文本
     * @param modelType 画布类型编码
     * @param params 本次业务输入
     * @return 试算结果或编译诊断
     */
    public RuleResult testExecutePreview(Long definitionId, String modelJson, String modelType,
                                         Map<String, Object> params) {
        return testExecutePreview(definitionId, modelJson, modelType, params,
                null);
    }

    /**
     * 兼容未指定 executionSource 的画布预览。用同一份模型编译脚本并解析字段，避免读取旧投影。
     *
     * @param definitionId 规则定义主键
     * @param modelJson 包含未保存修改的完整画布文本
     * @param modelType 空白时沿用定义中的模型类型
     * @param params 业务输入
     * @param executionProjectId 执行项目主键，允许为空
     * @return 编译失败的诊断或带追踪的试算结果，不保存画布
     */
    public RuleResult testExecutePreview(Long definitionId, String modelJson, String modelType,
                                         Map<String, Object> params,
                                         Long executionProjectId) {
        RuleDefinition definition = definitionService.getById(definitionId);
        if (definition == null) {
            return failedResult("规则定义不存在");
        }
        if (Integer.valueOf(-1).equals(definition.getStatus())) return failedResult("规则已删除，无法执行测试");
        if (!isValidTestProject(definition, executionProjectId)) {
            return failedResult("当前规则未关联到所选项目，无法按该项目执行测试");
        }
        Long effectiveProjectId = effectiveProjectId(
                definition, executionProjectId);
        namespaceGuard.requireLocalNamespace(definition, "WORKSPACE", definitionId);
        CompileResult compileResult = compileService.compilePreview(definitionId, modelJson, modelType);
        if (!compileResult.isSuccess()) {
            return failedResult(compileResult.getErrorMessage());
        }
        RuleFieldAnalyzer.ResolvedFields fields = ruleFieldAnalyzer.resolveFields(
                definitionId, modelJson, modelType, effectiveProjectId);
        String effectiveModelType = modelType == null || modelType.trim().isEmpty()
                ? definition.getModelType() : modelType.trim().toUpperCase(java.util.Locale.ROOT);
        return executeTest(definition, compileResult.getCompiledScript(), modelJson,
                effectiveModelType,
                fields.getInputFields(), fields.getOutputFields(), params, effectiveProjectId, null);
    }

    /**
     * 执行尚未冻结的设计。绑定当前项目函数和输入，在写入引擎内部字段前保存审计快照。<p>脚本、模型和输入输出字段必须来自同一目标。identity 为空时沿用旧工作区归属，否则日志使用所选修订和版本。离开会话前须完成输出检查和名单写入收尾。
     *
     * @param definition 目标规则定义及其项目归属
     * @param compiledScript 与当前规则模型匹配的已编译脚本
     * @param modelJson 待解析的规则模型 JSON 原文
     * @param modelType 选择规则编译和字段分析方式的设计器类型
     * @param inputFields 当前规则的输入字段定义
     * @param outputFields 规则输出字段配置
     * @param params 按原始字段名提供的执行参数
     * @param executionProjectId 实际发起本次执行的项目主键
     * @param identity 本次测试解析出的身份信息，可关联修订和制品
     * @return 使用当前项目配置执行的测试结果及可用诊断
     */
    private RuleResult executeTest(RuleDefinition definition, String compiledScript, String modelJson,
                                   String modelType,
                                   List<RuleDefinitionInputField> inputFields,
                                   List<RuleDefinitionOutputField> outputFields,
                                   Map<String, Object> params,
                                   Long executionProjectId, RuleTestExecutionIdentity identity) {
        List<RuleFunction> functions = functionService.listByProject(executionProjectId);
        Map<String, CustomFunction> functionBindings = prepareFunctions(functions);
        String funcPrefix = functionRegistrar.buildScriptFunctionPrefix(functions);
        String fullScript = funcPrefix.isEmpty() ? compiledScript : funcPrefix + "\n" + compiledScript;
        List<RuleDefinitionInputField> directFields = directInputFields(modelJson, modelType, executionProjectId);
        DataObjectFieldReferenceResolver.ReferencePlan referencePlan =
                referencePlan(null, directFields);
        Set<String> explicitReferenceTargets = referencePlan.captureExplicitTargets(params);
        VariableResolveOptions resolveOptions = withInputFields(
                VariableResolveOptions.consoleTest(), inputFields, modelJson, directFields);
        includeReferenceSources(resolveOptions, referencePlan);
        resolveOptions.setExecutionProjectId(executionProjectId);
        Map<String, Object> executeParams = bindAndValidateInputs(
                referencePlan.mergeBindingFields(inputFields), params, resolveOptions);
        Map<String, Object> originalInput = snapshotMap(executeParams);
        String recordedInput =
                SafeLogJson.output(
                        params == null ? originalInput : auditValue(params, originalInput));
        String projectCode = null;
        if (executionProjectId != null) {
            RuleProject project = projectService.getById(executionProjectId);
            if (project != null) {
                projectCode = project.getProjectCode();
            }
        }
        var recovery = idempotencyService == null ? null : idempotencyService.current();
        if (recovery == null) runtimeRuleInvoker.enterTest(definition, executionProjectId, projectCode,
                executeParams, originalInput, modelJson, outputFields);
        else {
            if (identity != null) {
                definition.setExecutionRevisionId(recovery.getCurrentRevisionId());
                definition.setExecutionVersion(identity.getVersionNo());
                definition.setExecutionArtifactDigest(identity.getArtifactDigest());
            }
            runtimeRuleInvoker.enterTest(definition, executionProjectId, projectCode,
                    executeParams, originalInput, modelJson, outputFields, recovery.getRootTraceId());
        }
        runtimeRuleInvoker.setSourceExecutionPolicy(resolveOptions);
        bindInvocationCache(resolveOptions);
        bindRecovery(resolveOptions, params, executeParams, null);
        long executionStart = System.currentTimeMillis();
        executeParams.putAll(RuntimeContextBridge.currentContext().engineFields());
        java.time.LocalDateTime historyStartedAt = RuntimeContextBridge.currentContext().startedAt();
        RuleResult result = new RuleResult();
        try (var ignored = RuntimeContextBridge.currentContext().bindFunctions(functionBindings);
             var externalValues = bindExternalApiValues(executionProjectId, executeParams, resolveOptions, null);
             var listWrites = ruleActions == null ? null : ruleActions.bindListWrites(executionProjectId, resolveOptions, null);
             var versionValues = resourceVersions == null ? null : resourceVersions.bind(executionProjectId, executeParams, resolveOptions)) {
            bindHistoryDefaults(executionProjectId, resolveOptions);
            try (var context = RuleVariableExecutionContext.prepare(modelType, executeParams,
                    resolveOptions, referencePlan, explicitReferenceTargets,
                    () -> {
                        if (dataObjectSourceResolver != null) {
                            dataObjectSourceResolver.resolve(executionProjectId, directFields,
                                    executeParams, resolveOptions);
                        }
                        variableSourceResolver.resolveInto(executionProjectId, executeParams, resolveOptions);
                    })) {
                result = qlExpressEngine.execute(RuleRuntimeInvoker.prepareTestScript(qlExpressEngine,fullScript), context, true,
                        RuntimeContextBridge.currentContext());
            }
        } catch (RuleTerminationSignal e) {
            result.setSuccess(true);
            result.setResult(runtimeRuleInvoker.collectTerminationResult());
        } catch (RuntimeException e) {
            result.setSuccess(false);
            result.setErrorMessage(e.getMessage());
            setFailureStatus(result, e);
        } finally {
            try {
                completeRootExecution(result, modelType, resolveOptions, executionStart);
                if (recovery != null) idempotencyService.checkpoint(recovery,
                        idempotencyService.snapshotCheckpoint(resolveOptions.getInvocationCache(), executeParams,
                                resolveOptions.getSourceStates()), recovery.getCurrentRevisionId(), recovery.getCurrentArtifactDigest());
            } finally {
                runtimeRuleInvoker.exit();
            }
        }

        RuleExecutionLog log = new RuleExecutionLog();
        log.setTraceId(result.getTraceId());
        log.setRuleCode(definition.getRuleCode());
        log.setProjectCode(projectCode);
        log.setRuleVersion(definition.getCurrentVersion());
        if (identity != null) {
            result.setExecutionIdentity(identity);
            result.setRevisionId(identity.getRevisionId() == null ? null : Long.valueOf(identity.getRevisionId()));
            result.setArtifactDigest(identity.getArtifactDigest());
            log.setRevisionId(result.getRevisionId());
            log.setRuleVersion(identity.getVersionNo());
            log.setArtifactDigest(identity.getArtifactDigest());
        }
        log.setModelType(definition.getModelType());
        log.setSource("SERVER");
        log.setRootRuleId(definition.getId());
        log.setExecutionProjectId(executionProjectId);
        log.setStartedAt(historyStartedAt);
        log.setHistoryFields(JSON.toJSONString(resolveOptions.getInvocationCache().historySnapshot(inputFields, originalInput, executeParams),
                com.alibaba.fastjson.serializer.SerializerFeature.WriteMapNullValue));
        fillExecutionLog(log, recordedInput, result, true);
        ProjectAuthContext billingContext = executionProjectId == null
                ? null : ProjectAuthContext.direct(
                executionProjectId, projectCode, null, null, null);
        definition.setExecutionTraceId(result.getTraceId());
        if (recovery != null) {
            result.setAttemptNo(recovery.getAttemptNo());
            result.setResumed(recovery.getAttemptNo() > 1);
            log.setAttemptNo(recovery.getAttemptNo());
            definition.setExecutionAttemptNo(recovery.getAttemptNo());
        }
        ServiceTrace.result(result, executionProjectId);
        persistExecution(log, definition, result, billingContext);

        return result;
    }

    /**
     * 收集声明的输出并完成根规则追踪。输出检查可能改变成功状态，名单写入须按检查后的状态收尾。
     * 此处保留运行会话，发布规则还要在退出前保存恢复检查点。
     *
     * @param result 本次执行结果，原地补充耗时、输出和追踪
     * @param modelType 本次实际执行的模型类型，决定如何处理显式返回值
     * @param options 本次调用的来源和名单写入上下文
     * @param executionStart 进入脚本执行阶段的时间戳，单位为毫秒
     */
    private void completeRootExecution(RuleResult result, String modelType, VariableResolveOptions options,
                                       long executionStart) {
        result.setExecuteTimeMs(System.currentTimeMillis() - executionStart);
        collectDeclaredOutputsIfNeeded(result, modelType);
        com.hengshucredit.rule.model.dto.ExecutionOutputCheck.apply(result);
        if (ruleActions != null) ruleActions.finishListWrites(options, result);
        runtimeRuleInvoker.completeRoot(result);
    }

    /**
     * 填充试算与正式执行共用的日志字段。项目归属、修订、制品与计费身份由各入口分别设置。
     *
     * @param log 已指定执行来源的日志对象
     * @param recordedInput 执行前生成的审计输入，不能从已被脚本修改的变量表反推
     * @param result 完成输出检查和根追踪后的结果
     * @param recordTrace 是否按脱敏路径与字节上限保存轨迹，不影响返回给调用方的结果
     */
    private void fillExecutionLog(RuleExecutionLog log, String recordedInput, RuleResult result, boolean recordTrace) {
        log.setInputParams(recordedInput);
        log.setOutputResult(SafeLogJson.output(result.getResult()));
        log.setSuccess(result.isSuccess() ? 1 : 0);
        log.setErrorMessage(result.getErrorMessage());
        log.setExecuteTimeMs(result.getExecuteTimeMs());
        if (recordTrace && result.getTraces() != null) {
            log.setTraceInfo(TracePayloadBudget.persist(result.getTraces(), traceMaskPaths, maxPersistTraceBytes));
        }
    }

    /**
     * 生成没有成功业务输出的执行结果，供试算入口返回失败原因。
     *
     * @param message 本次试算失败的具体原因
     * @return 带失败标记和说明的运行结果
     */
    private RuleResult failedResult(String message) {
        RuleResult result = new RuleResult();
        result.setSuccess(false);
        result.setErrorMessage(message);
        return result;
    }

    /**
     * 检查显式指定的执行项目能否使用目标规则。
     *
     * @param definition 目标规则定义及其项目归属
     * @param executionProjectId 实际发起本次执行的项目主键
     * @return 未指定测试项目或该项目已可访问规则时为 true
     */
    private boolean isValidTestProject(RuleDefinition definition,
                                       Long executionProjectId) {
        return executionProjectId == null
                || definitionService.isDefinitionAvailableInProject(
                definition.getId(), executionProjectId);
    }

    /**
     * 为项目自有和关联全局规则选择试算归属。
     *
     * @param definition 目标规则定义及其项目归属
     * @param executionProjectId 实际发起本次执行的项目主键
     * @return 优先取本次执行项目，未指定时使用规则归属
     */
    private Long effectiveProjectId(RuleDefinition definition,
                                    Long executionProjectId) {
        return executionProjectId == null
                ? definition.getProjectId() : executionProjectId;
    }

    /**
     * 以声明的输出字段收集可视化模型结果。SCRIPT 有显式结果时保留原值。决策表显式返回的 null 代表未命中，不能按缺少字段处理。
     *
     * @param result 当前执行结果及状态
     * @param modelType 选择规则编译和字段分析方式的设计器类型
     */
    private void collectDeclaredOutputsIfNeeded(RuleResult result, String modelType) {
        boolean visualModel = modelType != null && !"SCRIPT".equalsIgnoreCase(modelType.trim());
        if (result == null || !result.isSuccess() || (!visualModel && result.getResult() != null)) {
            return;
        }
        Map<String, Object> outputs = runtimeRuleInvoker.collectTerminationResult();
        if (!outputs.isEmpty()) {
            if ("TABLE".equalsIgnoreCase(modelType) && result.getResult() instanceof Map<?, ?> tableOutputs) {
                // 决策表的未命中字段会显式返回 null；仅旧脚本缺少该键时从会话补齐。
                Map<String, Object> projected = new LinkedHashMap<>(outputs);
                projected.replaceAll((name, value) -> tableOutputs.containsKey(name) ? tableOutputs.get(name) : value);
                result.setResult(projected);
            } else {
                result.setResult(outputs);
            }
        }
    }

    /**
     * 执行发布记录，沿用当前调用身份并采集、记录追踪。
     *
     * @param published 已选定版本的规则发布记录
     * @param params 本次原始业务输入
     * @param projectId 执行项目主键
     * @param clientAppName 调用应用名
     * @return 包含运行状态和业务输出的结果
     */
    public RuleResult executePublished(RulePublished published, Map<String, Object> params,
                                       Long projectId, String clientAppName) {
        return executePublished(published, params, projectId, clientAppName, null);
    }

    /**
     * 使用显式身份执行发布记录，默认采集和记录追踪。
     *
     * @param published 已选定版本的规则发布记录
     * @param params 本次原始业务输入
     * @param projectId 执行项目主键
     * @param clientAppName 调用应用名
     * @param authContext 上游验证的访问身份
     * @return 包含运行状态和业务输出的结果
     */
    public RuleResult executePublished(RulePublished published, Map<String, Object> params,
                                       Long projectId, String clientAppName,
                                       ProjectAuthContext authContext) {
        return executePublished(published, params, projectId, clientAppName, authContext, true, true);
    }

    /**
     * 以默认变量解析策略执行已选定的发布记录。规则数据源嵌套调用单独标为 INTERNAL_RULE。
     *
     * @param published 已校验访问范围和版本的发布记录
     * @param params 业务输入，未提供的字段保持缺失
     * @param projectId 调用所在项目主键
     * @param clientAppName 日志中的调用应用标识，不承担项目授权
     * @param authContext 上游鉴权得到的访问身份
     * @param collectTrace 是否采集本次执行轨迹
     * @param recordTrace 是否将已采集的轨迹写入日志
     * @return 业务结果及本次实际执行的修订和制品归属
     */
    public RuleResult executePublished(RulePublished published, Map<String, Object> params,
                                       Long projectId, String clientAppName,
                                       ProjectAuthContext authContext, boolean collectTrace,
                                       boolean recordTrace) {
        return executePublishedWithOptions(published, params, projectId, clientAppName,
                VariableResolveOptions.defaults(), "RULE_ENGINE_DATASOURCE".equals(clientAppName)
                        && !RuntimeContextBridge.currentContext().rootRule().isEmpty() ? "INTERNAL_RULE" : "CLIENT_SERVER", authContext,
                collectTrace, recordTrace).getResult();
    }

    /**
     * 按调用来源与变量策略执行，使用当前身份并记录追踪。
     *
     * @param published 已选定版本的规则发布记录
     * @param params 本次原始业务输入
     * @param projectId 执行项目主键
     * @param clientAppName 调用应用名
     * @param resolveOptions 本次执行专用的变量取值选项
     * @param source 日志与实验归属标识
     * @return 包含执行结果及内部运行参数的对象
     */
    public ExecutionOutcome executePublishedWithOptions(RulePublished published, Map<String, Object> params,
                                                        Long projectId, String clientAppName,
                                                        VariableResolveOptions resolveOptions,
                                                        String source) {
        return executePublishedWithOptions(published, params, projectId, clientAppName,
                resolveOptions, source, null);
    }

    /**
     * 按指定身份与变量策略执行并记录追踪。
     *
     * @param published 已选定版本的规则发布记录
     * @param params 本次原始业务输入
     * @param projectId 执行项目主键
     * @param clientAppName 调用应用名
     * @param resolveOptions 本次执行专用的变量取值选项
     * @param source 日志与实验归属标识
     * @param authContext 上游验证的访问身份
     * @return 包含执行结果及内部运行参数的对象
     */
    public ExecutionOutcome executePublishedWithOptions(RulePublished published, Map<String, Object> params,
                                                        Long projectId, String clientAppName,
                                                        VariableResolveOptions resolveOptions, String source,
                                                        ProjectAuthContext authContext) {
        return executePublishedWithOptions(published, params, projectId, clientAppName,
                resolveOptions, source, authContext, true, true);
    }

    /**
     * 分别控制轨迹的采集和日志记录，仍提交执行与计费信息。
     *
     * @param published 已选定版本的规则发布记录
     * @param params 本次原始业务输入
     * @param projectId 执行项目主键
     * @param clientAppName 调用应用名
     * @param resolveOptions 本次执行专用的变量取值选项
     * @param source 日志与实验归属标识
     * @param authContext 上游验证的访问身份
     * @param collectTrace 是否采集轨迹
     * @param recordTrace 是否将已采集的轨迹写入日志
     * @return 包含执行结果及内部运行参数的对象
     */
    public ExecutionOutcome executePublishedWithOptions(RulePublished published, Map<String, Object> params,
                                                        Long projectId, String clientAppName,
                                                        VariableResolveOptions resolveOptions, String source,
                                                        ProjectAuthContext authContext,
                                                        boolean collectTrace, boolean recordTrace) {
        return executePublishedWithOptions(published, params, projectId, clientAppName, resolveOptions, source,
                authContext, collectTrace, recordTrace, true);
    }

    /**
     * 执行指定发布记录并保留解析后的参数，供分流、回溯等上层流程使用。
     *
     * @param published 已选定版本的发布记录
     * @param params 调用方提交的原始业务参数
     * @param projectId 执行项目主键。机构访问还要检查授权项目绑定
     * @param clientAppName 调用应用标识
     * @param resolveOptions 本次调用独占的解析选项，执行中会填入来源状态与调用缓存
     * @param source 日志来源，如 CLIENT_SERVER 或 EXPERIMENT_ROUTE
     * @param authContext 访问身份，缺省时读取当前项目鉴权上下文
     * @param collectTrace 是否让执行器采集表达式轨迹
     * @param recordTrace 是否将已采集的轨迹写入执行日志
     * @param persistExecution 是否提交本次引擎日志和计费。关闭此开关仍可能调用外部来源
     * @return 规则结果及运行时参数，后者可能含中间值，不应直接透传给调用方
     */
    public ExecutionOutcome executePublishedWithOptions(RulePublished published, Map<String, Object> params,
                                                        Long projectId, String clientAppName,
                                                        VariableResolveOptions resolveOptions, String source,
                                                        ProjectAuthContext authContext,
                                                        boolean collectTrace, boolean recordTrace,
                                                        boolean persistExecution) {
        return executePublishedWithSnapshot(published, params, projectId, clientAppName, resolveOptions, source,
                authContext, collectTrace, recordTrace, persistExecution, null);
    }

    /**
     * 制品执行主流程。verifiedSnapshot 只接收本次测试目标已验证的快照，其他调用按发布记录的 artifactId 加载，无制品的历史记录才使用实时字段和函数。<p>在变量取值前恢复检查点，在退出根会话前保存本次进度。受控终止按成功收集输出，容量不足、外部等待和未知结果分别保留状态，供调用层判断如何继续。
     *
     * @param published 已发布规则及其执行内容
     * @param params 按原始字段名提供的执行参数
     * @param projectId 当前业务所属项目主键
     * @param clientAppName 记录调用来源的应用名
     * @param resolveOptions 本次变量解析所用的取值选项
     * @param source 本次执行的调用来源
     * @param authContext 已校验的调用方身份及令牌阶段，可为空
     * @param collectTrace 是否为当前调用采集执行轨迹
     * @param recordTrace 是否将执行轨迹写入日志
     * @param persistExecution 是否持久化本次执行日志与计费信息
     * @param verifiedSnapshot 仅可传入针对本次目标核验过的制品快照，其他情况传空
     * @return 包含领域执行结果和执行后参数的内部结果
     */
    private ExecutionOutcome executePublishedWithSnapshot(RulePublished published, Map<String, Object> params,
                                                        Long projectId, String clientAppName,
                                                        VariableResolveOptions resolveOptions, String source,
                                                        ProjectAuthContext authContext,
                                                        boolean collectTrace, boolean recordTrace,
                                                        boolean persistExecution,
                                                        ArtifactRuntimeSnapshotService.RuntimeSnapshot verifiedSnapshot) {
        if (published == null) {
            RuleResult r = new RuleResult();
            r.setSuccess(false);
            r.setErrorMessage("已发布规则不存在");
            r.setPlatformCode(com.hengshucredit.rule.model.PlatformCode.RULE_NOT_FOUND.code());
            return new ExecutionOutcome(r, Collections.emptyMap());
        }

        RuleDefinition definition = definitionService.getById(published.getDefinitionId());
        if (authContext == null) authContext = VariableResolveOptions.currentProjectAuthContext();
        boolean institution = authContext != null && authContext.isInstitutionAccess();
        Long requestedProject = projectId != null ? projectId : (definition == null ? null : definition.getProjectId());
        Long executionProjectId;
        if (institution) {
            Long bound = authContext.getExecutionProjectId();
            authContext = authContext.withExecutionProject(bound == null ? requestedProject : bound);
            executionProjectId = authContext.getExecutionProjectId();
            if (definition == null || !authContext.allowsDependency(definition.getScope(), definition.getProjectId())
                    || !projectService.isInstitutionProjectAvailable(authContext, executionProjectId))
                throw new IllegalArgumentException("规则不可用");
        } else {
            executionProjectId = requestedProject;
        }
        ArtifactRuntimeSnapshotService.RuntimeSnapshot runtimeSnapshot = verifiedSnapshot != null ? verifiedSnapshot : published.getArtifactId() == null
                ? null : artifactRuntimeSnapshotService.load(
                        published.getArtifactId(), published.getDefinitionId(), executionProjectId);
        Map<String, CustomFunction> functionBindings = prepareFunctions(runtimeSnapshot == null
                ? functionService.listByProject(executionProjectId) : runtimeSnapshot.getFunctions());

        List<RuleDefinitionInputField> inputFields = runtimeSnapshot == null
                ? definitionService.listInputFields(published.getDefinitionId())
                : runtimeSnapshot.getInputFields();
        String runtimeModelJson = runtimeSnapshot == null || runtimeSnapshot.getModelJson() == null
                ? published.getModelJson() : runtimeSnapshot.getModelJson();
        String runtimeModelType = runtimeSnapshot == null || runtimeSnapshot.getModelType() == null
                ? published.getModelType() : runtimeSnapshot.getModelType();
        String runtimeScript = runtimeSnapshot == null || runtimeSnapshot.getCompiledScript() == null
                ? published.getCompiledScript() : runtimeSnapshot.getCompiledScript();
        // Published artifacts already carry ID-bound fields. Never re-resolve them against live metadata.
        // 公共输入投影只保留原始字段；数据对象路径仍需从冻结模型建立
        // DATA_OBJECT -> 源变量绑定，才能自动触发 API/名单等运行时来源。
        List<RuleDefinitionInputField> directFields = runtimeSnapshot == null
                ? directInputFields(runtimeModelJson, runtimeModelType, executionProjectId)
                : ruleFieldAnalyzer.extractFrozenModelInputFields(runtimeModelJson, runtimeModelType, runtimeSnapshot);
        DataObjectFieldReferenceResolver.ReferencePlan referencePlan =
                referencePlan(runtimeSnapshot, directFields);
        Set<String> explicitReferenceTargets = referencePlan.captureExplicitTargets(params);
        VariableResolveOptions effectiveOptions = withInputFields(resolveOptions, inputFields,
                runtimeModelJson, directFields);
        effectiveOptions.setProjectAuthContext(authContext);
        if (runtimeSnapshot != null) {
            com.hengshucredit.rule.server.derived.DerivedVariableService.prepareSnapshot(
                    effectiveOptions, runtimeModelJson, runtimeSnapshot);
        }
        includeReferenceSources(effectiveOptions, referencePlan);
        Map<String, Object> executeParams = bindAndValidateInputs(
                referencePlan.mergeBindingFields(inputFields), params, effectiveOptions);
        Map<String, Object> originalInput = snapshotMap(executeParams);
        String recordedInput =
                SafeLogJson.output(
                        params == null ? originalInput : auditValue(params, originalInput));
        String projectCode = published.getProjectCode();
        if (projectCode == null && executionProjectId != null) {
            RuleProject project = projectService.getById(executionProjectId);
            if (project != null) {
                projectCode = project.getProjectCode();
            }
        }
        RuleDefinition executionDefinition = runtimeSnapshot == null && definition != null
                ? definition : publishedDefinition(published, executionProjectId);
        executionDefinition.setExecutionVersion(published.getVersion());
        executionDefinition.setExecutionRevisionId(published.getRevisionId());
        executionDefinition.setExecutionArtifactDigest(published.getArtifactDigest());
        if (runtimeSnapshot != null) {
            executionDefinition.setModelType(runtimeModelType);
        }
        String resumeTraceId = idempotencyService == null || idempotencyService.current() == null
                ? null : idempotencyService.current().getRootTraceId();
        if (runtimeSnapshot == null) {
            if (resumeTraceId == null) runtimeRuleInvoker.enter(executionDefinition, executionProjectId, projectCode,
                    executeParams, originalInput, false, runtimeModelJson);
            else runtimeRuleInvoker.enter(executionDefinition, executionProjectId, projectCode,
                    executeParams, originalInput, false, runtimeModelJson, resumeTraceId);
        } else {
            if (resumeTraceId == null) runtimeRuleInvoker.enterArtifact(executionDefinition, executionProjectId, projectCode,
                    executeParams, originalInput, false, runtimeModelJson, runtimeSnapshot);
            else runtimeRuleInvoker.enterArtifact(executionDefinition, executionProjectId, projectCode,
                    executeParams, originalInput, false, runtimeModelJson, runtimeSnapshot, resumeTraceId);
        }
        if ("EXPERIMENT_ROUTE".equals(source) && effectiveOptions.getInvocationCache() != null && runtimeRuleInvoker.currentSession() != null) {
            runtimeRuleInvoker.currentSession().useInvocationCache(effectiveOptions.getInvocationCache());
        }
        bindInvocationCache(effectiveOptions);
        effectiveOptions.getInvocationCache().listActions().experiment = effectiveOptions.getExperimentGroup();
        runtimeRuleInvoker.setSourceExecutionPolicy(effectiveOptions);
        bindRecovery(effectiveOptions, params, executeParams, published);
        runtimeRuleInvoker.setTraceEnabled(collectTrace);
        long executionStart = System.currentTimeMillis();
        executeParams.putAll(RuntimeContextBridge.currentContext().engineFields());
        java.time.LocalDateTime historyStartedAt = RuntimeContextBridge.currentContext().startedAt();
        RuleResult result = new RuleResult();
        try (var ignored = RuntimeContextBridge.currentContext().bindFunctions(functionBindings);
             var externalValues = bindExternalApiValues(executionProjectId, executeParams, effectiveOptions, runtimeSnapshot);
             var listWrites = ruleActions == null ? null : ruleActions.bindListWrites(executionProjectId, effectiveOptions, runtimeSnapshot);
             var versionValues = resourceVersions == null ? null : resourceVersions.bind(executionProjectId, executeParams, effectiveOptions)) {
            bindHistoryDefaults(executionProjectId, effectiveOptions);
            try (var context = RuleVariableExecutionContext.prepare(runtimeModelType, executeParams,
                    effectiveOptions, referencePlan, explicitReferenceTargets, () -> {
                        effectiveOptions.setRuntimeSnapshot(runtimeSnapshot);
                        effectiveOptions.setExecutionProjectId(executionProjectId);
                        if (dataObjectSourceResolver != null) {
                            dataObjectSourceResolver.resolve(executionProjectId, directFields,
                                    executeParams, effectiveOptions,
                                    runtimeSnapshot == null ? null : runtimeSnapshot.getDataObjectFields());
                        }
                        if (runtimeSnapshot == null) {
                            variableSourceResolver.resolveInto(executionProjectId, executeParams, effectiveOptions);
                        } else {
                            variableSourceResolver.resolveIntoSnapshot(runtimeSnapshot.getVariables(),
                                    runtimeSnapshot.getModels(), runtimeSnapshot.getFunctions(), executeParams, effectiveOptions);
                        }
                    })) {
                result = qlExpressEngine.execute(RuleRuntimeInvoker.prepareTestScript(qlExpressEngine,runtimeScript), context, collectTrace,
                        RuntimeContextBridge.currentContext());
            }
        } catch (RuleTerminationSignal e) {
            result.setSuccess(true);
            result.setResult(runtimeRuleInvoker.collectTerminationResult());
        } catch (RuntimeException e) {
            result.setSuccess(false);
            result.setErrorMessage(e.getMessage());
            setFailureStatus(result, e);
        } finally {
            completeRootExecution(result, runtimeModelType, effectiveOptions, executionStart);
            try {
                if (idempotencyService != null && idempotencyService.current() != null) {
                    idempotencyService.checkpoint(idempotencyService.current(),
                            idempotencyService.snapshotCheckpoint(effectiveOptions.getInvocationCache(), executeParams,
                                    effectiveOptions.getSourceStates()), published.getRevisionId(), published.getArtifactDigest());
                }
            } finally {
                runtimeRuleInvoker.exit();
            }
        }

        RuleExecutionLog log = new RuleExecutionLog();
        log.setTraceId(result.getTraceId());
        log.setRuleCode(published.getRuleCode());
        log.setProjectCode(projectCode);
        log.setRuleVersion(published.getVersion());
        log.setRevisionId(published.getRevisionId());
        log.setArtifactDigest(published.getArtifactDigest());
        log.setModelType(published.getModelType());
        log.setSource(source == null ? "CLIENT_SERVER" : source);
        log.setRootRuleId(published.getDefinitionId());
        log.setExecutionProjectId(executionProjectId);
        log.setStartedAt(historyStartedAt);
        if (runtimeSnapshot == null || !runtimeSnapshot.isImported()) {
            log.setHistoryFields(JSON.toJSONString(effectiveOptions.getInvocationCache().historySnapshot(inputFields, originalInput, executeParams),
                    com.alibaba.fastjson.serializer.SerializerFeature.WriteMapNullValue));
        }
        log.setClientAppName(clientAppName);
        applyAuthAttribution(log, authContext);
        fillExecutionLog(log, recordedInput, result, recordTrace);
        // 即使未启用幂等恢复，调用方仍需按实际执行的修订和制品追溯结果。
        result.setRevisionId(published.getRevisionId());
        result.setArtifactDigest(published.getArtifactDigest());
        if (idempotencyService != null && idempotencyService.current() != null) {
            var recovery = idempotencyService.current();
            recovery.recordExecutionParams(executeParams);
            result.setResumed(recovery.getAttemptNo() > 1);
            result.setAttemptNo(recovery.getAttemptNo());
            if (result.getExecutionStatus() == null || result.getExecutionStatus().isBlank()) {
                result.setExecutionStatus(result.isSuccess() ? "SUCCESS" : "FAILED_RETRYABLE");
            }
            log.setAttemptNo(result.getAttemptNo());
        }
        if (definition != null) {
            definition.setExecutionTraceId(result.getTraceId());
            definition.setExecutionAttemptNo(result.getAttemptNo());
        }
        ServiceTrace.result(result, executionProjectId);
        if (persistExecution) {
            persistExecution(isExperimentSource(source) && !"EXPERIMENT_LIVE".equals(source) ? null : log,
                    definition, result, authContext);
        }

        return new ExecutionOutcome(result, executeParams);
    }

    /**
     * 提交日志和引擎计费。部分实验分支由实验模块另记日志，log 可为空，此时仍须保留执行定义及鉴权信息以归属计费。
     *
     * @param log 本次规则执行日志
     * @param definition 目标规则定义及其项目归属
     * @param result 当前执行结果及状态
     * @param authContext 已校验的调用方身份及令牌阶段，可为空
     */
    private void persistExecution(RuleExecutionLog log, RuleDefinition definition,
                                  RuleResult result, ProjectAuthContext authContext) {
        if (executionPersistence != null) {
            executionPersistence.offer(log, definition, result.isSuccess(),
                    result.getExecuteTimeMs(), result.getErrorMessage(), authContext);
            return;
        }
        if (log != null) logService.saveLogical(log);
        billingService.recordEngineExecution(definition, result.isSuccess(),
                result.getExecuteTimeMs(), result.getErrorMessage(), authContext);
    }

    /**
     * 沿原始异常链识别无法确认供应商处理结果的情况。
     *
     * @param error 本次执行捕获的异常，保留原始原因链
     * @return 存在结果未知的外数异常时为 true
     */
    private boolean isUnknownExternalFailure(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof ExternalApiInvokeService.ApiInvokeException api
                    && api.isUnknown()) return true;
            current = current.getCause();
        }
        return false;
    }

    /**
     * 查找触发执行暂停的外部来源等待信号。
     *
     * @param error 本次执行捕获的异常，保留原始原因链
     * @return 异常链表明外部结果尚未就绪时为 true
     */
    private boolean isWaitingExternalFailure(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof ExternalApiWaitingException) return true;
            current = current.getCause();
        }
        return false;
    }

    /**
     * 沿异常链识别类型并回填平台码。容量拒绝、等待外部响应与结果未知具有不同恢复策略，新增来源异常时保留原始 cause，避免依赖错误文案。
     *
     * @param result 当前执行结果及状态
     * @param error 本次执行捕获的异常，保留原始原因链
     */
    private void setFailureStatus(RuleResult result, RuntimeException error) {
        com.hengshucredit.rule.model.PlatformCode code = com.hengshucredit.rule.model.PlatformErrors.classify(error);
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof FieldValidationException) { code = com.hengshucredit.rule.model.PlatformCode.PARAMETER_INVALID; break; }
            if (cause instanceof ExternalApiInvokeService.ApiInvokeException) code = com.hengshucredit.rule.model.PlatformCode.EXTERNAL_API_ERROR;
            if (cause == cause.getCause()) break;
        }
        ExecutionCapacityException capacity = ExecutionCapacityException.find(error);
        if (capacity != null) {
            result.setExecutionStatus("THROTTLED");
            result.setCapacityResource(capacity.getResource().name());
            result.setRetryAfterMs(ExecutionCapacityException.RETRY_AFTER_MS);
            result.setErrorMessage(capacity.getMessage());
        } else if (isCapacityRejectedExternalFailure(error)) result.setExecutionStatus("THROTTLED");
        else if (ExternalApiWaitingException.requiresReview(error)) result.setExecutionStatus("UNKNOWN");
        else if (isWaitingExternalFailure(error)) result.setExecutionStatus("WAITING_EXTERNAL");
        else if (isUnknownExternalFailure(error)) result.setExecutionStatus("UNKNOWN");
        if (result.getExecutionStatus() != null) {
            code = com.hengshucredit.rule.model.PlatformCode.execution(false, null, result.getExecutionStatus());
        }
        result.setPlatformCode(code.code());
    }

    /**
     * 区分外数容量拒绝与已经向供应商提交后的失败。
     *
     * @param error 本次执行捕获的异常，保留原始原因链
     * @return 命中执行容量限制的来源异常时为 true
     */
    private boolean isCapacityRejectedExternalFailure(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof ExternalApiGuardRegistry.RejectedException
                    || current instanceof ExternalApiCircuitBreakerRegistry.OpenException
                    || current instanceof ApiHttpClientRegistry.PoolBusyException) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    /**
     * 用冻结发布信息和本次执行项目组装规则身份，供执行日志与计费使用。
     *
     * @param published 已发布规则及其执行内容
     * @param executionProjectId 实际发起本次执行的项目主键
     * @return 包含真实定义主键及项目归属的运行定义
     */
    private RuleDefinition publishedDefinition(RulePublished published, Long executionProjectId) {
        RuleDefinition definition = new RuleDefinition();
        definition.setId(published.getDefinitionId());
        definition.setProjectId(executionProjectId);
        definition.setRuleCode(published.getRuleCode());
        definition.setRuleName(published.getRuleCode());
        definition.setModelType(published.getModelType());
        definition.setScope(executionProjectId != null && executionProjectId > 0 ? "PROJECT" : "GLOBAL");
        return definition;
    }

    /**
     * 识别由实验模块发起的组内规则调用。
     *
     * @param source 本次执行的调用来源
     * @return 来源编码以 EXPERIMENT_ 开头时为 true
     */
    private boolean isExperimentSource(String source) {
        return source != null && source.startsWith("EXPERIMENT_");
    }

    /**
     * 从可信调用上下文复制鉴权配置、令牌和阶段元数据到日志。
     *
     * @param log 本次规则执行日志
     * @param authContext 已校验的调用方身份及令牌阶段，可为空
     */
    private void applyAuthAttribution(RuleExecutionLog log, ProjectAuthContext authContext) {
        if (authContext == null) return;
        log.setAuthId(authContext.getAuthId());
        log.setAuthCode(authContext.getAuthCode());
        log.setAuthType(authContext.getAuthType());
        log.setTokenId(authContext.getTokenId());
        log.setTokenCode(authContext.getTokenCode());
        log.setAuthPhase(authContext.getAuthPhase());
    }

    /**
     * 初始化本次解析需要的脚本名。公开输入、直接引用和内部衍生变量都可能触发取值。复用传入选项时会清空来源状态，已指定所需名称集合时保留该集合。
     *
     * @param options 本次执行的变量来源解析选项
     * @param inputFields 当前规则的输入字段定义
     * @param modelJson 待解析的规则模型 JSON 原文
     * @param directFields 本层模型直接引用的字段
     * @return 已初始化所需脚本名和来源状态的解析选项
     */
    private VariableResolveOptions withInputFields(VariableResolveOptions options,
                                                   List<RuleDefinitionInputField> inputFields,
                                                   String modelJson, List<RuleDefinitionInputField> directFields) {
        VariableResolveOptions effective = options == null ? VariableResolveOptions.defaults() : options;
        if (effective.getStatusReferenceKeys() == null) {
            effective.setStatusReferenceKeys(SourceStatusUsage.scan(modelJson));
        }
        effective.getSourceStates().clear();
        if (effective.getRequiredScriptNames() != null) {
            return effective;
        }
        Set<String> names = new LinkedHashSet<>();
        if (inputFields != null) {
            for (RuleDefinitionInputField field : inputFields) {
                addRequiredScriptName(names, field);
            }
        }
        for (RuleDefinitionInputField field : directFields) {
            addRequiredScriptName(names, field);
        }
        // 衍生变量是内部计算节点，不应进入对外输入字段投影；但其本身仍必须
        // 进入本次解析集合，否则脚本只会读到未取值的同名变量。
        if (modelJson != null && !modelJson.trim().isEmpty()) {
            try {
                names.addAll(OperandDependencyCollector.collectReferenceDisplayCodes(
                        JSON.parse(modelJson), "VARIABLE"));
            } catch (RuntimeException ignored) {
                // 编译阶段会给出模型 JSON 诊断；执行入口不在此处吞掉编译错误。
            }
        }
        effective.setRequiredScriptNames(names);
        return effective;
    }

    /** 审批测试和发布执行共用原始回执、来源指纹、随机值与名单写入的恢复约束。 */
    private void bindRecovery(VariableResolveOptions options, Map<String,Object> params,
                              Map<String,Object> values, RulePublished published) {
        var decision = idempotencyService == null ? null : idempotencyService.current();
        if (decision == null) return;
        try {
            var cache = options.getInvocationCache();
            cache.setOrderTrace(decision.getRootTraceId());
            cache.inheritPaidCalls(decision.routingCalls());
            idempotencyService.recordRequestParams(decision, params);
            cache.setSourceStepListener(step -> idempotencyService.persistStep(decision, step));
            if (decision.getExternalRecoveryMode() == null && published != null) {
                decision.setExternalRecoveryMode(com.hengshucredit.rule.server.openapi.OpenApiContractCodec
                        .parse(published.getOpenApiConfigJson()).getIdempotency().getExternalRecoveryMode());
            }
            cache.setFreshExternalCalls(decision.getAttemptNo() > 1 && "CACHE_THEN_CALL".equals(decision.getExternalRecoveryMode()));
            idempotencyService.restoreCheckpoint(decision, cache, values, options);
            RuntimeContextBridge.bindCheckpointListener(() -> idempotencyService.checkpointCurrent(
                    cache, values, RuntimeContextBridge.currentSourceStates()));
        } catch (RuntimeException | Error failure) {
            runtimeRuleInvoker.exit();
            throw failure;
        }
    }

    /**
     * 优先使用执行会话的调用缓存，使同一请求的多次取值共享结果和检查点。
     *
     * @param options 本次执行的变量来源解析选项
     */
    private void bindInvocationCache(VariableResolveOptions options) {
        RuleExecutionSession session = runtimeRuleInvoker.currentSession();
        if (session != null) {
            options.setInvocationCache(session.getInvocationCache());
        } else if (options.getInvocationCache() == null) {
            options.setInvocationCache(new VariableResolutionInvocationCache());
        }
    }

    /**
     * 绑定运行时外数读取能力，导入制品通过显式映射选择接口。
     *
     * @param executionProjectId 实际发起本次执行的项目主键
     * @param values 当前规则上下文中已有的字段值
     * @param options 本次执行的变量来源解析选项
     * @param runtimeSnapshot 当前制品冻结的运行依赖
     * @return 执行结束时应关闭的外数取值作用域
     */
    private com.hengshucredit.rule.core.engine.RequestContext.ExternalValueScope bindExternalApiValues(
            Long executionProjectId, Map<String, Object> values, VariableResolveOptions options,
            ArtifactRuntimeSnapshotService.RuntimeSnapshot runtimeSnapshot) {
        if (ruleActions != null) return ruleActions.bindExternalValues(executionProjectId, values, options, runtimeSnapshot);
        return RuntimeContextBridge.bindExternalValueResolver((apiId, path) -> {
            Long effectiveApiId = apiId;
            if (runtimeSnapshot != null) {
                Long bound = runtimeSnapshot.getBindings().get("BINDING:EXTERNAL_API:" + apiId);
                if (bound != null) effectiveApiId = bound;
            }
            Map<String, Object> response = externalApiConsumerService.resolve(
                    executionProjectId, effectiveApiId, Map.of(), values, options,
                    "DIRECT_EXTERNAL_API:" + effectiveApiId);
            return ExternalApiConsumerService.selectRuleValue(response, path);
        });
    }

    /**
     * 用根请求原始输入和对象字段路径登记本次历史衍生取值的默认上下文。
     *
     * @param projectId 当前业务所属项目主键
     * @param options 本次执行的变量来源解析选项
     */
    private void bindHistoryDefaults(Long projectId, VariableResolveOptions options) {
        if (derivedVariableService == null) return;
        var defaults = derivedVariableService.historyDefaults(projectId);
        var objectPaths = new LinkedHashMap<>(derivedVariableService.objectReferencePaths(projectId));
        if (options.getDataObjectReferencePaths() != null) objectPaths.putAll(options.getDataObjectReferencePaths());
        var session = runtimeRuleInvoker.currentSession();
        if (session != null) options.getInvocationCache().registerObjectInputs(objectPaths, session.getOriginalInput());
        options.getInvocationCache().registerHistoryDefaults(defaults);
        for (var field : defaults.values()) {
            if ("API".equals(field.source())) RuntimeContextBridge.currentContext().registerExternalDefaultField(
                    field.apiId(), field.key(), field.apiResultPath(), field.inputRootKey());
        }
    }

    /**
     * 从字段元信息提取非空脚本名称并加入当前取值范围。
     *
     * @param names 用于累积待解析脚本名的集合
     * @param field 当前处理的字段定义
     */
    private void addRequiredScriptName(Set<String> names, RuleDefinitionInputField field) {
        if (field != null && field.getScriptName() != null && !field.getScriptName().trim().isEmpty()) {
            names.add(field.getScriptName().trim());
        }
    }

    /**
     * 解析当前模型直接使用的字段，以便和外层公开输入区分。
     *
     * @param modelJson 待解析的规则模型 JSON 原文
     * @param modelType 选择规则编译和字段分析方式的设计器类型
     * @param projectId 当前业务所属项目主键
     * @return 本层需准备的输入定义，缺少可分析配置时为空列表
     */
    private List<RuleDefinitionInputField> directInputFields(
            String modelJson, String modelType, Long projectId) {
        if (ruleFieldAnalyzer == null || modelJson == null || modelJson.trim().isEmpty()) {
            return Collections.emptyList();
        }
        return ruleFieldAnalyzer.resolveDirectModelInputFields(modelJson, modelType, projectId);
    }

    /**
     * 建立对象字段到来源变量的映射。制品必须使用冻结字段及变量，避免项目后续修改影响旧规则。
     *
     * @param runtimeSnapshot 当前制品冻结的运行依赖
     * @param directFields 本层模型直接引用的字段
     * @return 对象字段与实际取值变量之间的关系及所需来源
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
     * 将引用型对象字段依赖的来源变量加入所需取值范围。
     *
     * @param options 本次执行的变量来源解析选项
     * @param referencePlan 依据对象引用生成的来源计划
     */
    private void includeReferenceSources(
            VariableResolveOptions options,
            DataObjectFieldReferenceResolver.ReferencePlan referencePlan) {
        Set<String> names = options.getRequiredScriptNames() == null
                ? new LinkedHashSet<>()
                : new LinkedHashSet<>(options.getRequiredScriptNames());
        names.addAll(referencePlan.requiredSourceNames());
        options.setRequiredScriptNames(names);
    }

    /**
     * 对同一份字段清单先绑定再校验。保留缺失字段，避免把未传入的对象路径误当成显式 null。
     *
     * @param fields 已合并对象引用目标和来源的字段，试算与正式执行各自从对应版本取得
     * @param params 调用方提交的原始输入，允许为空
     * @param options 当前执行的来源解析选项
     * @return 校验通过的可写执行参数，后续赋值不应直接写入原始请求
     */
    private Map<String, Object> bindAndValidateInputs(List<RuleDefinitionInputField> fields,
                                                       Map<String, Object> params, VariableResolveOptions options) {
        Map<String, Object> safeParams = params == null ? Collections.emptyMap() : params;
        Map<String, Object> values = executionParameterBinder.bindRuleInputsPreservingMissing(fields, safeParams, options);
        if (fieldValidationService != null) {
            fieldValidationService.validateInputFields(fields, values);
        }
        return values;
    }

    /**
     * 注册规则调用能力并为本次求值准备自定义函数。
     *
     * @param functions 解析规则时可用的函数元数据
     * @return 按调用名索引的可执行函数
     */
    private Map<String, CustomFunction> prepareFunctions(List<RuleFunction> functions) {
        runtimeRuleInvoker.register(qlExpressEngine.getRunner());
        return functionRegistrar.prepareFunctions(functions, qlExpressEngine.getRunner());
    }

    /**
     * 生成日志输入。正常标量使用绑定后的值，递归保留调用方明确提交的 null、空串和空集合。
     *
     * @param submitted 本次请求提交的原始值
     * @param bound 绑定与类型转换后的值
     * @return 保留显式空值语义的日志输入
     */
    private Object auditValue(Object submitted, Object bound) {
        if (bound == null
                || submitted == null
                || "".equals(submitted)
                || submitted instanceof java.util.Collection<?> list && list.isEmpty()
                || submitted instanceof Map<?, ?> map && map.isEmpty()) return submitted;
        if (submitted instanceof Map<?, ?> raw && bound instanceof Map<?, ?> values) {
            if (raw.isEmpty()) return raw;
            var result = new LinkedHashMap<Object, Object>(values);
            raw.forEach((key, value) -> result.put(key, auditValue(value, values.get(key))));
            return result;
        }
        if (submitted instanceof List<?> raw && bound instanceof List<?> values) {
            if (raw.size() != values.size()) return raw;
            var result = new ArrayList<>(raw.size());
            for (int i = 0; i < raw.size(); i++) result.add(auditValue(raw.get(i), values.get(i)));
            return result;
        }
        return bound;
    }

    /**
     * 保存执行前的映射副本，避免引擎后续赋值改变审计输入。
     *
     * @param source 要保留的原始参数
     * @return 复制了嵌套容器的字段映射
     */
    private Map<String, Object> snapshotMap(Map<String, Object> source) {
        Map<String, Object> snapshot = new LinkedHashMap<>();
        if (source == null) {
            return snapshot;
        }
        for (Map.Entry<String, Object> entry : source.entrySet()) {
            snapshot.put(entry.getKey(), snapshotValue(entry.getValue()));
        }
        return snapshot;
    }

    /**
     * 递归复制映射、集合和数组中的值，为审计保存独立的数据结构。
     *
     * @param value 待检查的原始字段值
     * @return 复制后的容器或原始标量
     */
    private Object snapshotValue(Object value) {
        if (value instanceof Map) {
            Map<String, Object> snapshot = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
                snapshot.put(String.valueOf(entry.getKey()), snapshotValue(entry.getValue()));
            }
            return snapshot;
        }
        if (value instanceof List) {
            List<Object> snapshot = new ArrayList<>();
            for (Object item : (List<?>) value) {
                snapshot.add(snapshotValue(item));
            }
            return snapshot;
        }
        if (value != null && value.getClass().isArray()) {
            List<Object> snapshot = new ArrayList<>();
            for (int i = 0; i < Array.getLength(value); i++) {
                snapshot.add(snapshotValue(Array.get(value, i)));
            }
            return snapshot;
        }
        return value;
    }

    /** 内部执行结果。executeParams 保存执行后参数，原始入参审计应读取执行前快照。 */
    public static class ExecutionOutcome {
        private final RuleResult result;
        private final Map<String, Object> executeParams;

        /**
         * 将对外结果与内部参数分别保留。
         *
         * @param result 对外返回的决策结果
         * @param executeParams 内部执行参数，包含可能在运行中补齐的值
         */
        public ExecutionOutcome(RuleResult result, Map<String, Object> executeParams) {
            this.result = result;
            this.executeParams = executeParams;
        }

        /** {@return 包含平台状态和业务输出的结果} */
        public RuleResult getResult() {
            return result;
        }

        /** {@return 本次运行的参数表，可能包含中间变量和内部字段} */
        public Map<String, Object> getExecuteParams() {
            return executeParams;
        }
    }
}
