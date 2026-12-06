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

@Service
public class RuleRuntimeInvoker {
    @Resource private RuleActionRuntimeService ruleActions;
    @Resource private PythonTraceValueFields pythonTraceValueFields;

    private static final Logger log = LoggerFactory.getLogger(RuleRuntimeInvoker.class);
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

    public void register(Express4Runner runner) {
        if (runner == null || !registered.compareAndSet(false, true)) {
            return;
        }
        try {
            runner.addFunctionOfServiceMethod("executeRule", this, "executeRule", ONE_STRING);
            runner.addFunctionOfServiceMethod("executeRuleField", this, "executeRuleField", TWO_STRINGS);
            runner.addFunctionOfServiceMethod("executeRuleById", this, "executeRuleById", ONE_STRING);
            runner.addFunctionOfServiceMethod("executeRuleFieldById", this, "executeRuleFieldById", TWO_STRINGS);
            runner.addFunctionOfServiceMethod("executeRuleVersionById", this, "executeRuleVersionById", TWO_STRINGS);
            runner.addFunctionOfServiceMethod("executeRuleVersionFieldById", this, "executeRuleVersionFieldById", THREE_STRINGS);
            runner.addFunctionOfServiceMethod("terminateAllRules", this, "terminateAllRules", NO_ARGS);
        } catch (Exception e) {
            registered.set(false);
            log.warn("Register rule runtime functions failed: {}", e.getMessage());
        }
    }

    public void enter(String ruleCode, Long projectId, String projectCode, Map<String, Object> context) {
        enter(ruleCode, projectId, projectCode, context, false);
    }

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

    public void enter(RuleDefinition definition, String projectCode,
                      Map<String, Object> values, Map<String, Object> originalInput,
                      boolean testMode) {
        enter(definition, definition == null ? null : definition.getProjectId(), projectCode,
                values, originalInput, testMode, resolveDefinitionModelJson(definition));
    }

    public void enter(RuleDefinition definition, String projectCode,
                      Map<String, Object> values, Map<String, Object> originalInput,
                      boolean testMode, String modelJson) {
        enter(definition, definition == null ? null : definition.getProjectId(), projectCode,
                values, originalInput, testMode, modelJson);
    }

    public void enter(RuleDefinition definition, Long executionProjectId, String projectCode,
                      Map<String, Object> values, Map<String, Object> originalInput,
                      boolean testMode) {
        enter(definition, executionProjectId, projectCode, values, originalInput,
                testMode, resolveDefinitionModelJson(definition));
    }

    public void enter(RuleDefinition definition, Long executionProjectId, String projectCode,
                      Map<String, Object> values, Map<String, Object> originalInput,
                      boolean testMode, String modelJson) {
        enterInternal(definition, executionProjectId, projectCode, values, originalInput,
                testMode, modelJson, resolveOutputScriptNames(definition == null ? null : definition.getId()),
                null, null);
    }

    public void enter(RuleDefinition definition, Long executionProjectId, String projectCode,
                      Map<String, Object> values, Map<String, Object> originalInput,
                      boolean testMode, String modelJson, String rootTraceId) {
        enterInternal(definition, executionProjectId, projectCode, values, originalInput,
                testMode, modelJson, resolveOutputScriptNames(definition == null ? null : definition.getId()),
                null, rootTraceId);
    }

    public void enterArtifact(RuleDefinition definition, Long executionProjectId, String projectCode,
                              Map<String, Object> values, Map<String, Object> originalInput,
                              boolean testMode, String modelJson,
                              ArtifactRuntimeSnapshotService.RuntimeSnapshot runtimeSnapshot) {
        enterInternal(definition, executionProjectId, projectCode, values, originalInput,
                testMode, modelJson, resolveOutputScriptNames(runtimeSnapshot == null
                        ? Collections.emptyList() : runtimeSnapshot.getOutputFields()), runtimeSnapshot, null);
    }

    public void enterTest(RuleDefinition definition, Long executionProjectId, String projectCode,
                          Map<String, Object> values, Map<String, Object> originalInput, String modelJson,
                          List<RuleDefinitionOutputField> outputFields) {
        enterInternal(definition, executionProjectId, projectCode, values, originalInput,
                true, modelJson, resolveOutputScriptNames(outputFields), null, null);
    }

    public void enterArtifact(RuleDefinition definition, Long executionProjectId, String projectCode,
                              Map<String, Object> values, Map<String, Object> originalInput,
                              boolean testMode, String modelJson,
                              ArtifactRuntimeSnapshotService.RuntimeSnapshot runtimeSnapshot,
                              String rootTraceId) {
        enterInternal(definition, executionProjectId, projectCode, values, originalInput,
                testMode, modelJson, resolveOutputScriptNames(runtimeSnapshot == null
                        ? Collections.emptyList() : runtimeSnapshot.getOutputFields()), runtimeSnapshot, rootTraceId);
    }

    private void enterInternal(RuleDefinition definition, Long executionProjectId, String projectCode,
                               Map<String, Object> values, Map<String, Object> originalInput,
                               boolean testMode, String modelJson,
                               List<String> rootOutputScriptNames,
                               ArtifactRuntimeSnapshotService.RuntimeSnapshot runtimeSnapshot,
                               String forcedRootTraceId) {
        if (definition == null) {
            throw new IllegalArgumentException("规则定义不能为空");
        }
        RuleTraceFrame rootTrace = createTraceFrame(definition, projectCode, null, modelJson,
                forcedRootTraceId);
        rootTrace.setRuleVersion(definition.getExecutionVersion());
        rootTrace.setRevisionId(definition.getExecutionRevisionId());
        rootTrace.setArtifactDigest(definition.getExecutionArtifactDigest());
        if (forcedRootTraceId != null && !forcedRootTraceId.isBlank()) {
            if (forcedRootTraceId.length() < 7) {
                throw new IllegalArgumentException("恢复执行的 trace_id 格式无效");
            }
            rootTrace.setTraceId(forcedRootTraceId);
            if (traceRegistryService != null) {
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

    public RuleExecutionSession currentSession() {
        return currentSession.get();
    }

    public void setTraceEnabled(boolean traceEnabled) {
        RuleExecutionSession session = currentSession.get();
        if (session != null) session.setTraceEnabled(traceEnabled);
    }

    public void setOfflineReplay(boolean offlineReplay) {
        RuleExecutionSession session = currentSession.get();
        if (session != null) session.setOfflineReplay(offlineReplay);
    }

    public void setSourceExecutionPolicy(VariableResolveOptions options) {
        RuleExecutionSession session = currentSession.get();
        if (session != null) session.setSourceExecutionPolicy(options);
    }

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
        if (session.isTraceEnabled() && pythonTraceValueFields != null) pythonTraceValueFields.publish(rootTrace);
        result.setTraceId(rootTrace.getTraceId());
        result.setTraces(session.isTraceEnabled() ? Collections.<Object>singletonList(rootTrace) : null);
    }

    public void exit() {
        RuleExecutionSession session = currentSession.get();
        if (session == null) return;
        session.closeContext();
        if (session.getPreviousSession() == null) currentSession.remove();
        else currentSession.set(session.getPreviousSession());
    }

    public Object executeRule(String ruleCode) {
        return doExecuteRule(ruleCode);
    }

    public Object executeRuleField(String ruleCode, String outputField) {
        Object result = doExecuteRule(ruleCode);
        return extractOutput(result, outputField);
    }

    public Object executeRuleById(String ruleId) {
        return doExecuteRule(parseRuleId(ruleId), null);
    }

    public Object executeRuleFieldById(String ruleId, String outputField) {
        Object result = doExecuteRule(parseRuleId(ruleId), null);
        return extractOutput(result, outputField);
    }

    public Object executeRuleVersionById(String ruleId, String bindingId) {
        return doExecuteRule(parseRuleId(ruleId), null, parseRuleId(bindingId));
    }

    public Object executeRuleVersionFieldById(String ruleId, String bindingId, String field) {
        return extractOutput(executeRuleVersionById(ruleId, bindingId), field);
    }

    public Object terminateAllRules() {
        if (currentSession.get() == null) {
            throw new IllegalStateException("terminateAllRules 只能在规则执行过程中调用");
        }
        throw new RuleTerminationSignal();
    }

    public Map<String, Object> collectTerminationResult() {
        RuleExecutionSession session = currentSession.get();
        if (session == null) {
            return Collections.emptyMap();
        }
        return RuleTerminationResultCollector.collect(
                session.getValues(), session.getRootOutputScriptNames());
    }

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

    private Object doExecuteRule(String ruleCode) {
        return doExecuteRule(null, ruleCode);
    }

    private Object doExecuteRule(Long definitionId, String ruleCode) {
        return doExecuteRule(definitionId, ruleCode, null);
    }

    private Object doExecuteRule(Long definitionId, String ruleCode, Long bindingId) {
        if (definitionId == null && !hasText(ruleCode)) {
            throw new IllegalArgumentException("调用规则标识不能为空");
        }
        RuleExecutionSession session = currentSession.get();
        if (session == null) {
            throw new IllegalStateException("executeRule 只能在规则执行过程中调用");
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
        Map<String, Object> previousRule = RuntimeContextBridge.currentRule();
        List<String> previousMatchedConditions = RuntimeContextBridge.currentMatchedConditions();
        Map<String, Map<String, Object>> previousSourceStates = RuntimeContextBridge.currentSourceStates();
        Long projectId = institution ? caller.getExecutionProjectId()
                : definition != null ? definition.getProjectId() : previousProjectId;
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
                session.currentTrace().getTraceId(), childModelJson);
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
            if (functionRegistrar != null) {
                List<RuleFunction> functions = runtimeSnapshot == null
                        ? functionService == null ? Collections.emptyList() : functionService.listByProject(projectId)
                        : runtimeSnapshot.getFunctions();
                functionBindings = functionRegistrar.prepareFunctions(functions, qlExpressEngine.getRunner());
                functionScope = session.getRequestContext().bindFunctions(functionBindings);
            }
            QLExpressEngine.PreparedScript preparedScript = qlExpressEngine.prepare(compiledScript);
            if (functionRegistrar != null) {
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

            VariableResolveOptions options = session.childSourceOptions();
            options.setInvocationCache(session.getInvocationCache());
            options.setStatusReferenceKeys(SourceStatusUsage.scan(childModelJson));
            List<RuleDefinitionInputField> childFields = runtimeSnapshot == null
                    ? definitionService.listInputFields(targetDefinitionId)
                    : runtimeSnapshot.getInputFields();
            List<RuleDefinitionInputField> directFields = runtimeSnapshot == null
                    ? directInputFields(childModelJson, definition == null ? null : definition.getModelType(), projectId)
                    : frozenDirectInputFields(childModelJson, runtimeSnapshot, childFields,
                            published.getModelType());
            DataObjectFieldReferenceResolver.ReferencePlan referencePlan =
                    referencePlan(runtimeSnapshot, directFields);
            Set<String> explicitReferenceTargets =
                    referencePlan.captureExplicitTargets(session.getValues());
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
            childTrace.setExpressionTrace(result.getTraces() == null
                    ? Collections.<Object>emptyList() : result.getTraces());
            childTrace.setStatus(result.isSuccess() ? "SUCCESS" : "FAILED");
            if (!result.isSuccess()) {
                throw new IllegalStateException("执行调用规则失败[" + targetRuleCode + "]: " + result.getErrorMessage());
            }
            return result.getResult();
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
            RuntimeContextBridge.setRuleContext(previousRule, previousMatchedConditions);
            RuntimeContextBridge.replaceSourceStates(previousSourceStates);
        }
    }

    private RulePublished findPublishedRule(String ruleCode, Long projectId, String projectCode) {
        LambdaQueryWrapper<RulePublished> wrapper = new LambdaQueryWrapper<RulePublished>()
                .eq(RulePublished::getRuleCode, ruleCode)
                .eq(RulePublished::getStatus, 1);
        applyProjectScope(wrapper, projectId, projectCode);
        return publishedMapper.selectOne(wrapper);
    }

    private RulePublished findPublishedRule(Long definitionId, Long projectId, String projectCode) {
        LambdaQueryWrapper<RulePublished> wrapper = new LambdaQueryWrapper<RulePublished>()
                .eq(RulePublished::getDefinitionId, definitionId)
                .eq(RulePublished::getStatus, 1);
        applyProjectScope(wrapper, projectId, projectCode);
        return publishedMapper.selectOne(wrapper);
    }

    private void applyProjectScope(LambdaQueryWrapper<RulePublished> wrapper,
                                   Long projectId, String projectCode) {
        var caller = VariableResolveOptions.currentProjectAuthContext();
        if (caller != null && caller.isInstitutionAccess()) {
            RulePublishedMapper.restrictToExecutionProject(wrapper, caller.getExecutionProjectId());
        } else if (hasText(projectCode) || projectId != null && projectId > 0) {
            RulePublishedMapper.restrictToProject(wrapper, projectId);
        }
    }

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

    private List<RuleDefinitionInputField> directInputFields(
            String modelJson, String modelType, Long projectId) {
        if (ruleFieldAnalyzer == null || modelJson == null || modelJson.trim().isEmpty()) {
            return Collections.emptyList();
        }
        return ruleFieldAnalyzer.resolveDirectModelInputFields(modelJson, modelType, projectId);
    }

    private List<RuleDefinitionInputField> frozenDirectInputFields(
            String modelJson, ArtifactRuntimeSnapshotService.RuntimeSnapshot snapshot,
            List<RuleDefinitionInputField> fallback, String definitionModelType) {
        return ruleFieldAnalyzer == null
                ? (fallback == null ? Collections.emptyList() : fallback)
                : ruleFieldAnalyzer.extractFrozenModelInputFields(
                        modelJson, snapshot.getModelType() == null
                                ? definitionModelType : snapshot.getModelType(), snapshot);
    }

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

    private String resolveProjectCode(Long projectId) {
        if (projectId == null) {
            return null;
        }
        RuleProject project = projectService.getById(projectId);
        return project == null ? null : project.getProjectCode();
    }

    private RuleTraceFrame createTraceFrame(RuleDefinition definition, String projectCode,
                                            String parentTraceId, String modelJson) {
        return createTraceFrame(definition, projectCode, parentTraceId, modelJson, null);
    }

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
        String scopeCode = global ? TraceIdGenerator.GLOBAL_SCOPE_CODE : resolveTraceScopeCode(projectId);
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

    private String resolveDefinitionModelJson(RuleDefinition definition) {
        if (definitionService == null || definition == null || definition.getId() == null) {
            return null;
        }
        RuleDefinitionContent content = definitionService.getContent(definition.getId());
        return content == null ? null : content.getModelJson();
    }

    private String resolveTraceScopeCode(Long projectId) {
        if (projectService != null) {
            RuleProject project = projectService.getById(projectId);
            if (project != null && hasText(project.getTraceScopeCode())) {
                return project.getTraceScopeCode();
            }
        }
        return TraceIdGenerator.projectScopeCode(projectId);
    }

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

    private static boolean hasText(String value) {
        return value != null && !value.trim().isEmpty();
    }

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
