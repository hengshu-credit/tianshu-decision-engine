package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.core.engine.ExecutionCapacityException;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.hengshucredit.rule.core.compiler.ConstantValueCodec;
import com.hengshucredit.rule.core.engine.RuntimeContextBridge;
import com.hengshucredit.rule.core.engine.RuleTerminationSignal;
import com.hengshucredit.rule.core.function.BuiltinFunctionInvoker;
import com.hengshucredit.rule.core.util.MissingValueSemantics;
import com.hengshucredit.rule.model.entity.RuleDbDatasource;
import com.hengshucredit.rule.model.entity.RuleSftpDatasource;
import com.hengshucredit.rule.model.entity.RuleExternalApiConfig;
import com.hengshucredit.rule.model.entity.RuleExternalDatasource;
import com.hengshucredit.rule.model.entity.RuleModel;
import com.hengshucredit.rule.model.entity.RuleFunction;
import com.hengshucredit.rule.model.entity.RuleModelInputField;
import com.hengshucredit.rule.model.entity.RuleModelOutputField;
import com.hengshucredit.rule.model.entity.RuleRuntimeCallLog;
import com.hengshucredit.rule.model.entity.RuleListLibrary;
import com.hengshucredit.rule.model.entity.RuleVariable;
import com.hengshucredit.rule.server.service.python.PythonInferenceTrace;
import com.hengshucredit.rule.server.mapper.RuleExternalApiConfigMapper;
import com.hengshucredit.rule.server.mapper.RuleExternalDatasourceMapper;
import com.hengshucredit.rule.server.mapper.RuleListRecordMapper;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.derived.DerivedVariableConfig;
import com.hengshucredit.rule.server.derived.DerivedVariableService;
import org.springframework.stereotype.Service;
import org.springframework.context.annotation.Lazy;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;

import jakarta.annotation.Resource;
import java.lang.reflect.Array;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.charset.Charset;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;

@Service
public class VariableSourceResolver {
    @Resource @Lazy private ResourceVersionService resourceVersions;
    @Resource @Lazy private ModelExternalBindings modelExternalBindings;
    @Resource private ExternalApiConsumerService externalApiConsumerService;
    @Resource @org.springframework.context.annotation.Lazy private DataObjectSourceResolver dataObjectSourceResolver;

    @Resource
    private RuleVariableService variableService;

    @Resource
    private ExternalApiInvokeService externalApiInvokeService;

    @Resource
    private RuleExternalApiConfigMapper apiConfigMapper;

    @Resource
    private RuleExternalDatasourceMapper externalDatasourceMapper;

    @Resource
    private DBConnectPools dbConnectPools;

    @Resource
    private SftpConnectPools sftpConnectPools;
    @Resource private com.hengshucredit.rule.server.security.ConsoleResourceAccess filePermissions;
    @Resource
    private com.hengshucredit.rule.server.sftp.EngineSftpFiles engineSftpFiles;

    @Resource
    private SftpFileCache sftpFileCache;

    @Resource
    private RuleListService ruleListService;

    @Resource
    private RuleListRecordMapper listRecordMapper;

    @Resource
    private ListMatchMatrix listMatchMatrix;

    @Resource
    private RuleRuntimeCallLogService runtimeCallLogService;

    @Resource
    private RuleDbDatasourceService dbDatasourceService;

    @Resource
    private RuleModelService ruleModelService;

    @Resource
    private RuleFunctionService ruleFunctionService;

    @Resource
    private RuntimeTraceService runtimeTraceService;

    @Resource
    private SourceResolutionExecutor sourceResolutionExecutor;

    @Resource
    private DerivedVariableService derivedVariableService;

    @Resource
    @Lazy
    private RuleIdempotencyService idempotencyService;

    public Map<String, Object> resolve(Long projectId, Map<String, Object> inputParams) {
        return resolve(projectId, inputParams, VariableResolveOptions.defaults());
    }

    public Map<String, Object> resolve(Long projectId, Map<String, Object> inputParams, VariableResolveOptions options) {
        Map<String, Object> resolvedParams = new LinkedHashMap<>();
        if (inputParams != null) {
            resolvedParams.putAll(inputParams);
        }
        return resolveInto(projectId, resolvedParams, options);
    }

    public Map<String, Object> resolveInto(Long projectId, Map<String, Object> target,
                                           VariableResolveOptions options) {
        return resolveInto(projectId, target, options, null);
    }

    /** 固定版本只替换选定的变量配置；输入值仍取本次请求，来源调用遵守原有离线/跳过策略。 */
    public Object resolveVersion(RuleVariable variable, Map<String, Object> values, VariableResolveOptions options) {
        String path = resolveScriptName(variable);
        Map<String, Object> resolved = new LinkedHashMap<>(values);
        if ("INPUT".equals(variable.getVarSource()) || variable.getVarSource() == null) return resolved.get(path);
        var snapshot = options.getRuntimeSnapshot();
        List<RuleVariable> variables = new ArrayList<>(snapshot == null
                ? variableService.listByProject(options.getExecutionProjectId(), null) : snapshot.getVariables());
        variables.removeIf(item -> java.util.Objects.equals(item.getId(), variable.getId()));
        variable.setProjectId(options.getExecutionProjectId());
        variables.add(variable);
        options.setRequiredScriptNames(Set.of(path));
        resolved.remove(path);
        resolveIntoSnapshot(variables, snapshot == null ? loadProjectModels(options.getExecutionProjectId()) : snapshot.getModels(),
                snapshot == null ? new ArrayList<>(options.getDerivedFunctions() == null ? List.of() : options.getDerivedFunctions().values()) : snapshot.getFunctions(), resolved, options);
        return resolved.get(path);
    }

    public Object resolveReferencedVariable(Long id, Map<String, Object> values, VariableResolveOptions options) {
        var snapshot = options.getRuntimeSnapshot();
        RuleVariable variable = snapshot == null ? variableService.getById(id) : snapshot.getVariables().stream()
                .filter(item -> id.equals(item.getId())).findFirst().orElse(null);
        if (variable == null) throw new IllegalArgumentException("历史对象依赖的变量不存在：" + id);
        var caller = options.getProjectAuthContext();
        if (snapshot == null && caller != null && caller.isInstitutionAccess()
                && !caller.allowsDependency(variable.getScope(), variable.getProjectId()))
            throw new IllegalArgumentException("引用变量超出本次执行范围");
        return resolveVersion(variable, values, options);
    }

    Set<String> versionDependencies(RuleVariable variable, Long projectId) {
        VariableResolveOptions options = VariableResolveOptions.defaults();
        options.setDerivedReferencePaths(variableService.buildRefScriptNameMap(projectId));
        return collectVariableDependencies(variable, options);
    }

    public Map<String, Object> executeModel(RuleModel model, Map<String, Object> input, Long projectId) {
        return executeModel(model,input,projectId,false);
    }

    Map<String, Object> executeModel(RuleModel model, Map<String, Object> input, Long projectId, boolean trial) {
        VariableResolveOptions options = VariableResolveOptions.defaults();
        options.setPythonPreview(trial);
        options.setTestedModelId(model.getId());
        options.setTestedModelInput(input);
        options.setRequiredScriptNames(Set.of(model.getModelCode()));
        options.setRequiredNamesUpstreamOnly(true);
        resolveInto(projectId, input == null ? new LinkedHashMap<>() : new LinkedHashMap<>(input), options, model);
        return options.getInvocationCache().resolve("MODEL:" + model.getId(),
                () -> { throw new IllegalStateException("模型未进入执行计划"); });
    }

    private Map<String, Object> resolveInto(Long projectId, Map<String, Object> target,
                                            VariableResolveOptions options, RuleModel explicitModel) {
        try (var versions = resourceVersions == null ? null : resourceVersions.bind(projectId, target, options)) {
            return resolveIntoCurrent(projectId, target, options, explicitModel);
        }
    }

    private Map<String, Object> resolveIntoCurrent(Long projectId, Map<String, Object> target,
                                                   VariableResolveOptions options, RuleModel explicitModel) {
        VariableResolveOptions effectiveOptions = options == null ? VariableResolveOptions.defaults() : options;
        Map<String, Object> resolvedParams = target == null ? new LinkedHashMap<String, Object>() : target;
        effectiveOptions.setExecutionProjectId(projectId);
        List<RuleVariable> variables = variableService.listByProject(projectId, null);
        if (variables == null) variables = Collections.emptyList();
        effectiveOptions.setVariableReferencePaths(variableReferencePaths(variables));
        if (derivedVariableService != null) {
            effectiveOptions.setDerivedReferencePaths(derivedVariableService.referencePaths(projectId, resolvedParams));
        }
        prepareProtectedFields(variables, resolvedParams);
        applyConstantValues(variables, resolvedParams);
        List<RuleModel> models = loadProjectModels(projectId);
        if (explicitModel != null) {
            models = new ArrayList<>(models);
            models.removeIf(model -> java.util.Objects.equals(model.getId(), explicitModel.getId()));
            models.add(explicitModel);
        }
        Set<String> requiredScriptNames = expandRequiredScriptNames(effectiveOptions.getRequiredScriptNames(),
                variables, models, effectiveOptions.isRequiredNamesUpstreamOnly(), effectiveOptions);
        VariableResolutionInvocationCache invocationCache = effectiveOptions.getInvocationCache();
        if (invocationCache == null) {
            invocationCache = new VariableResolutionInvocationCache();
            effectiveOptions.setInvocationCache(invocationCache);
        }
        refreshCheckpointSources(invocationCache, resolvedParams, variables, models, effectiveOptions);
        Map<String, String> paths = effectiveOptions.getDerivedReferencePaths() == null
                ? effectiveOptions.getVariableReferencePaths() : effectiveOptions.getDerivedReferencePaths();
        effectiveOptions.setHistoryFieldDefinitions(derivedVariableService == null
                ? com.hengshucredit.rule.server.derived.HistoricalFieldDefinition.build(variables, List.of(), models, paths)
                : derivedVariableService.historyDefinitions(variables, models, paths));
        registerHistoryFields(effectiveOptions);
        resolveObjectDependencies(requiredScriptNames, resolvedParams, effectiveOptions);
        resolveVariablesAndModels(variables, models, requiredScriptNames, resolvedParams,
                effectiveOptions, invocationCache, Collections.emptyMap());
        return resolvedParams;
    }

    public Map<String, Object> resolveIntoSnapshot(List<RuleVariable> variables,
                                                   List<RuleModel> models,
                                                   List<RuleFunction> functions,
                                                   Map<String, Object> target,
                                                   VariableResolveOptions options) {
        try (var versions = resourceVersions == null ? null : resourceVersions.bind(options == null ? null : options.getExecutionProjectId(), target, options)) {
            return resolveSnapshot(variables, models, functions, target, options);
        }
    }

    private Map<String, Object> resolveSnapshot(List<RuleVariable> variables, List<RuleModel> models,
                                               List<RuleFunction> functions, Map<String, Object> target, VariableResolveOptions options) {
        VariableResolveOptions effectiveOptions = options == null
                ? VariableResolveOptions.defaults() : options;
        List<RuleVariable> frozenVariables = variables == null ? Collections.emptyList() : variables;
        List<RuleModel> frozenModels = models == null ? Collections.emptyList() : models;
        effectiveOptions.setVariableReferencePaths(variableReferencePaths(frozenVariables));
        if (effectiveOptions.getDerivedReferencePaths() == null) {
            effectiveOptions.setDerivedReferencePaths(effectiveOptions.getVariableReferencePaths());
        }
        Map<String, Object> resolvedParams = target == null
                ? new LinkedHashMap<>() : target;
        if (effectiveOptions.getDataObjectReferencePaths() != null) {
            var paths = new LinkedHashMap<>(effectiveOptions.getDerivedReferencePaths());
            com.hengshucredit.rule.server.derived.HistoryFieldValues.preferAssignedObjectPaths(
                    paths, effectiveOptions.getDataObjectReferencePaths(), resolvedParams);
            effectiveOptions.setDerivedReferencePaths(paths);
        }
        prepareProtectedFields(frozenVariables, resolvedParams);
        applyConstantValues(frozenVariables, resolvedParams);
        try (var modelApis = openModelInputs(frozenVariables, frozenModels, effectiveOptions)) {
            return resolveSnapshotSources(frozenVariables, frozenModels, functions, resolvedParams, effectiveOptions);
        }
    }

    private FrozenExternalApiScope openModelInputs(List<RuleVariable> variables, List<RuleModel> models, VariableResolveOptions options) {
        var runtime = options.getRuntimeSnapshot();
        if (runtime == null || runtime.getFrozenModelApis().isEmpty() || models.isEmpty()) return null;
        Set<String> names = options.getRequiredScriptNames();
        if (names != null) {
            names = expandRequiredScriptNames(names, variables, models, options.isRequiredNamesUpstreamOnly(), options,
                    runtime.getFrozenModelApis());
        }
        var ids = new ArrayList<Long>();
        for (var model : models) {
            if (model != null && model.getId() != null && model.getModelCode() != null
                    && (names == null || isModelRequired(model.getModelCode(), names))) ids.add(model.getId());
        }
        var bindings = runtime.getFrozenModelApisFor(ids);
        return bindings.isEmpty() ? null : modelExternalBindings.open(bindings, options.getExecutionProjectId());
    }

    private Map<String, Object> resolveSnapshotSources(List<RuleVariable> frozenVariables, List<RuleModel> frozenModels,
                                                       List<RuleFunction> functions, Map<String, Object> resolvedParams, VariableResolveOptions effectiveOptions) {
        Set<String> requiredScriptNames = expandRequiredScriptNames(
                effectiveOptions.getRequiredScriptNames(), frozenVariables, frozenModels,
                effectiveOptions.isRequiredNamesUpstreamOnly(), effectiveOptions);
        Map<Long, RuleFunction> functionMap = new LinkedHashMap<>();
        if (functions != null) {
            for (RuleFunction function : functions) {
                if (function != null && function.getId() != null) {
                    functionMap.put(function.getId(), function);
                }
            }
        }
        effectiveOptions.setDerivedFunctions(Collections.unmodifiableMap(functionMap));
        VariableResolutionInvocationCache invocationCache = effectiveOptions.getInvocationCache();
        if (invocationCache == null) {
            invocationCache = new VariableResolutionInvocationCache();
            effectiveOptions.setInvocationCache(invocationCache);
        }
        refreshCheckpointSources(invocationCache, resolvedParams, frozenVariables, frozenModels, effectiveOptions);
        if (effectiveOptions.getHistoryFieldDefinitions() == null) {
            effectiveOptions.setHistoryFieldDefinitions(com.hengshucredit.rule.server.derived.HistoricalFieldDefinition.build(
                    frozenVariables, List.of(), frozenModels, effectiveOptions.getDerivedReferencePaths()));
        }
        registerHistoryFields(effectiveOptions);
        resolveObjectDependencies(requiredScriptNames, resolvedParams, effectiveOptions);
        resolveVariablesAndModels(frozenVariables, frozenModels, requiredScriptNames,
                resolvedParams, effectiveOptions, invocationCache, functionMap);
        return resolvedParams;
    }

    private void registerHistoryFields(VariableResolveOptions options) {
        options.getInvocationCache().registerHistoryFields(options.getHistoryFieldDefinitions());
        for (var field : options.getHistoryFieldDefinitions().values()) {
            if ("API".equals(field.source())) {
                RuntimeContextBridge.currentContext().registerExternalField(field.apiId(), field.key(), field.apiResultPath());
            }
        }
    }

    private void resolveObjectDependencies(Set<String> names, Map<String, Object> values, VariableResolveOptions options) {
        if (dataObjectSourceResolver == null || names == null || names.isEmpty() || options.getDerivedReferencePaths() == null) return;
        Set<String> original = options.getRequiredScriptNames();
        try {
            options.setRequiredScriptNames(names);
            dataObjectSourceResolver.resolveReferencedPaths(options.getExecutionProjectId(), names, values, options);
        } finally { options.setRequiredScriptNames(original); }
    }

    private void refreshCheckpointSources(VariableResolutionInvocationCache cache,
                                          Map<String, Object> resolvedParams,
                                          List<RuleVariable> variables,
                                          List<RuleModel> models,
                                          VariableResolveOptions options) {
        if (cache == null || idempotencyService == null || idempotencyService.current() == null
                || !idempotencyService.current().isClaimed()) return;
        Map<String, String> current;
        if (options.getRuntimeSnapshot() == null) {
            current = sourceFingerprints(variables, models);
        } else {
            // Pinned payloads and the order's input/dependency digests identify a child source. Repeatedly querying
            // every linked DB, list and model here both breaks snapshot isolation and multiplies SQL per order.
            current = new LinkedHashMap<>();
            for (var variable : variables) {
                if (variable.getId() != null) current.put(fingerprintKey(variable), digestFingerprint(java.util.Arrays.asList(
                        variable.getVarSource(), variable.getSourceConfig(), variable.getScriptName(), variable.getDefaultValue(), variable.getRecordResult())));
            }
            for (var model : models) {
                if (model.getId() != null) current.put("MODEL:" + model.getId(), digestFingerprint(java.util.Arrays.asList(
                        model.getModelDigest(), model.getCurrentVersion(), model.getModelConfig(), model.getInputFields(), model.getOutputFields())));
            }
        }
        // Each child artifact has only its own dependencies. Another child's absent fields are still valid.
        boolean partial = options.getRuntimeSnapshot() != null;
        Set<String> changed = cache.invalidateMismatchedSources(current);
        if (partial) changed.retainAll(current.keySet());
        Set<String> invalidated = invalidateDependentSources(cache, changed, resolvedParams,
                variables, models, options);
        Map<String, String> stalePaths = new LinkedHashMap<>();
        for (String key : invalidated) {
            VariableResolutionInvocationCache.SourceStep step = cache.completedStep(key);
            if (step == null) continue;
            Object scriptName = step.getMetadata().get("scriptName");
            if (scriptName != null) stalePaths.put(key, String.valueOf(scriptName));
            Object modelCode = step.getMetadata().get("modelCode");
            if (modelCode != null) stalePaths.put(key, String.valueOf(modelCode));
        }
        for (String key : invalidated) cache.invalidateStep(key);
        if (resolvedParams != null && !invalidated.isEmpty()) {
            for (RuleVariable variable : variables == null ? Collections.<RuleVariable>emptyList() : variables) {
                if (invalidated.contains(variableCacheKey(variable))) resolvedParams.remove(resolveScriptName(variable));
            }
            for (RuleModel model : models == null ? Collections.<RuleModel>emptyList() : models) {
                if (model != null && model.getId() != null && invalidated.contains("MODEL:" + model.getId())) {
                    resolvedParams.remove(trimToNull(model.getModelCode()));
                }
            }
            // A removed source has no current entity to iterate. Its last script name is
            // retained in the durable step metadata so stale values are removed as well.
            stalePaths.values().forEach(resolvedParams::remove);
        }
        if (partial) current.forEach(cache::recordSourceFingerprint);
        else cache.replaceSourceFingerprints(current);
    }

    /** Invalidate all cached source steps that depend on a changed source. */
    private Set<String> invalidateDependentSources(VariableResolutionInvocationCache cache,
                                                    Set<String> changed,
                                                    Map<String, Object> resolvedParams,
                                                    List<RuleVariable> variables,
                                                    List<RuleModel> models,
                                                    VariableResolveOptions options) {
        Set<String> invalidated = new LinkedHashSet<>(changed == null ? Set.of() : changed);
        if (invalidated.isEmpty()) return invalidated;
        Map<String, String> pathSources = new LinkedHashMap<>();
        Map<String, Set<String>> dependencies = new LinkedHashMap<>();
        for (RuleVariable variable : variables == null ? Collections.<RuleVariable>emptyList() : variables) {
            if (variable == null || variable.getId() == null) continue;
            String key = fingerprintKey(variable);
            String path = resolveScriptName(variable);
            if (hasText(path)) pathSources.put(path, key);
        }
        for (RuleModel model : models == null ? Collections.<RuleModel>emptyList() : models) {
            if (model == null || model.getId() == null) continue;
            String key = "MODEL:" + model.getId();
            String path = trimToNull(model.getModelCode());
            if (path != null) pathSources.put(path, key);
        }
        for (RuleVariable variable : variables == null ? Collections.<RuleVariable>emptyList() : variables) {
            if (variable == null || variable.getId() == null) continue;
            dependencies.put(fingerprintKey(variable), sourceKeysForPaths(
                    collectVariableDependencies(variable, options), pathSources));
        }
        for (RuleModel model : models == null ? Collections.<RuleModel>emptyList() : models) {
            if (model == null || model.getId() == null) continue;
            dependencies.put("MODEL:" + model.getId(), sourceKeysForPaths(
                    collectModelInputNames(model, options), pathSources));
        }
        boolean expanded;
        do {
            expanded = false;
            for (Map.Entry<String, Set<String>> entry : dependencies.entrySet()) {
                if (invalidated.contains(entry.getKey())) continue;
                for (String dependency : entry.getValue()) {
                    if (invalidated.contains(dependency)) {
                        invalidated.add(entry.getKey());
                        expanded = true;
                        break;
                    }
                }
            }
        } while (expanded);
        return invalidated;
    }

    private Set<String> sourceKeysForPaths(Set<String> paths,
                                           Map<String, String> pathSources) {
        Set<String> keys = new LinkedHashSet<>();
        if (paths == null) return keys;
        for (String path : paths) {
            if (!hasText(path)) continue;
            String exact = pathSources.get(path);
            if (exact != null) {
                keys.add(exact);
                continue;
            }
            String bestPath = null;
            String bestKey = null;
            for (Map.Entry<String, String> entry : pathSources.entrySet()) {
                if (path.startsWith(entry.getKey() + ".") || path.startsWith(entry.getKey() + "[")) {
                    if (bestPath == null || entry.getKey().length() > bestPath.length()) {
                        bestPath = entry.getKey();
                        bestKey = entry.getValue();
                    }
                }
            }
            if (bestKey != null) keys.add(bestKey);
        }
        return keys;
    }

    private Map<String, String> sourceFingerprints(List<RuleVariable> variables, List<RuleModel> models) {
        Map<String, String> result = new LinkedHashMap<>();
        for (RuleVariable variable : variables == null ? Collections.<RuleVariable>emptyList() : variables) {
            if (variable == null || variable.getId() == null) continue;
            Map<String, Object> snapshot = new LinkedHashMap<>();
            snapshot.put("source", variable.getVarSource());
            snapshot.put("config", parseJsonOrRaw(variable.getSourceConfig()));
            snapshot.put("scriptName", resolveScriptName(variable));
            snapshot.put("defaultValue", variable.getDefaultValue());
            snapshot.put("recordResult", variable.getRecordResult());
            if ("API".equals(variable.getVarSource())) {
                Map<String, Object> config = parseJsonMap(variable.getSourceConfig());
                Long apiId = longValue(config.get("apiConfigId"));
                var frozen = FrozenExternalApiScope.forApi(apiId);
                if (frozen != null) {
                    snapshot.put("modelExternalBinding", frozen.identity());
                } else if (apiId != null && apiConfigMapper != null) {
                    RuleExternalApiConfig api = apiConfigMapper.selectById(apiId);
                    if (api != null) {
                        snapshot.put("apiConfig", JSON.toJSON(api));
                        if (externalDatasourceMapper != null && api.getDatasourceId() != null) {
                            RuleExternalDatasource datasource = externalDatasourceMapper.selectById(api.getDatasourceId());
                            if (datasource != null) snapshot.put("externalDatasource", JSON.toJSON(datasource));
                        }
                    }
                }
            } else if ("DB".equals(variable.getVarSource())) {
                Map<String, Object> dbConfig = parseJsonMap(variable.getSourceConfig());
                Long datasourceId = longValue(dbConfig.get("dbDatasourceId"));
                if (datasourceId == null) datasourceId = longValue(dbConfig.get("datasourceId"));
                if (datasourceId != null && dbDatasourceService != null) {
                    RuleDbDatasource datasource = dbDatasourceService.getById(datasourceId);
                    if (datasource != null) {
                        Map<String, Object> datasourceSnapshot = new LinkedHashMap<>();
                        datasourceSnapshot.put("id", datasource.getId());
                        datasourceSnapshot.put("jdbcUrl", datasource.getJdbcUrl());
                        datasourceSnapshot.put("databaseName", datasource.getDatabaseName());
                        datasourceSnapshot.put("status", datasource.getStatus());
                        datasourceSnapshot.put("updateTime", datasource.getUpdateTime());
                        snapshot.put("dbDatasource", datasourceSnapshot);
                    }
                }
            } else if ("LIST".equals(variable.getVarSource())) {
                List<Long> listIds = buildLongList(parseJsonMap(variable.getSourceConfig()).get("listIds"));
                List<Object> listSnapshots = new ArrayList<>();
                if (ruleListService != null) for (Long listId : listIds) {
                    Object library;
                    try {
                        library = ruleListService.getById(listId);
                    } catch (RuntimeException ignored) {
                        library = null;
                    }
                    if (library != null) {
                        Map<String, Object> librarySnapshot = new LinkedHashMap<>();
                        RuleListLibrary listLibrary = (RuleListLibrary) library;
                        librarySnapshot.put("id", listLibrary.getId());
                        librarySnapshot.put("status", listLibrary.getStatus());
                        librarySnapshot.put("updateTime", listLibrary.getUpdateTime());
                        if (listRecordMapper != null) {
                            librarySnapshot.put("recordCount", listRecordMapper.selectCount(
                                    new LambdaQueryWrapper<com.hengshucredit.rule.model.entity.RuleListRecord>()
                                            .eq(com.hengshucredit.rule.model.entity.RuleListRecord::getListId, listId)));
                            List<Object> maxUpdates = listRecordMapper.selectObjs(
                                    new QueryWrapper<com.hengshucredit.rule.model.entity.RuleListRecord>()
                                            .select("MAX(update_time)")
                                            .eq("list_id", listId));
                            librarySnapshot.put("recordMaxUpdateTime",
                                    maxUpdates == null || maxUpdates.isEmpty() ? null : maxUpdates.get(0));
                        }
                        listSnapshots.add(librarySnapshot);
                    }
                }
                snapshot.put("listLibraries", listSnapshots);
            }
            result.put(fingerprintKey(variable), digestFingerprint(snapshot));
        }
        for (RuleModel model : models == null ? Collections.<RuleModel>emptyList() : models) {
            if (model == null || model.getId() == null) continue;
            RuleModel detail = loadModelDetail(model);
            Map<String, Object> modelSnapshot = new LinkedHashMap<>();
            modelSnapshot.put("id", model.getId());
            modelSnapshot.put("code", model.getModelCode());
            modelSnapshot.put("type", model.getModelType());
            modelSnapshot.put("content", model.getModelContent());
            modelSnapshot.put("version", model.getCurrentVersion());
            if (com.hengshucredit.rule.server.model.ModelFileFormat.PYTHON.equals(model.getModelFormat()) && model.getModelConfig() != null)
                modelSnapshot.put("executionDigest", JSON.parseObject(model.getModelConfig()).getString("executionDigest"));
            modelSnapshot.put("updateTime", model.getUpdateTime());
            if (detail != null) {
                modelSnapshot.put("inputFields", JSON.toJSON(detail.getInputFields()));
                modelSnapshot.put("outputFields", JSON.toJSON(detail.getOutputFields()));
            }
            result.put("MODEL:" + model.getId(), digestFingerprint(modelSnapshot));
        }
        return result;
    }

    private String digestFingerprint(Object value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(CanonicalJson.write(value).getBytes(StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder(digest.length * 2);
            for (byte item : digest) result.append(String.format("%02x", item & 0xff));
            return result.toString();
        } catch (Exception e) {
            throw new IllegalStateException("来源配置摘要计算失败", e);
        }
    }

    private SourceStepDigests sourceStepDigests(String sourceKey, String config,
                                                Set<String> dependencies,
                                                Map<String, Object> values,
                                                VariableResolutionInvocationCache cache) {
        Map<String, Object> inputs = new LinkedHashMap<>();
        Map<String, Object> upstream = new LinkedHashMap<>();
        List<String> ordered = new ArrayList<>(dependencies == null ? Set.of() : dependencies);
        Collections.sort(ordered);
        for (String dependency : ordered) {
            inputs.put(dependency, values == null ? null
                    : com.hengshucredit.rule.server.derived.HistoryFieldValues.read(values, dependency));
            String upstreamDigest = cache == null ? null : cache.sourceValueDigestForPath(dependency);
            if (upstreamDigest != null) upstream.put(dependency, upstreamDigest);
        }
        String effectiveConfig = cache == null || cache.sourceFingerprint(sourceKey) == null
                ? config : cache.sourceFingerprint(sourceKey);
        return new SourceStepDigests(digestFingerprint(effectiveConfig), digestFingerprint(inputs),
                digestFingerprint(upstream));
    }

    private record SourceStepDigests(String configDigest, String inputDigest,
                                     String dependencyDigest) { }

    private void resolveVariablesAndModels(List<RuleVariable> variables, List<RuleModel> models,
                                           Set<String> requiredScriptNames, Map<String, Object> resolvedParams,
                                           VariableResolveOptions effectiveOptions,
                                           VariableResolutionInvocationCache invocationCache,
                                           Map<Long, RuleFunction> functions) {
        Map<String, RuleVariable> variableMap = buildVariableMap(variables);
        Map<String, RuleModel> modelMap = buildModelMap(models);
        if (requiredScriptNames != null) {
            for (RuleModel model : models) {
                if (isModelRequired(model.getModelCode(), requiredScriptNames)
                        && invocationCache.hasResponse("MODEL:" + model.getId())) {
                    String modelCode = trimToNull(model.getModelCode());
                    if (invocationCache.completedStep("MODEL:" + model.getId()) != null
                            && !isModelStepReusable(model, modelCode, resolvedParams, effectiveOptions)) {
                        invocationCache.invalidateStep("MODEL:" + model.getId());
                        continue;
                    }
                    resolveOneModel(model, model.getModelCode(), resolvedParams, effectiveOptions, functions);
                }
            }
        }
        List<RuleVariable> pendingVariables = collectPendingVariables(variables, requiredScriptNames, resolvedParams, effectiveOptions);
        List<RuleModel> pendingModels = collectPendingModels(models, requiredScriptNames, resolvedParams, effectiveOptions);
        while (!pendingVariables.isEmpty() || !pendingModels.isEmpty()) {
            boolean progressed = false;
            List<RuleVariable> delayedVariables = new ArrayList<>();
            List<RuleVariable> readyVariables = new ArrayList<>();
            for (RuleVariable variable : pendingVariables) {
                String scriptName = resolveScriptName(variable);
                if (hasUnresolvedResolvableDependency(scriptName, collectVariableDependencies(variable, effectiveOptions),
                        variableMap, modelMap, requiredScriptNames, resolvedParams, effectiveOptions)) {
                    delayedVariables.add(variable);
                    continue;
                }
                readyVariables.add(variable);
            }
            if (!readyVariables.isEmpty()) {
                resolveVariableWave(readyVariables, resolvedParams, effectiveOptions, invocationCache);
                for (RuleVariable variable : readyVariables) {
                    variableMap.remove(resolveScriptName(variable));
                }
                progressed = true;
            }
            pendingVariables = delayedVariables;

            List<RuleModel> delayedModels = new ArrayList<>();
            for (RuleModel model : pendingModels) {
                String modelCode = trimToNull(model.getModelCode());
                if (hasUnresolvedResolvableDependency(modelCode, collectModelInputNames(model, effectiveOptions),
                        variableMap, modelMap, requiredScriptNames, resolvedParams, effectiveOptions)) {
                    delayedModels.add(model);
                    continue;
                }
                resolveOneModel(model, modelCode, resolvedParams, effectiveOptions, functions);
                modelMap.remove(modelCode);
                progressed = true;
            }
            pendingModels = delayedModels;

            if (!progressed) {
                throw new IllegalStateException("变量/模型依赖存在循环或无法解析：" + pendingNames(pendingVariables, pendingModels));
            }
        }
    }

    private void resolveVariableWave(List<RuleVariable> variables,
                                     Map<String, Object> resolvedParams,
                                     VariableResolveOptions options,
                                     VariableResolutionInvocationCache invocationCache) {
        if (sourceResolutionExecutor == null || sourceResolutionExecutor.getParallelism() == 1) {
            for (RuleVariable variable : variables) {
                resolveOneVariable(variable, resolveScriptName(variable), resolvedParams,
                        options, invocationCache);
                checkpoint(options, resolvedParams);
            }
            return;
        }

        Map<String, Object> paramsSnapshot = Collections.unmodifiableMap(
                new LinkedHashMap<>(resolvedParams));
        RuntimeContextBridge.ContextSnapshot contextSnapshot = RuntimeContextBridge.captureContext();
        List<CompletableFuture<SourceResolutionResult>> futures = new ArrayList<>();
        for (int i = 0; i < variables.size(); i++) {
            RuleVariable variable = variables.get(i);
            String scriptName = resolveScriptName(variable);
            int order = i;
            futures.add(sourceResolutionExecutor.submit(() -> resolveVariableTask(
                    order, variable, scriptName, paramsSnapshot, options,
                    invocationCache, contextSnapshot)));
        }

        List<SourceResolutionResult> results = new ArrayList<>();
        Throwable firstFailure = null;
        for (CompletableFuture<SourceResolutionResult> future : futures) {
            try {
                results.add(joinResolution(future));
            } catch (RuntimeException | Error e) {
                if (Thread.currentThread().isInterrupted()) {
                    futures.forEach(pending -> pending.cancel(true));
                    throw e;
                }
                if (firstFailure == null) {
                    firstFailure = e;
                }
            }
        }
        if (firstFailure instanceof RuntimeException) {
            throw (RuntimeException) firstFailure;
        }
        if (firstFailure instanceof Error) {
            throw (Error) firstFailure;
        }
        results.sort((left, right) -> Integer.compare(left.getOrder(), right.getOrder()));
        for (SourceResolutionResult result : results) {
            if (result.isResolved()) {
                resolvedParams.put(result.getScriptName(), result.getValue());
            }
            options.mergeSourceStates(result.getSourceStates());
            for (Map<String, Object> event : result.getTraceEvents()) {
                RuntimeContextBridge.addTraceEvent(new LinkedHashMap<>(event));
            }
        }
        checkpoint(options, resolvedParams);
    }

    private void checkpoint(VariableResolveOptions options, Map<String, Object> values) {
        if (idempotencyService != null && options != null) {
            idempotencyService.checkpointCurrent(options.getInvocationCache(), values,
                    options.getSourceStates());
        }
    }

    private SourceResolutionResult resolveVariableTask(
            int order, RuleVariable variable, String scriptName,
            Map<String, Object> paramsSnapshot, VariableResolveOptions options,
            VariableResolutionInvocationCache invocationCache,
            RuntimeContextBridge.ContextSnapshot contextSnapshot) {
        Map<String, Object> localParams = new LinkedHashMap<>(paramsSnapshot);
        VariableResolveOptions localOptions = copyResolveOptions(options);
        List<Map<String, Object>> traceEvents = new ArrayList<>();
        try (RuntimeContextBridge.ContextScope ignored =
                     RuntimeContextBridge.installContext(contextSnapshot, traceEvents::add)) {
            resolveOneVariable(variable, scriptName, localParams, localOptions, invocationCache);
        }
        return new SourceResolutionResult(order, scriptName,
                localParams.containsKey(scriptName), localParams.get(scriptName),
                localOptions.getSourceStates(), traceEvents);
    }

    private VariableResolveOptions copyResolveOptions(VariableResolveOptions source) {
        VariableResolveOptions copy = VariableResolveOptions.defaults();
        copy.setSkipApiSources(source.isSkipApiSources());
        copy.setDryRun(source.isDryRun());
        copy.setOfflineReplay(source.isOfflineReplay());
        copy.setForceRefreshSource(source.isForceRefreshSource());
        copy.setExplainTestValue(source.isExplainTestValue());
        copy.setRequiredNamesUpstreamOnly(source.isRequiredNamesUpstreamOnly());
        copy.setTestedModelId(source.getTestedModelId());
        copy.setPythonPreview(source.isPythonPreview());
        copy.setTestedModelInput(source.getTestedModelInput());
        copy.setVariableReferencePaths(source.getVariableReferencePaths());
        copy.setDerivedReferencePaths(source.getDerivedReferencePaths());
        copy.setDerivedFunctions(source.getDerivedFunctions());
        copy.setDataObjectReferencePaths(source.getDataObjectReferencePaths());
        copy.setInvocationCache(source.getInvocationCache());
        copy.setRuntimeSnapshot(source.getRuntimeSnapshot());
        copy.setExecutionProjectId(source.getExecutionProjectId());
        copy.setProjectAuthContext(source.getProjectAuthContext());
        copy.setHistoryFieldDefinitions(source.getHistoryFieldDefinitions());
        copy.setListMatchTime(source.getListMatchTime());
        copy.setRequiredScriptNames(source.getRequiredScriptNames() == null
                ? null : new LinkedHashSet<>(source.getRequiredScriptNames()));
        copy.setStatusReferenceKeys(source.getStatusReferenceKeys() == null
                ? null : new LinkedHashSet<>(source.getStatusReferenceKeys()));
        return copy;
    }

    private SourceResolutionResult joinResolution(
            CompletableFuture<SourceResolutionResult> future) {
        try {
            return future.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("变量来源解析被中断", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException) {
                throw (RuntimeException) cause;
            }
            if (cause instanceof Error) {
                throw (Error) cause;
            }
            throw new CompletionException(cause);
        }
    }

    private List<RuleVariable> collectPendingVariables(List<RuleVariable> variables, Set<String> requiredScriptNames,
                                                       Map<String, Object> resolvedParams, VariableResolveOptions options) {
        List<RuleVariable> pending = new ArrayList<>();
        if (variables == null || variables.isEmpty()) {
            return pending;
        }
        for (RuleVariable variable : variables) {
            String scriptName = resolveScriptName(variable);
            if (!shouldResolveVariable(variable, scriptName, requiredScriptNames)) {
                continue;
            }
            VariableResolutionInvocationCache.SourceStep checkpointStep =
                    options.getInvocationCache().completedStep(variableCacheKey(variable));
            if (checkpointStep != null
                    && !"WAITING_EXTERNAL".equalsIgnoreCase(checkpointStep.getStatus())
                    && !isVariableStepReusable(variable, resolvedParams, options)) {
                options.getInvocationCache().invalidateStep(variableCacheKey(variable));
            }
            if (options.getInvocationCache().hasVariableResult(variableCacheKey(variable))) {
                applyVariableResult(variable, scriptName, resolvedParams, options,
                        options.getInvocationCache().variableResult(variableCacheKey(variable)));
                continue;
            }
            if (!shouldRefreshVariable(variable, scriptName, resolvedParams, options)) {
                continue;
            }
            pending.add(variable);
        }
        return pending;
    }

    private List<RuleModel> collectPendingModels(List<RuleModel> models, Set<String> requiredScriptNames,
                                                 Map<String, Object> resolvedParams, VariableResolveOptions options) {
        List<RuleModel> pending = new ArrayList<>();
        if (ruleModelService == null || models == null || models.isEmpty()
                || requiredScriptNames == null || requiredScriptNames.isEmpty()) {
            return pending;
        }
        for (RuleModel model : models) {
            String modelCode = trimToNull(model.getModelCode());
            if (modelCode == null || !isModelRequired(modelCode, requiredScriptNames)) {
                continue;
            }
            if (options.getInvocationCache().completedStep("MODEL:" + model.getId()) != null
                    && !isModelStepReusable(model, modelCode, resolvedParams, options)) {
                options.getInvocationCache().invalidateStep("MODEL:" + model.getId());
            }
            if (options.getInvocationCache().hasResponse("MODEL:" + model.getId())) continue;
            if (!shouldRefreshModel(model, modelCode, resolvedParams, options)) {
                continue;
            }
            pending.add(model);
        }
        return pending;
    }

    private boolean isVariableStepReusable(RuleVariable variable, Map<String, Object> values,
                                           VariableResolveOptions options) {
        String key = variableCacheKey(variable);
        if (!options.getInvocationCache().hasSourceStepListener()) return true;
        Set<String> dependencies = collectVariableDependencies(variable, options);
        SourceStepDigests digests = sourceStepDigests(key, variable.getSourceConfig(), dependencies,
                values, options.getInvocationCache());
        return options.getInvocationCache().hasReusableStep(key, digests.configDigest(),
                digests.inputDigest(), digests.dependencyDigest());
    }

    private boolean isModelStepReusable(RuleModel model, String modelCode,
                                        Map<String, Object> values,
                                        VariableResolveOptions options) {
        String key = "MODEL:" + model.getId();
        if (!options.getInvocationCache().hasSourceStepListener()) return true;
        Set<String> dependencies = collectModelInputNames(model, options);
        SourceStepDigests digests = sourceStepDigests(key, model.getModelContent(), dependencies,
                values, options.getInvocationCache());
        return options.getInvocationCache().hasReusableStep(key, digests.configDigest(),
                digests.inputDigest(), digests.dependencyDigest());
    }

    private void resolveOneVariable(RuleVariable variable, String scriptName, Map<String, Object> resolvedParams,
                                    VariableResolveOptions effectiveOptions,
                                    VariableResolutionInvocationCache invocationCache) {
        if ("CONSTANT".equals(variable.getVarSource())) {
            return;
        }
        String sourceKey = variableCacheKey(variable);
        boolean hadResult = invocationCache.hasVariableResult(sourceKey);
        Set<String> dependencies = collectVariableDependencies(variable, effectiveOptions);
        SourceStepDigests digests = sourceStepDigests(sourceKey, variable.getSourceConfig(), dependencies,
                resolvedParams, invocationCache);
        SourceResolutionResult result = invocationCache.resolveVariable(sourceKey, () -> {
            if (effectiveOptions.isOfflineReplay()) {
                invocationCache.recordReplayMissing("VARIABLE", sourceKey, scriptName);
                return new SourceResolutionResult(0, scriptName, true, null,
                        Collections.emptyMap(), Collections.emptyList());
            }
            Map<String, Object> values = new LinkedHashMap<>(resolvedParams);
            values.remove(scriptName);
            VariableResolveOptions options = copyResolveOptions(effectiveOptions);
            // 缓存真实失败，不能因首次读取使用了状态操作符而把失败永久变成成功空值。
            options.setStatusReferenceKeys(Collections.emptySet());
            RuntimeException failure = null;
            try {
                resolveOneSourceVariable(variable, scriptName, parseJsonMap(variable.getSourceConfig()),
                        values, options, invocationCache);
            } catch (RuntimeException error) {
                failure = error;
            }
            return new SourceResolutionResult(0, scriptName, values.containsKey(scriptName), values.get(scriptName),
                    options.getSourceStates(), List.of(), failure);
        });
        if (externalApiConsumerService == null && result.getFailure() != null) {
            Map<String, Object> pending = pendingExternalCall(result.getFailure());
            if (pending != null && !pending.isEmpty()) {
                Map<String, Object> metadata = new LinkedHashMap<>(pending);
                metadata.put("scriptName", scriptName);
                metadata.put("variableId", variable.getId());
                invocationCache.completeStep(new VariableResolutionInvocationCache.SourceStep(
                        sourceKey, "VARIABLE", digests.configDigest(), digests.inputDigest(),
                        digests.dependencyDigest(), "WAITING_EXTERNAL", null, null,
                        result.getSourceStates(), metadata));
            }
        }
        applyVariableResult(variable, scriptName, resolvedParams, effectiveOptions, result);
        if (!hadResult && result.getFailure() == null && result.isResolved()
                && !effectiveOptions.isSkipApiSources()) {
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("scriptName", scriptName);
            invocationCache.completeStep(new VariableResolutionInvocationCache.SourceStep(
                    sourceKey, "VARIABLE", digests.configDigest(), digests.inputDigest(),
                    digests.dependencyDigest(), "SUCCESS", result.getValue(), null,
                    result.getSourceStates(), metadata));
        }
    }

    private String variableCacheKey(RuleVariable variable) {
        String key = variableSourceIdentity(variable);
        if ("API".equals(variable.getVarSource()) && FrozenExternalApiScope.active()) {
            var frozen = FrozenExternalApiScope.forApi(longValue(parseJsonMap(variable.getSourceConfig()).get("apiConfigId")));
            if (frozen != null) return key + ":" + frozen.identity();
        }
        return key;
    }

    private String variableSourceIdentity(RuleVariable variable) {
        return "VARIABLE:" + (variable.getId() == null ? "DRAFT:" + resolveScriptName(variable) : variable.getId());
    }

    private Map<String, Object> pendingExternalCall(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof ExternalApiInvokeService.ApiInvokeException apiError) {
                return apiError.getPendingAsync();
            }
            current = current.getCause();
        }
        return null;
    }

    private String fingerprintKey(RuleVariable variable) {
        if (variable != null && "CONSTANT".equalsIgnoreCase(variable.getVarSource())
                && variable.getId() != null) {
            return "CONSTANT:" + variable.getId();
        }
        return variableCacheKey(variable);
    }

    private void applyVariableResult(RuleVariable variable, String scriptName, Map<String, Object> values,
                                     VariableResolveOptions options, SourceResolutionResult result) {
        options.mergeSourceStates(result.getSourceStates());
        values.remove(scriptName);
        if (result.getFailure() != null) {
            ExecutionCapacityException capacity = ExecutionCapacityException.find(result.getFailure());
            if (capacity != null) throw capacity;
            if (result.getFailure() instanceof RuleRuntimeCallLogService.HistoryLogWriteException) throw result.getFailure();
            if (result.getFailure() instanceof ExternalApiWaitingException
                    || result.getFailure() instanceof RuleTerminationSignal) throw result.getFailure();
            if (!options.requiresSourceStatus("VARIABLE", variable.getId())) throw result.getFailure();
            values.put(scriptName, parseDefaultValue(variable));
        } else if (result.isResolved()) {
            values.put(scriptName, result.getValue());
            options.getInvocationCache().rememberFieldResult("VARIABLE:" + variable.getId(), result.getValue());
        }
    }

    private void resolveOneSourceVariable(RuleVariable variable, String scriptName, Map<String, Object> config,
                                          Map<String, Object> resolvedParams, VariableResolveOptions effectiveOptions,
                                          VariableResolutionInvocationCache invocationCache) {
        try {
            Object value;
            String varSource = variable.getVarSource();
            if ("API".equals(varSource)) {
                if (effectiveOptions.isSkipApiSources()) {
                    resolvedParams.put(scriptName, null);
                    return;
                }
                value = resolveApiVariable(variable, config, resolvedParams, effectiveOptions, invocationCache);
            } else if ("DB".equals(varSource)) {
                value = resolveDbVariable(variable, config, resolvedParams, effectiveOptions);
            } else if ("DERIVED".equals(varSource)) {
                value = derivedVariableService.resolve(variable, resolvedParams,
                        effectiveOptions.getDerivedReferencePaths(), effectiveOptions.getDerivedFunctions(),
                        effectiveOptions.getHistoryFieldDefinitions(), effectiveOptions);
            } else if ("SFTP".equals(varSource)) {
                value = resolveSftpVariable(variable, config, resolvedParams, effectiveOptions);
            } else {
                value = resolveListVariable(variable, config, resolvedParams, effectiveOptions);
            }
            if (effectiveOptions.isExplainTestValue()) {
                effectiveOptions.recordSourceState("VARIABLE", variable.getId(), "SOURCE_VALUE",
                        value == null ? "EMPTY" : "PRESENT");
            }
            if (value == null) {
                value = parseDefaultValue(variable);
            }
            resolvedParams.put(scriptName, normalizeSourceValue(variable, value, effectiveOptions));
        } catch (Exception e) {
            if (e instanceof com.hengshucredit.rule.server.security.ConsoleAccessDeniedException denied) throw denied;
            ExecutionCapacityException capacity = ExecutionCapacityException.find(e);
            if (capacity != null) throw capacity;
            if (e instanceof RuleRuntimeCallLogService.HistoryLogWriteException failure) throw failure;
            if (e instanceof ExternalApiWaitingException waiting) {
                effectiveOptions.recordSourceState("VARIABLE", variable.getId(), "OUTCOME", "WAITING_EXTERNAL");
                throw waiting;
            }
            boolean tracksStatus = effectiveOptions.requiresSourceStatus("VARIABLE", variable.getId());
            if ("API".equals(variable.getVarSource())) {
                recordApiFailureState(variable, e, effectiveOptions);
            }
            effectiveOptions.recordSourceState("VARIABLE", variable.getId(), "OUTCOME",
                    isTimeout(e) ? "TIMEOUT" : "ERROR");
            boolean fallback = applyExceptionStrategy(variable, config, scriptName, resolvedParams, e, tracksStatus);
            effectiveOptions.recordSourceState("VARIABLE", variable.getId(), "FALLBACK_USED",
                    fallback ? "TRUE" : "FALSE");
        }
    }

    private boolean shouldResolveVariable(RuleVariable variable, String scriptName, Set<String> requiredScriptNames) {
        if (variable == null || variable.getStatus() == null || variable.getStatus() != 1 || !hasText(scriptName)) {
            return false;
        }
        String varSource = variable.getVarSource();
        if (!"API".equals(varSource) && !"DB".equals(varSource) && !"LIST".equals(varSource)
                && !"SFTP".equals(varSource) && !"CONSTANT".equals(varSource) && !"DERIVED".equals(varSource)) {
            return false;
        }
        if (requiredScriptNames == null) {
            return true;
        }
        for (String required : requiredScriptNames) {
            if (scriptName.equals(required) || (required != null && required.startsWith(scriptName + "."))) {
                return true;
            }
        }
        return false;
    }

    private Object normalizeSourceValue(RuleVariable variable, Object value,
                                        VariableResolveOptions options) {
        if (variable != null && options != null
                && options.requiresSourceStatus("VARIABLE", variable.getId())) {
            return value;
        }
        return MissingValueSemantics.normalize(value);
    }

    private boolean shouldRefreshVariable(RuleVariable variable, String scriptName, Map<String, Object> resolvedParams,
                                          VariableResolveOptions options) {
        if (variable == null || scriptName == null) {
            return false;
        }
        // 是否执行由根请求的 ID 缓存决定，调用方同名值不是已计算凭据。
        return !"CONSTANT".equals(variable.getVarSource());
    }

    private boolean hasUnresolvedResolvableDependency(String ownName, Set<String> dependencies,
                                                      Map<String, RuleVariable> variableMap,
                                                      Map<String, RuleModel> modelMap,
                                                      Set<String> requiredScriptNames,
                                                      Map<String, Object> resolvedParams,
                                                      VariableResolveOptions options) {
        for (String dependency : dependencies) {
            if (!hasText(dependency) || dependency.equals(ownName)) {
                continue;
            }
            RuleVariable dependencyVariable = variableMap.get(dependency);
            if (dependencyVariable != null) {
                String scriptName = resolveScriptName(dependencyVariable);
                if (shouldResolveVariable(dependencyVariable, scriptName, requiredScriptNames)
                        && !options.getInvocationCache().hasVariableResult(variableCacheKey(dependencyVariable))
                        && shouldRefreshVariable(dependencyVariable, scriptName, resolvedParams, options)) {
                    return true;
                }
            }
            RuleModel dependencyModel = findRequiredModel(dependency, modelMap);
            String modelCode = dependencyModel == null ? null : trimToNull(dependencyModel.getModelCode());
            if (modelCode != null && !modelCode.equals(ownName) && isModelRequired(modelCode, requiredScriptNames)
                    && !options.getInvocationCache().hasResponse("MODEL:" + dependencyModel.getId())
                    && shouldRefreshModel(dependencyModel, modelCode, resolvedParams, options)) {
                return true;
            }
        }
        return false;
    }

    private Map<String, RuleVariable> buildVariableMap(List<RuleVariable> variables) {
        Map<String, RuleVariable> map = new LinkedHashMap<>();
        if (variables == null) {
            return map;
        }
        for (RuleVariable variable : variables) {
            String scriptName = resolveScriptName(variable);
            if (hasText(scriptName)) {
                map.put(scriptName, variable);
            }
        }
        return map;
    }

    private Map<String, RuleModel> buildModelMap(List<RuleModel> models) {
        Map<String, RuleModel> map = new LinkedHashMap<>();
        if (models == null) {
            return map;
        }
        for (RuleModel model : models) {
            String modelCode = trimToNull(model.getModelCode());
            if (modelCode != null) {
                map.put(modelCode, model);
            }
        }
        return map;
    }

    private Set<String> expandRequiredScriptNames(Set<String> initial, List<RuleVariable> variables,
                                                   List<RuleModel> models, boolean upstreamOnly,
                                                   VariableResolveOptions options) {
        return expandRequiredScriptNames(initial, variables, models, upstreamOnly, options, Map.of());
    }

    private Set<String> expandRequiredScriptNames(Set<String> initial, List<RuleVariable> variables,
                                                  List<RuleModel> models, boolean upstreamOnly, VariableResolveOptions options,
                                                  Map<Long, JSONObject> planningBindings) {
        Map<String, RuleVariable> variableMap = new LinkedHashMap<>();
        for (RuleVariable variable : variables) {
            String scriptName = resolveScriptName(variable);
            if (hasText(scriptName)) {
                variableMap.put(scriptName, variable);
            }
        }
        Map<String, RuleModel> modelMap = new LinkedHashMap<>();
        for (RuleModel model : models) {
            String modelCode = trimToNull(model.getModelCode());
            if (modelCode != null) {
                modelMap.put(modelCode, model);
            }
        }
        Set<String> expanded = initial == null ? new LinkedHashSet<String>() : new LinkedHashSet<>(initial);
        boolean addedStatusRoot = addStatusReferenceRoots(expanded, variables, models, options);
        if (expanded.isEmpty()) {
            return initial == null && !addedStatusRoot ? null : expanded;
        }
        if (!upstreamOnly) addModelsSatisfiedByRequiredInputs(expanded, modelMap);
        List<String> queue = new ArrayList<>(expanded);
        int index = 0;
        while (index < queue.size()) {
            String name = queue.get(index++);
            RuleVariable variable = variableMap.get(name);
            if (variable != null) {
                Set<String> dependencies;
                var binding = !planningBindings.isEmpty() && "API".equals(variable.getVarSource())
                        ? planningBindings.get(longValue(parseJsonMap(variable.getSourceConfig()).get("apiConfigId"))) : null;
                if (binding != null) {
                    // 先定位实际需要的模型，不能为了构造模型输入计划读取已经变更的实时 API。
                    dependencies = new LinkedHashSet<>();
                    binding.getJSONObject("paths").values().forEach(path -> dependencies.add(String.valueOf(path)));
                    collectApiOperandDependencies(parseJsonMap(variable.getSourceConfig()).get("requestOverrides"),
                            options.getDerivedReferencePaths(), dependencies);
                } else {
                    dependencies = collectVariableDependencies(variable, options);
                }
                for (String dependency : dependencies) {
                    if (expanded.add(dependency)) {
                        queue.add(dependency);
                    }
                }
            }
            RuleModel model = findRequiredModel(name, modelMap);
            if (model != null) {
                for (String dependency : collectModelInputNames(model, options)) {
                    if (expanded.add(dependency)) {
                        queue.add(dependency);
                    }
                }
                if (!upstreamOnly) addModelsSatisfiedByRequiredInputs(expanded, modelMap);
            }
        }
        return expanded;
    }

    private boolean addStatusReferenceRoots(Set<String> requiredNames, List<RuleVariable> variables,
                                            List<RuleModel> models, VariableResolveOptions options) {
        if (options == null || options.getStatusReferenceKeys() == null
                || options.getStatusReferenceKeys().isEmpty()) return false;
        boolean added = false;
        for (RuleVariable variable : variables == null ? Collections.<RuleVariable>emptyList() : variables) {
            if (options.requiresSourceStatus("VARIABLE", variable.getId())) {
                String scriptName = resolveScriptName(variable);
                if (hasText(scriptName)) added = requiredNames.add(scriptName) || added;
            }
        }
        for (RuleModel model : models == null ? Collections.<RuleModel>emptyList() : models) {
            if (requiresModelOutputStatus(loadModelDetail(model), options)) {
                String modelCode = trimToNull(model.getModelCode());
                if (modelCode != null) added = requiredNames.add(modelCode) || added;
            }
        }
        return added;
    }

    private void addModelsSatisfiedByRequiredInputs(Set<String> requiredNames, Map<String, RuleModel> modelMap) {
        if (requiredNames == null || requiredNames.isEmpty() || modelMap == null || modelMap.isEmpty()) {
            return;
        }
        boolean changed;
        do {
            changed = false;
            for (RuleModel model : modelMap.values()) {
                String modelCode = trimToNull(model.getModelCode());
                if (modelCode == null || isModelRequired(modelCode, requiredNames)) {
                    continue;
                }
                Set<String> inputNames = collectModelInputNames(model);
                if (!inputNames.isEmpty() && requiredContainsAllModelInputs(modelCode, inputNames, requiredNames)) {
                    changed = requiredNames.add(modelCode) || changed;
                }
            }
        } while (changed);
    }

    private boolean requiredContainsAllModelInputs(String modelCode, Set<String> inputNames, Set<String> requiredNames) {
        for (String inputName : inputNames) {
            if (!requiredContainsModelInput(modelCode, inputName, requiredNames)) {
                return false;
            }
        }
        return true;
    }

    private boolean requiredContainsModelInput(String modelCode, String inputName, Set<String> requiredNames) {
        if (!hasText(inputName)) {
            return false;
        }
        if (requiredNames.contains(inputName)) {
            return true;
        }
        String modelFieldsName = modelCode == null ? null : modelCode + "_fields." + inputName;
        for (String required : requiredNames) {
            if (required == null) {
                continue;
            }
            if (modelFieldsName != null && required.equals(modelFieldsName)) {
                return true;
            }
            if (required.endsWith("." + inputName)) {
                return true;
            }
        }
        return false;
    }

    private RuleModel findRequiredModel(String requiredName, Map<String, RuleModel> modelMap) {
        if (!hasText(requiredName) || modelMap == null || modelMap.isEmpty()) {
            return null;
        }
        RuleModel exact = modelMap.get(requiredName);
        if (exact != null) {
            return exact;
        }
        int dotIndex = requiredName.indexOf('.');
        if (dotIndex > 0) {
            return modelMap.get(requiredName.substring(0, dotIndex));
        }
        return null;
    }

    Set<String> collectVariableDependencies(RuleVariable variable) {
        return collectVariableDependencies(variable, null);
    }

    private Set<String> collectVariableDependencies(RuleVariable variable, VariableResolveOptions options) {
        Set<String> dependencies = new LinkedHashSet<>();
        if (variable == null) {
            return dependencies;
        }
        Map<String, Object> config = parseJsonMap(variable.getSourceConfig());
        String varSource = variable.getVarSource();
        if ("DERIVED".equals(varSource)) {
            Map<String, String> paths = options != null && options.getDerivedReferencePaths() != null
                    ? options.getDerivedReferencePaths() : derivedVariableService.referencePaths(variable.getProjectId());
            JSONObject derivedConfig = JSON.parseObject(variable.getSourceConfig());
            DerivedVariableConfig.validate(derivedConfig);
            for (JSONObject input : DerivedVariableConfig.currentInputs(derivedConfig)) {
                for (OperandDependencyCollector.Reference reference : OperandDependencyCollector.collectReferences(input)) {
                    if ("FUNCTION".equals(reference.getRefType())) continue;
                    String key = reference.getRefType() + ":" + reference.getRefId();
                    String path = paths.get(key);
                    if (path == null) throw new IllegalArgumentException("衍生上游字段不可用: " + key);
                    if (path.equals(resolveScriptName(variable))) throw new IllegalArgumentException("衍生变量不能依赖自身: " + key);
                    dependencies.add(path);
                }
            }
        } else if ("API".equals(varSource)) {
            ExternalApiRequestPlan.validateBinding(config);
            Long apiId = longValue(config.get("apiConfigId"));
            var frozen = FrozenExternalApiScope.forApi(apiId);
            Map<String, String> paths = options == null ? null : options.getDerivedReferencePaths();
            if (frozen != null) paths = frozen.paths();
            if (paths == null && variableService != null) paths = variableService.buildRefScriptNameMap(variable.getProjectId());
            collectApiOperandDependencies(config.get("requestOverrides"), paths, dependencies);
            var cache = options == null ? null : options.getInvocationCache();
            RuleExternalApiConfig api = null;
            if (frozen != null) api = frozen.api(apiId);
            else if (apiConfigMapper != null) api = cache == null ? apiConfigMapper.selectById(apiId)
                    : cache.api(apiId, apiConfigMapper::selectById);
            if (api != null) {
                collectApiConfigDependencies(api, paths, dependencies, cache);
                collectApiOperandDependencies(effectiveApiInputs(ExternalApiRequestPlan.specification(api), config.get("requestOverrides")), paths, dependencies);
            }
        } else if ("DB".equals(varSource)) {
            Object configured = config.get("params");
            if (configured instanceof Iterable<?> values) {
                for (Object value : values) {
                    if (value instanceof Map<?, ?> operand && "REFERENCE".equals(operand.get("kind"))) {
                        dependencies.add(dbReferencePath(variable, operand, options));
                    } else if (!(value instanceof Map<?, ?> operand && "LITERAL".equals(operand.get("kind")))) {
                        collectDependencyValues(value, dependencies);
                    }
                }
            }
        } else if ("LIST".equals(varSource)) {
            Object queryOperands = config.get("queryOperands");
            if (queryOperands instanceof Iterable) {
                for (Object operand : (Iterable<?>) queryOperands) {
                    for (JSONObject reference : OperandValueResolver.collectReferences(JSON.toJSONString(operand))) {
                        if ("FIXED".equals(reference.getString("versionMode"))) continue;
                        String path = options == null || options.getDerivedReferencePaths() == null ? null
                                : options.getDerivedReferencePaths().get(reference.getString("refType") + ":" + reference.getLong("refId"));
                        dependencies.add(path == null
                                ? firstText(reference.getString("value"), reference.getString("code")) : path);
                    }
                }
            }
        } else if ("SFTP".equals(varSource)) {
            if (config.get("remotePath") instanceof Map<?, ?> operand) {
                collectApiOperandDependencies(operand, sourceReferencePaths(variable, options), dependencies);
            } else {
                collectDependencyValues(config.get("remotePath"), dependencies);
            }
            collectDependencyValues(config.get("fileAddress"), dependencies);
            collectDependencyValues(config.get("uploadRemotePath"), dependencies);
        }
        return dependencies;
    }

    private void collectApiConfigDependencies(RuleExternalApiConfig apiConfig, Map<String, String> paths, Set<String> dependencies,
                                              VariableResolutionInvocationCache cache) {
        collectApiOperandDependencies(ExternalApiAuthConfig.inputs(apiConfig.getAuthApiConfig()), paths, dependencies);
        if (externalApiInvokeService != null) collectApiOperandDependencies(externalApiInvokeService.linkedRequestInputs(apiConfig), paths, dependencies);
        var frozen = FrozenExternalApiScope.forApi(apiConfig.getId());
        if (apiConfig.getAuthMode() == null || "INHERIT".equals(apiConfig.getAuthMode())) {
            RuleExternalDatasource datasource = null;
            if (frozen != null) datasource = frozen.datasource(apiConfig.getDatasourceId());
            else if (externalDatasourceMapper != null) datasource = cache == null ? externalDatasourceMapper.selectById(apiConfig.getDatasourceId())
                    : cache.datasource(apiConfig.getDatasourceId(), externalDatasourceMapper::selectById);
            if (datasource != null) collectApiOperandDependencies(ExternalApiAuthConfig.inputs(datasource.getAuthConfig()), paths, dependencies);
        }
    }

    private Set<String> collectModelInputNames(RuleModel model) {
        return collectModelInputNames(model, null);
    }

    private Set<String> collectModelInputNames(RuleModel model, VariableResolveOptions options) {
        Set<String> names = new LinkedHashSet<>();
        RuleModel detail = loadModelDetail(model);
        List<RuleModelInputField> fields = detail == null ? null : detail.getInputFields();
        if (fields != null) {
            for (RuleModelInputField field : fields) {
                names.addAll(modelOperandDependencies(field.getSourceOperand(), options));
                names.addAll(modelOperandDependencies(field.getDefaultOperand(), options));
                String scriptName = field.getVarId() == null || options == null || options.getDerivedReferencePaths() == null
                        ? firstText(field.getScriptName(), field.getFieldName())
                        : options.getDerivedReferencePaths().get(field.getRefType() + ":" + field.getVarId());
                if (hasText(field.getSourceOperand())) scriptName = null;
                if (scriptName != null) {
                    names.add(scriptName);
                }
            }
        }
        String modelCode = detail == null ? null : trimToNull(detail.getModelCode());
        List<RuleModelOutputField> outputFields = detail == null ? null : detail.getOutputFields();
        if (outputFields != null) {
            for (RuleModelOutputField field : outputFields) {
                for (String path : modelOperandDependencies(field.getTransformOperand(), options)) {
                    if (modelCode == null || (!path.equals(modelCode) && !path.startsWith(modelCode + "."))) {
                        names.add(path);
                    }
                }
            }
        }
        return names;
    }

    private Set<String> modelOperandDependencies(String operand, VariableResolveOptions options) {
        Set<String> names = new LinkedHashSet<>();
        for (JSONObject reference : OperandValueResolver.collectReferences(operand)) {
            if ("FIXED".equals(reference.getString("versionMode"))) continue;
            String path = options == null || options.getDerivedReferencePaths() == null ? null
                    : options.getDerivedReferencePaths().get(reference.getString("refType") + ":" + reference.getLong("refId"));
            if (path == null) path = firstText(reference.getString("value"), reference.getString("code"));
            if (hasText(path)) names.add(path);
        }
        return names;
    }

    private void resolveOneModel(RuleModel model, String modelCode, Map<String, Object> resolvedParams,
                                 VariableResolveOptions options, Map<Long, RuleFunction> functions) {
        RuleModel detail = loadModelDetail(model);
        String sourceKey = "MODEL:" + model.getId();
        Set<String> dependencies = collectModelInputNames(model, options);
        SourceStepDigests digests = sourceStepDigests(sourceKey, model.getModelContent(), dependencies,
                resolvedParams, options.getInvocationCache());
        boolean hadResult = options.getInvocationCache().hasResponse(sourceKey);
        // Model responses are source-owned cache entries. Associate the response with
        // the model source so a model config change removes the response itself.
        options.getInvocationCache().associateResponse(sourceKey, sourceKey);
        if (options.isOfflineReplay() && !hadResult) {
            options.getInvocationCache().recordReplayMissing("MODEL", sourceKey, modelCode);
            if (detail != null && com.hengshucredit.rule.server.model.ModelFileFormat.PYTHON.equals(detail.getModelFormat()))
                throw new IllegalStateException("离线回放缺少此 Python 执行版本的历史输出：" + modelCode);
            resolvedParams.put(modelCode, new LinkedHashMap<String, Object>());
            return;
        }
        boolean python = detail != null && com.hengshucredit.rule.server.model.ModelFileFormat.PYTHON.equals(detail.getModelFormat());
        PythonInferenceTrace inference = python ? new PythonInferenceTrace() : null;
        Map<String, Object> modelResult;
        try {
            modelResult = options.getInvocationCache().resolve(sourceKey, () -> {
                boolean draftRoot = model.getId().equals(options.getDraftTestModelId());
                // 入参映射也可能调用其他模型，每次执行只向本次模块事件写入阶段。
                boolean collect = python && !draftRoot && RuntimeContextBridge.currentContext().isRuleTraceEnabled();
                RuntimeTraceService.ModuleTrace pythonModule = collect
                        ? startRuntimeTrace("MODEL", model.getProjectId(), model.getId(), modelCode) : null;
                if (pythonModule != null) {
                    inference.bind(pythonModule.getTraceId(), true);
                    runtimeTraceService.updateModuleDetails(pythonModule, Map.of("traceSteps", inference.steps()));
                }
                Map<String, Object> modelParams;
                try {
                    modelParams = PythonInferenceTrace.map(inference, "MODEL_INPUT_BIND", "引擎映射模型入参",
                            resolvedParams, () -> buildModelParams(detail, resolvedParams, options, inference));
                } catch (RuntimeException error) {
                    if (pythonModule != null) runtimeTraceService.completeModule(pythonModule, false, "模型入参映射失败", null);
                    throw error;
                }
                RuntimeTraceService.ModuleTrace runtimeTrace = pythonModule != null || draftRoot ? pythonModule : startRuntimeTrace(
                        "MODEL", model.getProjectId(), model.getId(), modelCode);
                if (python && runtimeTrace != null && pythonModule == null) inference.bind(runtimeTrace.getTraceId(), false);
                long start = System.currentTimeMillis();
                try {
                    Map<String, Object> result = model.getModelContent() == null
                            ? ruleModelService.execute(model.getId(), modelParams)
                            : ruleModelService.executeSnapshot(model, modelParams, functions);
                    if (!modelSucceeded(result)) {
                        ExecutionCapacityException.Resource resource = result == null ? null
                                : ExecutionCapacityException.Resource.fromCode(result.get("capacityResource"));
                        if (resource != null && "THROTTLED".equals(result.get("executionStatus"))) {
                            throw new ExecutionCapacityException(resource,
                                    "模型[" + modelCode + "]执行未受理：" + modelError(result));
                        }
                        throw new IllegalStateException("模型[" + modelCode + "]执行失败：" + modelError(result));
                    }
                    updateRuntimeTrace(runtimeTrace, model, result);
                    completeRuntimeTrace(runtimeTrace, true, null, System.currentTimeMillis() - start);
                    if (!draftRoot) logModelExecution(model, modelParams, result, null, System.currentTimeMillis() - start,
                            runtimeTrace, null);
                    return result;
                } catch (RuntimeException error) {
                    String status = "ERROR";
                    if (ExecutionCapacityException.find(error) != null) status = "THROTTLED";
                    else if (error instanceof com.hengshucredit.rule.model.PlatformException failure) {
                        status = switch(failure.platformStatus()) {
                            case REQUEST_TIMEOUT -> "TIMEOUT";
                            case SERVICE_UNAVAILABLE -> "UNAVAILABLE";
                            case PARAMETER_INVALID -> "INVALID_INPUT";
                            default -> "ERROR";
                        };
                    }
                    updateRuntimeTrace(runtimeTrace, model, Map.of("executionStatus", status));
                    completeRuntimeTrace(runtimeTrace, false, error.getMessage(), System.currentTimeMillis() - start);
                    if (!draftRoot) logModelExecution(model, modelParams, null, error.getMessage(), System.currentTimeMillis() - start,
                            runtimeTrace, status);
                    throw error;
                }
            });
        } catch (RuntimeException e) {
            ExecutionCapacityException capacity = ExecutionCapacityException.find(e);
            if (capacity != null) throw capacity;
            if (detail != null && com.hengshucredit.rule.server.model.ModelFileFormat.PYTHON.equals(detail.getModelFormat())) throw e;
            if (!requiresModelOutputStatus(detail, options)) throw e;
            recordModelOutcome(detail, options, isTimeout(e) ? "TIMEOUT" : "ERROR", null);
            resolvedParams.put(modelCode, new LinkedHashMap<String, Object>());
            return;
        }
        Object outputs = modelResult.get("outputs");
        Object modelValue = outputs instanceof Map ? outputs : modelResult;
        PythonInferenceTrace.Stage writeback = inference == null ? null : inference.start("MODEL_WRITEBACK", "引擎写回模型结果");
        try {
            writeModelOutputs(modelCode, modelValue, detail, options, resolvedParams, python);
            if (writeback != null) {
                writeback.writebackCounts(modelValue instanceof Map<?, ?> fields ? fields.size() : 0, resolvedParams.size());
                writeback.success();
            }
        } finally {
            if (writeback != null) writeback.close();
        }
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("modelCode", modelCode);
        if (!hadResult) {
            options.getInvocationCache().completeStep(new VariableResolutionInvocationCache.SourceStep(
                    sourceKey, "MODEL", digests.configDigest(), digests.inputDigest(),
                    digests.dependencyDigest(), "SUCCESS", modelValue, modelResult,
                    options.getSourceStates(), metadata));
        }
        checkpoint(options, resolvedParams);
    }

    private void writeModelOutputs(String modelCode, Object modelValue, RuleModel detail, VariableResolveOptions options,
                                   Map<String, Object> resolvedParams, boolean python) {
        resolvedParams.put(modelCode, modelValue);
        if (modelValue instanceof Map && detail != null && detail.getOutputFields() != null) {
            Map<String, String> paths = options.getDerivedReferencePaths() == null ? Map.of() : options.getDerivedReferencePaths();
            options.getInvocationCache().registerHistoryFields(com.hengshucredit.rule.server.derived.HistoricalFieldDefinition.build(
                    List.of(), List.of(), List.of(detail), paths));
            Map<?, ?> outputValues = (Map<?, ?>) modelValue;
            for (RuleModelOutputField field : detail.getOutputFields()) {
                Object value = outputValues.get(python ? field.getFieldName() : firstText(field.getFieldName(), field.getScriptName()));
                if (!python && value == null && hasText(field.getScriptName())) value = outputValues.get(field.getScriptName());
                if (!python && value == null && hasText(field.getFeatureName())) value = outputValues.get(field.getFeatureName());
                boolean present = python ? outputValues.containsKey(field.getFieldName()) : value != null;
                options.recordSourceState("MODEL_OUTPUT", field.getId(), "OUTCOME", "SUCCESS");
                options.recordSourceState("MODEL_OUTPUT", field.getId(), "PRESENCE",
                        present ? "PRESENT" : "MISSING");
                if (python && !present) continue;
                options.getInvocationCache().rememberFieldResult("MODEL_OUTPUT:" + field.getId(), value);
                OperandValueResolver.write(field.getTargetOperand(), resolvedParams, value, options.getDerivedReferencePaths());
            }
        }
    }

    private void collectApiOperandDependencies(Object node, Map<String, String> paths, Set<String> dependencies) {
        if (node instanceof Map<?, ?> map) {
            if ("LITERAL".equals(map.get("kind"))) return;
            if (("REFERENCE".equals(map.get("kind")) || "PATH".equals(map.get("kind"))) && map.get("refId") != null && map.get("refType") != null) {
                String key = map.get("refType") + ":" + map.get("refId");
                String path = paths == null ? null : paths.get(key);
                if (path == null) throw new IllegalArgumentException("外数入参引用无法解析: " + key);
                dependencies.add(path);
            }
            map.forEach((key, value) -> collectApiOperandDependencies("authApiConfig".equals(key) && value instanceof String text ? ExternalApiAuthConfig.inputs(text) : value, paths, dependencies));
        } else if (node instanceof Iterable<?> list) {
            list.forEach(value -> collectApiOperandDependencies(value, paths, dependencies));
        }
    }

    private Object effectiveApiInputs(Object node, Object rawOverrides) {
        Map<?, ?> overrides = rawOverrides instanceof Map<?, ?> map ? map : Map.of();
        if (node instanceof Map<?, ?> map) {
            Map<String, Object> result = new LinkedHashMap<>();
            map.forEach((key, value) -> {
                if (!Set.of("sample", "samples", "requestSample", "responseSample", "responseBranches", "exceptionBranches").contains(String.valueOf(key))) result.put(String.valueOf(key), effectiveApiInputs(value, overrides));
            });
            if (map.get("id") != null && map.containsKey("location") && overrides.containsKey(String.valueOf(map.get("id")))) {
                result.put("value", overrides.get(String.valueOf(map.get("id")))); result.remove("defaultValue");
            }
            return result;
        }
        if (node instanceof List<?> list) return list.stream().map(value -> effectiveApiInputs(value, overrides)).toList();
        return node;
    }

    private void collectDependencyValues(Object value, Set<String> dependencies) {
        if (value == null) {
            return;
        }
        if (value instanceof Map) {
            for (Object nested : ((Map<?, ?>) value).values()) {
                collectDependencyValues(nested, dependencies);
            }
            return;
        }
        if (value instanceof Iterable) {
            for (Object nested : (Iterable<?>) value) {
                collectDependencyValues(nested, dependencies);
            }
            return;
        }
        if (value.getClass().isArray()) {
            int length = Array.getLength(value);
            for (int i = 0; i < length; i++) {
                collectDependencyValues(Array.get(value, i), dependencies);
            }
            return;
        }
        if (value instanceof String) {
            collectDependencyText((String) value, dependencies);
        }
    }

    private void collectDependencyText(String text, Set<String> dependencies) {
        String value = trimToNull(text);
        if (value == null) {
            return;
        }
        if (value.startsWith("$.")) {
            dependencies.add(value.substring(2));
            return;
        }
        if (value.startsWith("${") && value.endsWith("}")) {
            dependencies.add(value.substring(2, value.length() - 1));
            return;
        }
        int start = value.indexOf("${");
        while (start >= 0) {
            int end = value.indexOf("}", start);
            if (end < 0) {
                break;
            }
            String path = value.substring(start + 2, end).trim();
            if (!path.isEmpty()) {
                dependencies.add(path);
            }
            start = value.indexOf("${", end + 1);
        }
        if (isReferencePathText(value)) {
            dependencies.add(value);
        }
    }

    private String pendingNames(List<RuleVariable> variables, List<RuleModel> models) {
        List<String> names = new ArrayList<>();
        if (variables != null) {
            for (RuleVariable variable : variables) {
                String scriptName = resolveScriptName(variable);
                if (hasText(scriptName)) {
                    names.add(scriptName);
                }
            }
        }
        if (models != null) {
            for (RuleModel model : models) {
                String modelCode = trimToNull(model.getModelCode());
                if (modelCode != null) {
                    names.add(modelCode);
                }
            }
        }
        return names.toString();
    }

    private boolean isModelRequired(String modelCode, Set<String> requiredScriptNames) {
        for (String required : requiredScriptNames) {
            if (modelCode.equals(required) || (required != null && required.startsWith(modelCode + "."))) {
                return true;
            }
        }
        return false;
    }

    private boolean shouldRefreshModel(RuleModel model, String modelCode, Map<String, Object> resolvedParams,
                                       VariableResolveOptions options) {
        return !options.getInvocationCache().hasResponse("MODEL:" + model.getId());
    }

    private boolean requiresModelOutputStatus(RuleModel model, VariableResolveOptions options) {
        if (model == null || options == null || model.getOutputFields() == null) return false;
        for (RuleModelOutputField field : model.getOutputFields()) {
            if (options.requiresSourceStatus("MODEL_OUTPUT", field.getId())) return true;
        }
        return false;
    }

    private void recordModelOutcome(RuleModel model, VariableResolveOptions options,
                                    String outcome, String presence) {
        if (model == null || options == null || model.getOutputFields() == null) return;
        for (RuleModelOutputField field : model.getOutputFields()) {
            options.recordSourceState("MODEL_OUTPUT", field.getId(), "OUTCOME", outcome);
            if (presence != null) {
                options.recordSourceState("MODEL_OUTPUT", field.getId(), "PRESENCE", presence);
            } else if (!"SUCCESS".equals(outcome)) {
                options.recordSourceState("MODEL_OUTPUT", field.getId(), "PRESENCE", "MISSING");
            }
        }
    }

    private boolean modelSucceeded(Map<String, Object> result) {
        Object success = result == null ? null : result.get("success");
        return Boolean.TRUE.equals(success) || (success instanceof Number && ((Number) success).intValue() == 1);
    }

    private String modelError(Map<String, Object> result) {
        if (result == null) {
            return "返回为空";
        }
        Object error = firstNonNull(result.get("error"), result.get("message"));
        return error == null ? "未知错误" : String.valueOf(error);
    }

    Map<String, Object> buildModelParams(RuleModel model, Map<String, Object> resolvedParams) {
        Map<String, Object> params = resolvedParams == null ? new LinkedHashMap<>() : new LinkedHashMap<>(resolvedParams);
        Map<String, Object> referenceValues = referenceValues(
                model == null ? null : model.getProjectId(), resolvedParams);
        List<RuleModelInputField> fields = model == null ? null : model.getInputFields();
        if (fields == null || fields.isEmpty()) {
            return params;
        }
        for (RuleModelInputField field : fields) {
            String fieldName = firstText(field.getFieldName(), field.getScriptName());
            String scriptName = firstText(field.getScriptName(), field.getFieldName());
            if (fieldName == null || scriptName == null) {
                continue;
            }
            Object value = OperandValueResolver.resolve(field.getSourceOperand(), resolvedParams,
                    referenceValues, this::invokeOperandFunction);
            if (value == null) value = readPath(resolvedParams, scriptName);
            if (value == null && !fieldName.equals(scriptName)) {
                value = readPath(resolvedParams, fieldName);
            }
            String modelCode = model == null ? null : trimToNull(model.getModelCode());
            if (value == null && modelCode != null) {
                value = readPath(resolvedParams, modelCode + "_fields." + scriptName);
            }
            if (value == null && modelCode != null && !fieldName.equals(scriptName)) {
                value = readPath(resolvedParams, modelCode + "_fields." + fieldName);
            }
            if (value == null) {
                value = findUniqueNestedFieldValue(resolvedParams, fieldName);
            }
            if (value == null) {
                value = OperandValueResolver.resolve(field.getDefaultOperand(), resolvedParams,
                        referenceValues, this::invokeOperandFunction);
            }
            if (value == null && hasText(field.getDefaultValue())) {
                value = parseJsonOrRaw(field.getDefaultValue());
            }
            params.put(fieldName, value);
        }
        return params;
    }

    private Map<String, Object> buildModelParams(RuleModel model, Map<String, Object> values,
                                                VariableResolveOptions options, PythonInferenceTrace inference) {
        boolean python = com.hengshucredit.rule.server.model.ModelFileFormat.PYTHON.equals(model.getModelFormat());
        // 仅兼容显式的模型原生输入容器；受管引用不通过字段名称猜测。
        Map<String, Object> inputs = new LinkedHashMap<>(values);
        if (model.getInputFields() != null) {
            for (RuleModelInputField field : model.getInputFields()) {
                if (field.getVarId() != null || hasText(field.getSourceOperand())) continue;
                String name = firstText(field.getScriptName(), field.getFieldName());
                if (!inputs.containsKey(name)) {
                    Object value = readPath(values, model.getModelCode() + "_fields." + name);
                    if (value != null || python && PythonModelInputs.present(values, model.getModelCode() + "_fields." + name)) inputs.put(name, value);
                }
            }
        }
        Map<String, String> paths = options.getDerivedReferencePaths();
        if (paths == null) paths = options.getVariableReferencePaths();
        if (paths == null) paths = Collections.emptyMap();
        Map<String, Object> references = new LinkedHashMap<>();
        paths.forEach((key, path) -> {
            if (!python || PythonModelInputs.present(values, path)) references.put(key,
                    com.hengshucredit.rule.server.derived.HistoryFieldValues.read(values, path));
        });
        OperandValueResolver.FunctionInvoker functions = (id, code, args) -> {
            if (id == null || options.getDerivedFunctions() == null) return invokeOperandFunction(id, code, args);
            RuleFunction function = options.getDerivedFunctions().get(id);
            if (function == null) throw new IllegalArgumentException("模型输入引用函数不在执行快照中: " + id);
            return ruleFunctionService.invokeSnapshot(function, args);
        };
        Map<String,Object> supplied = null;
        if (python) {
            if (model.getId().equals(options.getTestedModelId())) supplied = options.getTestedModelInput();
            else if (values.get(model.getModelCode() + "_fields") instanceof Map<?,?> container) {
                supplied = new LinkedHashMap<>();
                for (var entry : container.entrySet()) supplied.put((String) entry.getKey(), entry.getValue());
            }
        }
        Map<String, Object> bound = python ? PythonModelInputs.bind(model.getInputFields(), inputs, references, functions, supplied)
                : OperandValueResolver.bindModelInputs(model.getInputFields(), inputs, references, functions);
        return new BoundModelInputs(bound, references, paths, options.getDerivedFunctions() != null, options.isPythonPreview(), inference);
    }

    private Object findUniqueNestedFieldValue(Map<String, Object> params, String fieldName) {
        if (params == null || !hasText(fieldName)) {
            return null;
        }
        Object matched = null;
        boolean found = false;
        for (Object value : params.values()) {
            if (!(value instanceof Map)) {
                continue;
            }
            Map<?, ?> nested = (Map<?, ?>) value;
            if (!nested.containsKey(fieldName)) {
                continue;
            }
            if (found) {
                return null;
            }
            matched = nested.get(fieldName);
            found = true;
        }
        return matched;
    }

    private RuleModel loadModelDetail(RuleModel model) {
        if (ruleModelService == null || model == null || model.getId() == null) {
            return model;
        }
        if (model.getInputFields() != null || model.getOutputFields() != null) {
            return model;
        }
        RuleModel detail = ruleModelService.getDetail(model.getId());
        return detail == null ? model : detail;
    }

    private List<RuleModel> loadProjectModels(Long projectId) {
        if (ruleModelService == null) {
            return Collections.emptyList();
        }
        try {
            List<RuleModel> models = ruleModelService.listByProject(projectId);
            return models == null ? Collections.emptyList() : models;
        } catch (Exception e) {
            return Collections.emptyList();
        }
    }

    public Map<String, Object> testVariable(Long variableId, Map<String, Object> inputParams) {
        if (variableId == null) {
            throw new IllegalArgumentException("变量ID不能为空");
        }
        RuleVariable variable = variableService.getById(variableId);
        if (variable == null) {
            throw new IllegalArgumentException("变量不存在");
        }
        String varSource = variable.getVarSource();
        if (!"INPUT".equals(varSource) && !"API".equals(varSource) && !"DB".equals(varSource) && !"LIST".equals(varSource)
                && !"SFTP".equals(varSource) && !"DERIVED".equals(varSource)) {
            throw new IllegalArgumentException("该来源不支持变量在线测试");
        }
        String scriptName = resolveScriptName(variable);
        if (!hasText(scriptName)) {
            throw new IllegalArgumentException("变量缺少脚本名称");
        }
        VariableResolveOptions options = VariableResolveOptions.consoleTest();
        options.setForceRefreshSource(true);
        options.setExplainTestValue(true);
        options.setRequiredScriptNames(new LinkedHashSet<>(Collections.singletonList(scriptName)));
        Map<String, Object> params = inputParams == null ? new LinkedHashMap<>() : new LinkedHashMap<>(inputParams);
        Map<String, Object> resolved;
        if ("INPUT".equals(varSource)) {
            resolved = new LinkedHashMap<>(params);
            options.recordSourceState("VARIABLE", variableId, "SOURCE_VALUE", !params.containsKey(scriptName)
                    ? "ABSENT" : params.get(scriptName) == null ? "EMPTY" : "PRESENT");
        } else {
            resolved = resolve(variable.getProjectId(), params, options);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("variableId", variable.getId());
        result.put("varCode", variable.getVarCode());
        result.put("scriptName", scriptName);
        result.put("varSource", varSource);
        result.put("inputParams", params);
        result.put("resolvedValue", resolved.get(scriptName));
        result.put("sourceEvidence", options.getSourceStates().getOrDefault("VARIABLE:" + variableId, Map.of()));
        result.put("resolvedParams", resolved);
        if (options.getInvocationCache() != null) result.put("externalCalls", options.getInvocationCache().completedApiCalls());
        return result;
    }

    public Map<String, Object> previewVariable(
            RuleVariable variable, Map<String, Object> inputParams) {
        try (var versions = resourceVersions == null ? null : resourceVersions.bind(variable == null ? null : variable.getProjectId(),
                inputParams == null ? Map.of() : inputParams, VariableResolveOptions.consoleTest())) {
            return previewVersionedVariable(variable, inputParams);
        }
    }

    private Map<String, Object> previewVersionedVariable(RuleVariable variable, Map<String, Object> inputParams) {
        if (variable == null) {
            throw new IllegalArgumentException("字段草稿不能为空");
        }
        String varSource = variable.getVarSource();
        if (!"API".equals(varSource) && !"DB".equals(varSource)
                && !"LIST".equals(varSource) && !"SFTP".equals(varSource) && !"DERIVED".equals(varSource)) {
            throw new IllegalArgumentException(
                    "仅支持预览 API、数据库、名单、SFTP、衍生字段");
        }
        String scriptName = resolveScriptName(variable);
        if (!hasText(scriptName)) {
            throw new IllegalArgumentException("字段编码不能为空");
        }
        VariableResolveOptions options = VariableResolveOptions.consoleTest();
        options.setForceRefreshSource(true);
        options.setCaptureDatabasePreview(true);
        options.setInvocationCache(new VariableResolutionInvocationCache());
        Map<String, Object> params = inputParams == null
                ? new LinkedHashMap<>()
                : new LinkedHashMap<>(inputParams);
        Map<String, Object> resolved = new LinkedHashMap<>(params);
        if ("DERIVED".equals(varSource)) {
            options.setDerivedReferencePaths(derivedVariableService.referencePaths(variable.getProjectId()));
            options.setRequiredScriptNames(collectVariableDependencies(variable, options));
            resolveInto(variable.getProjectId(), resolved, options);
        }
        resolveOneSourceVariable(variable, scriptName,
                parseJsonMap(variable.getSourceConfig()), resolved,
                options, options.getInvocationCache());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("variableId", variable.getId());
        result.put("varCode", variable.getVarCode());
        result.put("scriptName", scriptName);
        result.put("varSource", varSource);
        result.put("inputParams", params);
        result.put("resolvedValue", resolved.get(scriptName));
        result.put("resolvedParams", resolved);
        result.put("externalCalls", options.getInvocationCache().completedApiCalls());
        if ("DB".equals(varSource)) result.put("databaseRows", options.getDatabasePreviewRows());
        return result;
    }

    private Object resolveApiVariable(RuleVariable variable, Map<String, Object> config, Map<String, Object> params,
                                      VariableResolveOptions options,
                                      VariableResolutionInvocationCache invocationCache) {
        Long apiConfigId = longValue(config.get("apiConfigId"));
        if (apiConfigId == null) {
            throw new IllegalArgumentException("API变量缺少 apiConfigId");
        }
        ExternalApiRequestPlan.validateBinding(config);
        Map<String, Object> requestParams = params;
        Map<String, Object> response;
        if (externalApiConsumerService != null) {
            response = externalApiConsumerService.resolve(variable.getProjectId(), apiConfigId, config, requestParams,
                    options, variableSourceIdentity(variable), params);
        } else {
            String cacheKey = externalApiInvokeService.invocationCacheKey(apiConfigId, requestParams);
            invocationCache.associateResponse(variableCacheKey(variable), cacheKey);
            response = invocationCache.resolve(cacheKey, () -> externalApiInvokeService.invoke(apiConfigId, requestParams));
        }
        recordApiState(variable, response, options);
        ExternalApiConsumerService.recordStatus(response, options, "VARIABLE", variable.getId());
        if (Boolean.FALSE.equals(response.get("success")) && !Boolean.TRUE.equals(response.get("fallback"))) {
            if (response.get("exceptionStrategy") != null
                    && !hasText(stringValue(config.get("exceptionStrategy")))) {
                config.put("exceptionStrategy", response.get("exceptionStrategy"));
            }
            throw new IllegalStateException("外数调用失败: " + response.getOrDefault("errorMessage", response.get("sourceOutcome")));
        }
        String resultPath = stringValue(config.get("resultPath"));
        Object value = ExternalApiConsumerService.select(response, resultPath);
        String scriptName = resolveScriptName(variable);
        if (("OBJECT".equals(variable.getVarType()) || "MAP".equals(variable.getVarType())) && params.get(scriptName) instanceof Map<?, ?>) {
            value = ExternalApiConsumerService.merge(params.get(scriptName), value);
        }
        logApiAssignment(variable, apiConfigId, resultPath, value, response);
        return value;
    }

    void resolveApiDependencies(Long projectId, Map<String, Object> binding, Map<String, Object> values,
                                VariableResolveOptions options) {
        resolveSourceDependencies(projectId, "API", binding, values, options);
    }

    void resolveSqlDependencies(Long projectId, Map<String, Object> binding, Map<String, Object> values,
                                VariableResolveOptions options) {
        resolveSourceDependencies(projectId, "DB", binding, values, options);
    }

    private void resolveSourceDependencies(Long projectId, String sourceType, Map<String, Object> binding,
                                           Map<String, Object> values, VariableResolveOptions options) {
        RuleVariable source = new RuleVariable();
        source.setProjectId(projectId);
        source.setVarSource(sourceType);
        source.setSourceConfig(JSON.toJSONString(binding));
        Set<String> dependencies = collectVariableDependencies(source, options);
        if (dependencies.isEmpty()) return;
        Set<String> original = options.getRequiredScriptNames();
        try {
            options.setRequiredScriptNames(dependencies);
            var snapshot = options.getRuntimeSnapshot();
            if (snapshot == null) resolveInto(projectId, values, options);
            else resolveIntoSnapshot(snapshot.getVariables(), snapshot.getModels(), snapshot.getFunctions(), values, options);
        } finally {
            options.setRequiredScriptNames(original);
        }
    }

    /** 在变量真正写入 resolvedParams 前记录 API 返回到变量/对象的赋值结果。 */
    private void logApiAssignment(RuleVariable variable, Long apiConfigId, String resultPath,
                                  Object value, Map<String, Object> response) {
        if (variable == null) return;
        String callId = response == null || response.get("callId") == null
                ? null : String.valueOf(response.get("callId"));
        Map<String, Object> externalCall = new LinkedHashMap<>();
        if (response != null && response.get("externalCall") instanceof Map<?, ?> rawExternalCall) {
            for (Map.Entry<?, ?> entry : rawExternalCall.entrySet()) {
                if (entry.getKey() != null) externalCall.put(String.valueOf(entry.getKey()), entry.getValue());
            }
        }
        String traceId = externalCall.get("traceId") == null ? null : String.valueOf(externalCall.get("traceId"));
        Map<String, Object> step = new LinkedHashMap<>();
        step.put("sequence", 1);
        step.put("type", "EXTERNAL_ASSIGNMENT");
        step.put("label", "外数结果赋值到引擎变量/对象");
        step.put("status", "SUCCESS");
        step.put("callId", callId);
        step.put("traceId", traceId);
        step.put("apiConfigId", apiConfigId);
        step.put("variableId", variable.getId());
        step.put("targetPath", resolveScriptName(variable));
        step.put("resultPath", hasText(resultPath) ? resultPath : "body");
        step.put("value", externalApiInvokeService.maskSensitiveForLog(value));
        RuntimeContextBridge.addTraceEvent(new LinkedHashMap<>(step));
        if (runtimeCallLogService == null) return;
        RuleRuntimeCallLog log = new RuleRuntimeCallLog();
        log.setModuleType("DATASOURCE");
        log.setActionType("API_ASSIGNMENT");
        log.setCallId(callId);
        log.setTraceId(traceId);
        Object ruleTraceId = RuntimeContextBridge.currentRule().get("traceId");
        Object rootTraceId = RuntimeContextBridge.currentContext().rootRule().get("traceId");
        if (ruleTraceId != null) log.setRuleTraceId(String.valueOf(ruleTraceId));
        if (rootTraceId != null) log.setRootTraceId(String.valueOf(rootTraceId));
        log.setProjectId(resolveRuntimeProjectId(variable));
        log.setTargetRefId(apiConfigId);
        log.setTargetCode(resolveScriptName(variable));
        log.setTargetName(variable.getVarLabel());
        log.setSuccess(1);
        log.setRequestSuccess(1);
        log.setProviderRequest(0);
        log.setRequestMethod("ASSIGN");
        log.setRequestBody(runtimeCallLogService.toJson(Map.of(
                "resultPath", hasText(resultPath) ? resultPath : "body",
                "targetPath", resolveScriptName(variable))));
        log.setResponseStatus(200);
        log.setResponseBody(runtimeCallLogService.toJson(step));
        log.setTraceSteps(runtimeCallLogService.toJson(List.of(step)));
        Map<String, Object> history = new LinkedHashMap<>();
        history.put("targetPath", resolveScriptName(variable));
        history.put("value", externalApiInvokeService.maskSensitiveForLog(value));
        log.setHistoryFields(runtimeCallLogService.toJson(history));
        runtimeCallLogService.safeSave(log);
    }

    private Long resolveRuntimeProjectId(RuleVariable variable) {
        Object project = RuntimeContextBridge.currentContext().rootRule().get("projectId");
        if (project instanceof Number number && number.longValue() > 0) return number.longValue();
        if (project != null) {
            try {
                long value = Long.parseLong(String.valueOf(project));
                if (value > 0) return value;
            } catch (NumberFormatException ignored) {
                // 规则外的变量在线测试没有根项目上下文。
            }
        }
        return variable == null ? null : variable.getProjectId();
    }

    private Object resolveDbVariable(RuleVariable variable, Map<String, Object> config, Map<String, Object> params,
                                     VariableResolveOptions options) throws Exception {
        Long datasourceId = longValue(config.get("dbDatasourceId"));
        if (datasourceId == null) {
            datasourceId = longValue(config.get("datasourceId"));
        }
        String sql = stringValue(config.get("sql"));
        if (datasourceId == null) {
            throw new IllegalArgumentException("DB变量缺少 datasourceId");
        }
        if (!hasText(sql)) {
            throw new IllegalArgumentException("DB变量缺少查询SQL");
        }
        List<Object> queryParams = alignQueryParamsWithSql(sql, buildDbParamList(variable, config.get("params"), params, options));
        DatabaseQueryOptions queryOptions = DatabaseQueryOptions.from(config, 1000);
        int maxRows = queryOptions.maxRows();
        long start = System.currentTimeMillis();
        LocalDateTime startTime = LocalDateTime.now();
        RuleDbDatasource datasource = authorizedDatabase(datasourceId, options);
        Map<String, Object> request = buildDbLogRequest(datasource, variable, config, sql, queryParams, maxRows, startTime);
        request.put("queryTimeoutSeconds", queryOptions.queryTimeoutSeconds());
        request.put("maxContentBytes", queryOptions.maxContentBytes());
        RuntimeTraceService.ModuleTrace runtimeTrace = startRuntimeTrace(
                "DATABASE", variable.getProjectId(), datasourceId, resolveScriptName(variable));
        try {
            List<Map<String, Object>> rows = dbConnectPools.query(datasourceId, sql, queryParams,
                    maxRows, queryOptions.queryTimeoutSeconds(), queryOptions.maxContentBytes());
            if (options.isCaptureDatabasePreview()) options.setDatabasePreviewRows(rows);
            if (options.isExplainTestValue()) options.recordSourceState("VARIABLE", variable.getId(), "ROW_COUNT", rows == null ? 0 : rows.size());
            options.recordSourceState("VARIABLE", variable.getId(), "OUTCOME", "SUCCESS");
            options.recordSourceState("VARIABLE", variable.getId(), "DATA_STATE",
                    rows == null || rows.isEmpty() ? "NO_DATA" : "HAS_DATA");
            String resultPath = stringValue(config.get("resultPath"));
            Object extracted = null;
            if (hasText(resultPath)) {
                extracted = readPath(rows, resultPath);
            } else {
                extracted = defaultDbValue(rows, maxRows);
            }
            Map<String, Object> response = buildDbLogResponse("SUCCESS", rows, resultPath, extracted, startTime, null);
            updateDatabaseTrace(runtimeTrace, sql, queryParams, queryOptions, resultPath,
                    rows == null ? 0 : rows.size(), extracted, null);
            completeRuntimeTrace(runtimeTrace, true, null, System.currentTimeMillis() - start);
            logVariableSource("DATABASE", "DB_VARIABLE_QUERY", variable, datasourceId, request,
                    response, null, System.currentTimeMillis() - start, runtimeTrace);
            return extracted;
        } catch (Exception e) {
            Map<String, Object> response = buildDbLogResponse("FAILED", null, stringValue(config.get("resultPath")), null, startTime, e.getMessage());
            updateDatabaseTrace(runtimeTrace, sql, queryParams, queryOptions, stringValue(config.get("resultPath")),
                    0, null, e.getMessage());
            completeRuntimeTrace(runtimeTrace, false, e.getMessage(), System.currentTimeMillis() - start);
            logVariableSource("DATABASE", "DB_VARIABLE_QUERY", variable, datasourceId, request,
                    response, e.getMessage(), System.currentTimeMillis() - start, runtimeTrace);
            throw e;
        }
    }

    private Object resolveSftpVariable(RuleVariable variable, Map<String, Object> config,
                                       Map<String, Object> params, VariableResolveOptions options) throws Exception {
        Long datasourceId = longValue(config.get("sftpDatasourceId"));
        boolean internal = Boolean.TRUE.equals(config.get("engineSftp"));
        Long project = options.getExecutionProjectId() != null ? options.getExecutionProjectId() : variable.getProjectId();
        var auth = options.getProjectAuthContext();
        boolean institution = auth != null && auth.isInstitutionAccess();
        if (internal && (datasourceId != null || (!institution && (project == null || project <= 0))))
            throw new IllegalArgumentException("内置 SFTP 需要明确的执行项目");
        if (!internal && (datasourceId == null || datasourceId <= 0)) throw new IllegalArgumentException("SFTP变量缺少 sftpDatasourceId");
        if (institution && !internal) {
            // 先核对主表的当前归属，再访问文件缓存或建立远程连接。
            var source = sftpConnectPools.datasource(datasourceId);
            if (!auth.allowsDependency(source.getScope(), source.getProjectId()))
                throw new com.hengshucredit.rule.server.security.ConsoleAccessDeniedException("SFTP 数据源超出本次执行范围");
        }
        // 机构收件目录的完整路径包含机构和鉴权 ID，跨请求与根执行缓存均按该路径隔离。
        Long cacheNamespace = internal ? Long.valueOf(institution ? 0L : -project) : datasourceId;
        Object path = config.get("remotePath");
        Object configuredPath = path instanceof Map<?, ?>
                ? ExternalApiRequestPlan.evaluate(path, params, sourceReferencePaths(variable, options))
                : parseConfiguredValue(path, params);
        String evaluatedPath = stringValue(configuredPath).trim();
        // 账户归属必须在根执行缓存、跨请求缓存及远端访问之前验证。
        boolean credentialInbox = internal && (institution || evaluatedPath.startsWith("@inbox/"));
        String inboxPath = evaluatedPath.startsWith("@inbox/") ? evaluatedPath.substring("@inbox/".length()) : evaluatedPath;
        if (credentialInbox && !institution && (auth == null || !java.util.Objects.equals(auth.getProjectId(), project)))
            throw new com.hengshucredit.rule.server.security.ConsoleAccessDeniedException("读取鉴权收件目录需要项目调用身份");
        String remotePath = credentialInbox ? engineSftpFiles.credentialPath(auth, inboxPath)
                : internal ? engineSftpFiles.projectPath(project, evaluatedPath) : evaluatedPath;
        if (!hasText(remotePath)) throw new IllegalArgumentException("SFTP变量缺少远端文件路径");
        String fileAddress = stringValue(parseConfiguredValue(config.get("fileAddress"), params)).trim();
        boolean uploadEnabled = hasText(fileAddress);
        if (!internal && filePermissions != null) {
            filePermissions.requirePermission("SFTP",datasourceId,"sftp:download");
            if (uploadEnabled) filePermissions.requirePermission("SFTP",datasourceId,"sftp:upload");
        }
        if (internal && uploadEnabled) throw new IllegalArgumentException("内置 SFTP 由上传方写入文件，请提供项目文件路径");
        String uploadRemotePath = stringValue(parseConfiguredValue(config.get("uploadRemotePath"), params)).trim();
        if (uploadEnabled && !hasText(uploadRemotePath)) uploadRemotePath = remotePath;
        String outputFormat = stringValue(config.get("outputFormat"));
        if (!hasText(outputFormat)) outputFormat = "TEXT";
        outputFormat = outputFormat.toUpperCase(java.util.Locale.ROOT);
        int retryCount = intConfig(config.get("retryCount"), 2, 0, 5);
        long retryBackoffMs = longConfig(config.get("retryBackoffMs"), 200L, 0L, 60000L);
        double retryBackoffMultiplier = doubleConfig(config.get("retryBackoffMultiplier"), 2D, 1D, 5D);
        int cacheSeconds = intConfig(config.get("cacheSeconds"), 0, 0, 86400);
        int uploadTimeoutMs = intConfig(config.get("uploadTimeoutMs"), 30000, 100, 300000);
        long start = System.currentTimeMillis();
        RuntimeTraceService.ModuleTrace runtimeTrace = startRuntimeTrace(
                "SFTP", internal ? project : resolveRuntimeProjectId(variable), datasourceId, resolveScriptName(variable));
        RuleSftpDatasource datasource = null;
        String normalizedPath = remotePath;
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("sftpDatasourceId", datasourceId);
        if (internal) {
            request.put("engineSftp", true);
            request.put("projectId", project);
        }
        request.put("remotePath", normalizedPath);
        request.put("targetVariable", resolveScriptName(variable));
        request.put("outputFormat", outputFormat);
        request.put("retryCount", retryCount);
        request.put("retryBackoffMs", retryBackoffMs);
        request.put("retryBackoffMultiplier", retryBackoffMultiplier);
        request.put("cacheSeconds", cacheSeconds);
        request.put("uploadEnabled", uploadEnabled);
        request.put("uploadRemotePath", hasText(uploadRemotePath) ? uploadRemotePath : null);
        request.put("uploadTimeoutMs", uploadTimeoutMs);
        try {
            AtomicInteger actualRetryCount = new AtomicInteger();
            AtomicInteger uploadedBytes = new AtomicInteger();
            AtomicBoolean executionCacheHit = new AtomicBoolean();
            AtomicBoolean runtimeCacheHit = new AtomicBoolean();
            SftpFileCache.Lookup preliminary = sftpFileCache == null
                    ? null : sftpFileCache.get(sftpFileCache.key(cacheNamespace, remotePath), cacheSeconds);
            SftpFileCache.LoadResult loaded;
            if (preliminary != null) {
                loaded = new SftpFileCache.LoadResult(preliminary.content(), true, false);
            } else {
                if (!internal) {
                    datasource = sftpConnectPools.connectionConfig(datasourceId);
                    normalizedPath = sftpConnectPools.remotePath(remotePath, datasource);
                }
                request.put("remotePath", normalizedPath);
                String resolvedPath = normalizedPath;
                String cacheKey = sftpFileCache == null ? null : sftpFileCache.key(cacheNamespace, resolvedPath);
                String resolvedUploadPath = uploadEnabled
                        ? sftpConnectPools.remotePath(uploadRemotePath, datasource) : null;
                RuleSftpDatasource effectiveDatasource = datasource;
                request.put("uploadRemotePath", resolvedUploadPath);
                // 以最终远端文件路径作为根执行键；上传型变量与只读型变量也能复用同一文件。
                String executionKey = "SFTP_EXECUTION:" + cacheNamespace + ":" + resolvedPath;
                java.util.concurrent.Callable<byte[]> loader = () -> {
                    if (sftpFileCache != null && cacheSeconds > 0) {
                        SftpFileCache.Lookup cachedBeforeUpload = sftpFileCache.get(cacheKey, cacheSeconds);
                        if (cachedBeforeUpload != null) {
                            runtimeCacheHit.set(true);
                            return cachedBeforeUpload.content();
                        }
                    }
                    if (uploadEnabled) {
                        byte[] source = sftpConnectPools.readFileAddress(fileAddress,
                                effectiveDatasource.getMaxFileSizeBytes(), uploadTimeoutMs);
                        sftpConnectPools.uploadFileWithRetry(datasourceId, resolvedUploadPath, source,
                                retryCount, retryBackoffMs, retryBackoffMultiplier);
                        uploadedBytes.set(source.length);
                    }
                    java.util.concurrent.Callable<byte[]> read = () -> {
                        if (credentialInbox) return engineSftpFiles.readCredential(auth, inboxPath);
                        if (internal) return engineSftpFiles.readProject(project, resolvedPath);
                        return readSftpFile(datasourceId, resolvedPath, retryCount, retryBackoffMs, retryBackoffMultiplier, actualRetryCount);
                    };
                    if (sftpFileCache == null) return read.call();
                    SftpFileCache.LoadResult cachedLoad = sftpFileCache.load(cacheKey, cacheSeconds, read);
                    runtimeCacheHit.set(cachedLoad.cacheHit() || cachedLoad.shared());
                    return cachedLoad.content();
                };
                if (options.getInvocationCache() != null) {
                    boolean hadExecutionResult = options.getInvocationCache().hasSftpFile(executionKey);
                    byte[] executionContent = options.getInvocationCache().resolveSftpFile(executionKey, loader);
                    executionCacheHit.set(hadExecutionResult);
                    loaded = new SftpFileCache.LoadResult(executionContent, false, hadExecutionResult);
                } else {
                    loaded = new SftpFileCache.LoadResult(loader.call(), false, false);
                }
            }
            byte[] content = loaded.content();
            boolean sameExecutionHit = executionCacheHit.get() || loaded.shared();
            boolean cacheHit = loaded.cacheHit() || runtimeCacheHit.get();
            String cacheState = sameExecutionHit ? "EXECUTION_HIT"
                    : cacheSeconds <= 0 ? "DISABLED" : cacheHit ? "HIT" : "MISS";
            String dataOrigin = sameExecutionHit ? "EXECUTION_CACHE"
                    : cacheHit ? "CACHE" : uploadEnabled ? "UPLOADED_REALTIME" : "REALTIME";
            if (sftpFileCache != null && cacheSeconds > 0 && !remotePath.equals(normalizedPath)) {
                sftpFileCache.put(sftpFileCache.key(cacheNamespace, remotePath), content, cacheSeconds);
            }
            if (sftpFileCache != null && cacheSeconds > 0 && sameExecutionHit) {
                sftpFileCache.put(sftpFileCache.key(cacheNamespace, normalizedPath), content, cacheSeconds);
            }
            options.recordSourceState("VARIABLE", variable.getId(), "CACHE_CONFIGURED", cacheSeconds > 0 ? "TRUE" : "FALSE");
            options.recordSourceState("VARIABLE", variable.getId(), "CACHE_STATE", cacheState);
            options.recordSourceState("VARIABLE", variable.getId(), "DATA_ORIGIN", dataOrigin);
            options.recordSourceState("VARIABLE", variable.getId(), "UPLOAD_ENABLED", uploadEnabled ? "TRUE" : "FALSE");
            if (uploadedBytes.get() > 0) options.recordSourceState("VARIABLE", variable.getId(), "UPLOADED_BYTES", uploadedBytes.get());
            options.recordSourceState("VARIABLE", variable.getId(), "RETRY_COUNT", actualRetryCount.get());
            options.recordSourceState("VARIABLE", variable.getId(), "RETRIED", actualRetryCount.get() > 0 ? "TRUE" : "FALSE");
            Object value = switch (outputFormat) {
                case "BASE64" -> Base64.getEncoder().encodeToString(content);
                case "JSON" -> JSON.parse(new String(content, Charset.forName(stringValue(config.get("charset"),
                        datasource == null ? "UTF-8" : datasource.getFileNameEncoding()))));
                case "TEXT" -> new String(content, Charset.forName(stringValue(config.get("charset"),
                        datasource == null ? "UTF-8" : datasource.getFileNameEncoding())));
                default -> throw new IllegalArgumentException("SFTP输出格式仅支持 TEXT、BASE64 或 JSON");
            };
            options.recordSourceState("VARIABLE", variable.getId(), "OUTCOME", "SUCCESS");
            options.recordSourceState("VARIABLE", variable.getId(), "FILE_SIZE", content.length);
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("status", "SUCCESS");
            response.put("size", content.length);
            response.put("contentType", contentTypeForPath(normalizedPath));
            response.put("outputFormat", outputFormat);
            response.put("cacheConfigured", cacheSeconds > 0);
            response.put("cacheStatus", cacheState);
            response.put("dataOrigin", dataOrigin);
            response.put("uploadEnabled", uploadEnabled);
            if (uploadedBytes.get() > 0) response.put("uploadedBytes", uploadedBytes.get());
            response.put("retryCount", actualRetryCount.get());
            completeRuntimeTrace(runtimeTrace, true, null, System.currentTimeMillis() - start);
            logVariableSource("SFTP", "SFTP_VARIABLE_READ", variable, datasourceId, request,
                    response, null, System.currentTimeMillis() - start, runtimeTrace);
            return value;
        } catch (Exception e) {
            completeRuntimeTrace(runtimeTrace, false, e.getMessage(), System.currentTimeMillis() - start);
            Map<String, Object> failureResponse = new LinkedHashMap<>();
            failureResponse.put("status", "FAILED");
            failureResponse.put("phase", uploadEnabled ? "UPLOAD_AND_READ" : "READ");
            if (options.isExplainTestValue()) {
                for (Throwable cause = e; cause != null; cause = cause.getCause()) {
                    if (cause instanceof java.nio.file.NoSuchFileException
                            || cause instanceof com.jcraft.jsch.SftpException missing && missing.id == com.jcraft.jsch.ChannelSftp.SSH_FX_NO_SUCH_FILE) {
                        options.recordSourceState("VARIABLE", variable.getId(), "FILE_STATE", "NOT_FOUND");
                        break;
                    }
                }
            }
            failureResponse.put("errorType", e.getClass().getSimpleName());
            logVariableSource("SFTP", "SFTP_VARIABLE_READ", variable, datasourceId, request,
                    failureResponse, e.getMessage(), System.currentTimeMillis() - start, runtimeTrace);
            throw e;
        }
    }

    private String stringValue(Object value, String fallback) {
        String text = stringValue(value);
        return hasText(text) ? text : fallback;
    }

    private byte[] readSftpFile(Long datasourceId, String path, int retryCount, long backoffMs,
                                double backoffMultiplier, AtomicInteger actualRetryCount) throws Exception {
        SftpConnectPools.ReadResult read = sftpConnectPools.readFileWithRetry(datasourceId, path,
                retryCount, backoffMs, backoffMultiplier);
        actualRetryCount.set(read.retryCount());
        return read.content();
    }

    private int intConfig(Object value, int fallback, int min, int max) {
        if (value == null) return fallback;
        try {
            int parsed = Integer.parseInt(String.valueOf(value));
            return Math.max(min, Math.min(max, parsed));
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private long longConfig(Object value, long fallback, long min, long max) {
        if (value == null) return fallback;
        try {
            long parsed = Long.parseLong(String.valueOf(value));
            return Math.max(min, Math.min(max, parsed));
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private double doubleConfig(Object value, double fallback, double min, double max) {
        if (value == null) return fallback;
        try {
            double parsed = Double.parseDouble(String.valueOf(value));
            return Double.isFinite(parsed) ? Math.max(min, Math.min(max, parsed)) : fallback;
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private String contentTypeForPath(String path) {
        String value = path == null ? "" : path.toLowerCase(java.util.Locale.ROOT);
        if (value.endsWith(".pdf")) return "application/pdf";
        if (value.endsWith(".json")) return "application/json";
        if (value.endsWith(".png")) return "image/png";
        if (value.endsWith(".jpg") || value.endsWith(".jpeg")) return "image/jpeg";
        return "application/octet-stream";
    }

    RuleDbDatasource authorizedDatabase(Long datasourceId, VariableResolveOptions options) {
        RuleDbDatasource datasource = loadDbDatasource(datasourceId);
        var caller = options.getProjectAuthContext();
        if (caller != null && caller.isInstitutionAccess()
                && (datasource == null || !caller.allowsDependency(datasource.getScope(), datasource.getProjectId())))
            throw new IllegalArgumentException("数据库数据源不可用");
        return datasource;
    }

    private RuleDbDatasource loadDbDatasource(Long datasourceId) {
        if (dbDatasourceService == null || datasourceId == null) {
            return null;
        }
        try {
            return dbDatasourceService.getById(datasourceId);
        } catch (Exception ignored) {
            return null;
        }
    }

    private Map<String, Object> buildDbLogRequest(RuleDbDatasource datasource, RuleVariable variable,
            Map<String, Object> config, String sql, List<Object> queryParams, int maxRows, LocalDateTime startTime) {
        Map<String, Object> request = new LinkedHashMap<>();
        Long configuredDatasourceId = longValue(
                config.get("dbDatasourceId"));
        if (configuredDatasourceId == null) {
            configuredDatasourceId = longValue(config.get("datasourceId"));
        }
        request.put("connectionMode", datasource == null ? null : datasource.getConnectionMode());
        request.put("dbType", datasource == null ? null : datasource.getDbType());
        request.put("datasourceId", datasource == null
                ? configuredDatasourceId : datasource.getId());
        request.put("datasourceCode", datasource == null ? null : datasource.getDatasourceCode());
        request.put("datasourceName", datasource == null ? null : datasource.getDatasourceName());
        request.put("targetVariable", variable == null ? null : resolveScriptName(variable));
        request.put("queryStatus", "RUNNING");
        request.put("startTime", startTime == null ? null : startTime.toString());
        request.put("sql", sql);
        request.put("params", queryParams);
        request.put("paramFields", buildDbParamFields(config.get("params"), queryParams));
        request.put("maxRows", maxRows);
        return request;
    }

    private void updateDatabaseTrace(RuntimeTraceService.ModuleTrace runtimeTrace, String sql,
                                     List<Object> queryParams, DatabaseQueryOptions options,
                                     String resultPath, int rowCount, Object extracted,
                                     String errorMessage) {
        if (runtimeTraceService == null || runtimeTrace == null) return;
        Map<String, Object> query = new LinkedHashMap<>();
        query.put("sql", sql);
        query.put("params", queryParams);
        query.put("maxRows", options.maxRows());
        query.put("maxContentBytes", options.maxContentBytes());
        query.put("queryTimeoutSeconds", options.queryTimeoutSeconds());
        query.put("resultPath", resultPath);
        query.put("rowCount", rowCount);
        query.put("extractedValue", extracted);
        if (errorMessage != null) query.put("errorMessage", errorMessage);
        runtimeTraceService.updateModuleDetails(runtimeTrace, Map.of("databaseQuery", query));
    }

    private Map<String, Object> buildDbLogResponse(String status, List<Map<String, Object>> rows, String resultPath,
            Object extracted, LocalDateTime startTime, String errorMessage) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("queryStatus", status);
        response.put("startTime", startTime == null ? null : startTime.toString());
        response.put("endTime", LocalDateTime.now().toString());
        response.put("rowCount", rows == null ? 0 : rows.size());
        response.put("rows", rows);
        response.put("resultPath", resultPath);
        response.put("extractedValue", extracted);
        if (errorMessage != null) {
            response.put("errorMessage", errorMessage);
        }
        return response;
    }

    private List<Map<String, Object>> buildDbParamFields(Object configParams, List<Object> queryParams) {
        List<Map<String, Object>> result = new ArrayList<>();
        List<Object> rawParams = new ArrayList<>();
        if (configParams instanceof Iterable) {
            for (Object value : (Iterable<?>) configParams) {
                rawParams.add(value);
            }
        } else if (configParams != null && configParams.getClass().isArray()) {
            int length = Array.getLength(configParams);
            for (int i = 0; i < length; i++) {
                rawParams.add(Array.get(configParams, i));
            }
        }
        int size = Math.max(rawParams.size(), queryParams == null ? 0 : queryParams.size());
        for (int i = 0; i < size; i++) {
            Object raw = i < rawParams.size() ? rawParams.get(i) : null;
            Object value = queryParams != null && i < queryParams.size() ? queryParams.get(i) : null;
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("index", i + 1);
            item.put("field", dbParamFieldName(raw));
            item.put("expression", raw);
            item.put("value", value);
            result.add(item);
        }
        return result;
    }

    private String dbParamFieldName(Object raw) {
        if (raw == null) {
            return null;
        }
        String text = String.valueOf(raw).trim();
        if (text.startsWith("$.")) {
            return text.substring(2);
        }
        if (text.startsWith("${") && text.endsWith("}")) {
            return text.substring(2, text.length() - 1);
        }
        return text;
    }

    private Object resolveListVariable(RuleVariable variable, Map<String, Object> config, Map<String, Object> params,
                                       VariableResolveOptions options) {
        rejectLegacyListConfig(config);
        List<Long> listIds = buildLongList(config.get("listIds"));
        if (listIds.isEmpty()) throw new IllegalArgumentException("名单变量缺少 listIds");
        List<Object> queryValues = resolveListQueryOperands(
                config.get("queryOperands"), variable.getProjectId(), params, options);
        if (queryValues.isEmpty()) throw new IllegalArgumentException("名单变量缺少 queryOperands");
        String combinationMode = stringValue(config.get("combinationMode"));
        if (!hasText(combinationMode)) throw new IllegalArgumentException("名单变量缺少 combinationMode");
        List<String> itemTypes = buildStringList(config.get("itemTypes"));
        String matchMode = stringValue(config.get("matchMode"));
        if (!hasText(matchMode)) {
            matchMode = "IN_LIST";
        }
        String returnMode = stringValue(config.get("returnMode"));
        if (!"BOOLEAN".equals(returnMode) && !"NUMBER".equals(returnMode)) {
            throw new IllegalArgumentException("名单变量 returnMode 仅支持 BOOLEAN 或 NUMBER");
        }
        long start = System.currentTimeMillis();
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("listIds", listIds);
        request.put("queryValues", queryValues);
        request.put("queryOperands", listQueryOperandMetadata(config.get("queryOperands")));
        request.put("combinationMode", combinationMode);
        request.put("itemTypes", itemTypes);
        request.put("matchMode", matchMode);
        if (options != null && options.getListMatchTime() != null) {
            request.put("matchTime", options.getListMatchTime());
        }
        RuntimeTraceService.ModuleTrace runtimeTrace = startRuntimeTrace(
                "LIST", variable.getProjectId(), listIds.get(0), resolveScriptName(variable));
        if (runtimeTraceService != null) {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("input", request);
            runtimeTraceService.updateModuleDetails(runtimeTrace, details);
        }
        ListMatchMatrix matrix = listMatchMatrix == null ? new ListMatchMatrix(ruleListService) : listMatchMatrix;
        boolean hit;
        ListMatchMatrix.MatchResult matchResult;
        try {
            matchResult = matrix.matchDetailed(listIds, queryValues, combinationMode, matchMode, itemTypes,
                    options == null ? null : options.getListMatchTime());
            hit = matchResult.hit();
            options.recordSourceState("VARIABLE", variable.getId(), "OUTCOME", "SUCCESS");
            options.recordSourceState("VARIABLE", variable.getId(), "MATCH_STATE", hit ? "HIT" : "MISS");
            completeRuntimeTrace(runtimeTrace, true, null, System.currentTimeMillis() - start);
        } catch (RuntimeException e) {
            if (runtimeTraceService != null) {
                runtimeTraceService.updateModuleDetails(runtimeTrace,
                        Map.of("output", Map.of("hit", false, "error", String.valueOf(e.getMessage()))));
            }
            completeRuntimeTrace(runtimeTrace, false, e.getMessage(), System.currentTimeMillis() - start);
            logVariableSource("LIST", "LIST_VARIABLE_MATCH", variable, listIds.get(0), request,
                    null, e.getMessage(), System.currentTimeMillis() - start, runtimeTrace);
            throw e;
        }
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("hit", hit);
        response.put("matchMatrix", matchResult.matrix());
        if (runtimeTraceService != null) {
            runtimeTraceService.updateModuleDetails(runtimeTrace, Map.of("output", response));
        }
        logVariableSource("LIST", "LIST_VARIABLE_MATCH", variable, listIds.get(0), request,
                response, null, System.currentTimeMillis() - start, runtimeTrace);
        if ("BOOLEAN".equals(returnMode)) {
            return hit;
        }
        return hit ? 1 : 0;
    }

    private void logVariableSource(String moduleType, String actionType, RuleVariable variable, Long targetId,
                                   Object requestBody, Object responseBody, String errorMessage, long costTimeMs,
                                   RuntimeTraceService.ModuleTrace runtimeTrace) {
        if (runtimeCallLogService == null || variable == null) {
            return;
        }
        RuleRuntimeCallLog log = new RuleRuntimeCallLog();
        applyRuntimeTrace(log, runtimeTrace);
        log.setModuleType(moduleType);
        log.setActionType(actionType);
        log.setProjectId(variable.getProjectId());
        log.setTargetRefId(targetId);
        log.setTargetCode(resolveScriptName(variable));
        log.setTargetName(variable.getVarLabel());
        if ("SFTP".equals(moduleType)) {
            log.setDatasourceId(targetId);
            Map<String, Object> request = requestBody instanceof Map<?, ?> raw
                    ? parseNestedMap(raw) : Collections.emptyMap();
            if (Boolean.TRUE.equals(request.get("engineSftp"))) log.setProjectId(longValue(request.get("projectId")));
            Object path = request.get("remotePath");
            RuleSftpDatasource datasource = null;
            try { datasource = sftpConnectPools == null || targetId == null ? null : sftpConnectPools.cachedDatasource(targetId); }
            catch (RuntimeException ignored) { }
            if (datasource != null) {
                log.setRequestUrl("sftp://" + datasource.getHost() + ":" + datasource.getPort()
                        + (path == null || String.valueOf(path).startsWith("/") ? String.valueOf(path == null ? "" : path)
                        : "/" + path));
            }
        }
        log.setSuccess(errorMessage == null ? 1 : 0);
        log.setRequestMethod(resolveRuntimeLogMethod(moduleType));
        log.setResponseStatus(errorMessage == null ? 200 : 500);
        log.setRequestBody(runtimeCallLogService.toJson(requestBody));
        log.setResponseBody(runtimeCallLogService.toJson(responseBody));
        log.setErrorMessage(errorMessage);
        log.setCostTimeMs(costTimeMs);
        runtimeCallLogService.safeSave(log);
    }

    private void logModelExecution(RuleModel model, Object requestBody, Object responseBody,
                                   String errorMessage, long costTimeMs,
                                   RuntimeTraceService.ModuleTrace runtimeTrace,
                                   String failureStatus) {
        if (runtimeCallLogService == null || model == null) {
            return;
        }
        RuleRuntimeCallLog log = new RuleRuntimeCallLog();
        applyRuntimeTrace(log, runtimeTrace);
        log.setModuleType("MODEL");
        log.setActionType("MODEL_EXECUTE");
        log.setProjectId(model.getProjectId());
        log.setTargetRefId(model.getId());
        log.setTargetCode(model.getModelCode());
        log.setTargetName(model.getModelName());
        Map<?, ?> result = responseBody instanceof Map<?, ?> map ? map : Collections.emptyMap();
        Object version = result.get("version");
        log.setModelVersion(version instanceof Number
                ? ((Number) version).intValue() : model.getCurrentVersion());
        log.setModelDigest(stringValue(result.get("modelDigest"), model.getModelDigest()));
        log.setModelFormat(model.getModelFormat());
        boolean python = com.hengshucredit.rule.server.model.ModelFileFormat.PYTHON.equals(model.getModelFormat());
        if (requestBody instanceof BoundModelInputs bound && bound.pythonTrace() != null && bound.pythonTrace().enabled()) {
            log.setTraceSteps(runtimeCallLogService.toJson(bound.pythonTrace().steps()));
        }
        if (python && model.getModelConfig() != null) {
            var config = JSON.parseObject(model.getModelConfig());
            log.setModelExecutionDigest(config.getString("executionDigest"));
            log.setModelEnvDigest(config.getString("envDigest"));
        }
        log.setConfigurationDigest(stringValue(result.get("configurationDigest"),
                modelConfigurationDigest(model)));
        log.setConfiguredProvider(stringValue(result.get("configuredProvider")));
        log.setEffectiveProvider(stringValue(result.get("effectiveProvider")));
        log.setExecutionStatus(stringValue(result.get("executionStatus"),
                failureStatus == null ? (errorMessage == null ? "SUCCESS" : "ERROR") : failureStatus));
        log.setSuccess(errorMessage == null ? 1 : 0);
        log.setRequestMethod("EXECUTE");
        log.setResponseStatus(errorMessage == null ? 200 : 500);
        log.setRequestBody(runtimeCallLogService.toJson(python ? Map.of("fieldCount", requestBody instanceof Map<?,?> fields ? fields.size() : 0) : requestBody));
        log.setResponseBody(runtimeCallLogService.toJson(python ? Map.of("outputCount", result.get("outputs") instanceof Map<?,?> outputs ? outputs.size() : 0) : responseBody));
        log.setErrorMessage(errorMessage);
        log.setCostTimeMs(costTimeMs);
        runtimeCallLogService.safeSave(log);
    }

    private String modelConfigurationDigest(RuleModel model) {
        return model == null || model.getModelConfig() == null
                ? null : com.hengshucredit.rule.server.artifact.Sha256Digests.text(model.getModelConfig());
    }

    private RuntimeTraceService.ModuleTrace startRuntimeTrace(String moduleType, Long projectId,
                                                               Long resourceId, String resourceCode) {
        return runtimeTraceService == null ? null
                : runtimeTraceService.startModule(moduleType, projectId, resourceId, resourceCode);
    }

    private void completeRuntimeTrace(RuntimeTraceService.ModuleTrace runtimeTrace, boolean success,
                                      String errorMessage, long durationMs) {
        if (runtimeTraceService != null) {
            runtimeTraceService.completeModule(runtimeTrace, success, errorMessage, durationMs);
        }
    }

    private void updateRuntimeTrace(RuntimeTraceService.ModuleTrace runtimeTrace,
                                    RuleModel model, Map<String, Object> result) {
        if (runtimeTraceService == null || runtimeTrace == null) return;
        Map<String, Object> details = new LinkedHashMap<>();
        Object version = result == null ? null : result.get("version");
        details.put("modelVersion", version == null ? model == null ? null : model.getCurrentVersion() : version);
        if (result != null) {
            for (String key : List.of("modelDigest", "configurationDigest", "executionDigest", "envDigest", "configuredProvider",
                    "effectiveProvider", "executionStatus")) {
                if (result.containsKey(key)) details.put(key, result.get(key));
            }
            Object outputs = result.get("outputs");
            if (outputs instanceof Map<?, ?> map) {
                if (model != null && com.hengshucredit.rule.server.model.ModelFileFormat.PYTHON.equals(model.getModelFormat())) details.put("outputCount",map.size());
                else details.put("outputKeys", map.keySet().stream().map(String::valueOf).toList());
            }
        }
        runtimeTraceService.updateModuleDetails(runtimeTrace, details);
    }

    private void applyRuntimeTrace(RuleRuntimeCallLog log, RuntimeTraceService.ModuleTrace runtimeTrace) {
        if (log == null || runtimeTrace == null) {
            return;
        }
        log.setTraceId(runtimeTrace.getTraceId());
        log.setRuleTraceId(runtimeTrace.getRuleTraceId());
        Object rootTraceId = com.hengshucredit.rule.core.engine.RuntimeContextBridge.currentContext()
                .rootRule().get("traceId");
        if (rootTraceId != null) log.setRootTraceId(String.valueOf(rootTraceId));
    }

    private String resolveRuntimeLogMethod(String moduleType) {
        if ("DATABASE".equals(moduleType)) {
            return "SQL";
        }
        if ("LIST".equals(moduleType)) {
            return "MATCH";
        }
        if ("SFTP".equals(moduleType)) {
            return "SFTP";
        }
        return "HTTP";
    }

    private List<Object> resolveListQueryOperands(Object source, Long projectId, Map<String, Object> params,
                                                 VariableResolveOptions options) {
        List<Object> result = new ArrayList<>();
        if (!(source instanceof Iterable)) return result;
        Map<String, Object> referenceValues;
        if (options != null && options.getDerivedReferencePaths() != null) {
            referenceValues = new LinkedHashMap<>();
            options.getDerivedReferencePaths().forEach((key, path) -> referenceValues.put(key,
                    com.hengshucredit.rule.server.derived.HistoryFieldValues.read(params, path)));
        } else {
            referenceValues = referenceValues(projectId, params);
        }
        OperandValueResolver.FunctionInvoker functions = (id, code, args) -> {
            if (id == null || options == null || options.getDerivedFunctions() == null) {
                return invokeOperandFunction(id, code, args);
            }
            RuleFunction function = options.getDerivedFunctions().get(id);
            if (function == null) throw new IllegalArgumentException("名单引用函数不在执行快照中: " + id);
            return ruleFunctionService.invokeSnapshot(function, args);
        };
        for (Object value : (Iterable<?>) source) {
            JSONObject operand = value instanceof JSONObject
                    ? (JSONObject) value
                    : JSON.parseObject(JSON.toJSONString(value));
            result.add(OperandValueResolver.resolve(operand, params,
                    referenceValues, functions));
        }
        return result;
    }

    /** 与 queryValues 保持一一对应，只记录展示字段，不复制函数参数、常量默认值或来源配置。 */
    static List<Map<String, Object>> listQueryOperandMetadata(Object source) {
        List<Map<String, Object>> result = new ArrayList<>();
        if (!(source instanceof Iterable<?> operands)) return result;
        for (Object value : operands) {
            JSONObject operand = value instanceof JSONObject json ? json : JSON.parseObject(JSON.toJSONString(value));
            Map<String, Object> metadata = new LinkedHashMap<>();
            if (operand != null) {
                metadata.put("kind", operand.getString("kind"));
                if (!"LITERAL".equals(operand.getString("kind"))) {
                    for (String key : List.of("refType", "refId", "label", "code", "valueType", "functionId", "functionCode",
                            "versionMode", "versionId", "version", "displayVersion", "versionSource", "relativePath")) {
                        if (operand.get(key) != null) metadata.put(key, key.endsWith("Id")
                                ? operand.getString(key) : operand.get(key));
                    }
                    if ((operand.getString("code") == null || operand.getString("code").isBlank())
                            && "PATH".equals(operand.getString("kind"))) {
                        metadata.put("code", operand.getString("value"));
                    }
                }
            }
            result.add(metadata);
        }
        return result;
    }

    private Map<String, Object> referenceValues(Long projectId, Map<String, Object> values) {
        if (variableService == null) return Collections.emptyMap();
        return OperandValueResolver.buildReferenceValues(
                variableService.buildRefScriptNameMap(projectId), values,
                variableService.buildRefConstantValueMap(projectId));
    }

    private Object invokeOperandFunction(Long functionId, String functionCode, List<Object> args) {
        return ruleFunctionService == null
                ? BuiltinFunctionInvoker.invoke(functionCode, args)
                : ruleFunctionService.invoke(functionId, args);
    }

    private List<Long> buildLongList(Object source) {
        List<Long> result = new ArrayList<>();
        if (!(source instanceof Iterable)) return result;
        for (Object value : (Iterable<?>) source) {
            Long parsed = longValue(value);
            if (parsed == null) throw new IllegalArgumentException("名单ID必须是整数: " + value);
            result.add(parsed);
        }
        return result;
    }

    private void rejectLegacyListConfig(Map<String, Object> config) {
        String[] legacyKeys = {"listId", "listLibraryId", "queryField", "queryPath", "field",
                "itemType", "operator", "hitValue", "missValue"};
        for (String key : legacyKeys) {
            if (config.containsKey(key)) {
                throw new IllegalArgumentException("名单变量不再支持旧配置字段: " + key);
            }
        }
    }

    private boolean applyExceptionStrategy(RuleVariable variable, Map<String, Object> config, String scriptName,
                                           Map<String, Object> resolvedParams, Exception e,
                                           boolean continueForStatus) {
        String strategy = stringValue(config.get("exceptionStrategy"));
        if (!hasText(strategy)) strategy = apiExceptionStrategy(e);
        if (!hasText(strategy)) {
            strategy = "ERROR";
        }
        if ("SKIP".equals(strategy) || "IGNORE".equals(strategy)) {
            return false;
        }
        if ("BREAK".equals(strategy)) {
            throw new RuleTerminationSignal();
        }
        if ("WAIT".equals(strategy)) {
            throw new ExternalApiWaitingException("外数异常已按 WAIT 策略暂停订单，请使用 root trace 查询或恢复", e);
        }
        if ("RETURN_DEFAULT".equals(strategy)) {
            Object fallback = config.containsKey("fallbackValue")
                    ? parseConfiguredValue(config.get("fallbackValue"), resolvedParams)
                    : parseDefaultValue(variable);
            resolvedParams.put(scriptName, fallback);
            return true;
        }
        if (continueForStatus) {
            resolvedParams.put(scriptName, parseDefaultValue(variable));
            return false;
        }
        throw new IllegalStateException("变量[" + variable.getVarCode() + "]外部取数失败：" + e.getMessage(), e);
    }

    private String apiExceptionStrategy(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof ExternalApiInvokeService.ApiInvokeException api) {
                return api.getExceptionStrategy();
            }
            current = current.getCause();
        }
        return null;
    }

    private void recordApiState(RuleVariable variable, Map<String, Object> response,
                                VariableResolveOptions options) {
        if (variable == null || response == null || options == null) return;
        boolean success = !response.containsKey("success") || booleanValue(response.get("success"));
        boolean fallback = booleanValue(response.get("fallback"));
        String sourceOutcome = stringValue(response.get("sourceOutcome"));
        options.recordSourceState("VARIABLE", variable.getId(), "OUTCOME",
                hasText(sourceOutcome) ? sourceOutcome : (success ? "SUCCESS" : "ERROR"));
        options.recordSourceState("VARIABLE", variable.getId(), "FALLBACK_USED", fallback ? "TRUE" : "FALSE");
        Object configured = response.get("cacheConfigured");
        if (configured != null) {
            options.recordSourceState("VARIABLE", variable.getId(), "CACHE_CONFIGURED",
                    booleanValue(configured) ? "TRUE" : "FALSE");
        }
        String cacheStatus = stringValue(response.get("cacheStatus"));
        if ("HIT".equals(cacheStatus) || "STALE".equals(cacheStatus)) {
            options.recordSourceState("VARIABLE", variable.getId(), "CACHE_STATE", "HIT");
        } else if ("MISS".equals(cacheStatus)) {
            options.recordSourceState("VARIABLE", variable.getId(), "CACHE_STATE", "MISS");
        } else if ("CACHE_KEY_INCOMPLETE".equals(cacheStatus) || "UNAVAILABLE".equals(cacheStatus)) {
            options.recordSourceState("VARIABLE", variable.getId(), "CACHE_STATE", "UNAVAILABLE");
        }
        String origin = stringValue(response.get("dataOrigin"));
        if (hasText(origin)) {
            options.recordSourceState("VARIABLE", variable.getId(), "DATA_ORIGIN", origin);
        }
    }

    private void recordApiFailureState(RuleVariable variable, Throwable error,
                                       VariableResolveOptions options) {
        Throwable current = error;
        while (current != null && !(current instanceof ExternalApiInvokeService.ApiInvokeException)) {
            current = current.getCause();
        }
        if (!(current instanceof ExternalApiInvokeService.ApiInvokeException)) return;
        ExternalApiInvokeService.ApiInvokeException apiError =
                (ExternalApiInvokeService.ApiInvokeException) current;
        options.recordSourceState("VARIABLE", variable.getId(), "CACHE_CONFIGURED",
                apiError.isCacheConfigured() ? "TRUE" : "FALSE");
        String cacheStatus = apiError.getCacheStatus();
        if ("MISS".equals(cacheStatus)) {
            options.recordSourceState("VARIABLE", variable.getId(), "CACHE_STATE", "MISS");
        } else if ("CACHE_KEY_INCOMPLETE".equals(cacheStatus) || "UNAVAILABLE".equals(cacheStatus)) {
            options.recordSourceState("VARIABLE", variable.getId(), "CACHE_STATE", "UNAVAILABLE");
        }
    }

    private boolean isTimeout(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof SocketTimeoutException || current instanceof TimeoutException
                    || current.getClass().getSimpleName().toLowerCase().contains("timeout")) {
                return true;
            }
            String message = current.getMessage();
            if (message != null && (message.toLowerCase().contains("timeout") || message.contains("超时"))) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private List<Object> buildParamList(Object configParams, Map<String, Object> params) {
        List<Object> result = new ArrayList<>();
        if (configParams instanceof Iterable) {
            for (Object value : (Iterable<?>) configParams) {
                result.add(parseConfiguredValue(value, params));
            }
            return result;
        }
        if (configParams != null && configParams.getClass().isArray()) {
            int length = Array.getLength(configParams);
            for (int i = 0; i < length; i++) {
                result.add(parseConfiguredValue(Array.get(configParams, i), params));
            }
        }
        return result;
    }

    private Map<String, String> variableReferencePaths(List<RuleVariable> variables) {
        Map<String, String> paths = new LinkedHashMap<>();
        for (RuleVariable variable : variables) {
            if (variable.getId() != null && (variable.getStatus() == null || variable.getStatus() == 1)) {
                paths.put(("CONSTANT".equals(variable.getVarSource()) ? "CONSTANT:" : "VARIABLE:")
                        + variable.getId(), resolveScriptName(variable));
            }
        }
        return Collections.unmodifiableMap(paths);
    }

    private Map<String, String> sourceReferencePaths(RuleVariable variable, VariableResolveOptions options) {
        Map<String, String> paths = options == null ? null : options.getDerivedReferencePaths();
        if (paths == null && options != null) paths = options.getVariableReferencePaths();
        return paths != null ? paths : variableService.buildRefScriptNameMap(variable.getProjectId());
    }

    private String dbReferencePath(RuleVariable variable, Map<?, ?> operand, VariableResolveOptions options) {
        return SqlParameterValues.referencePath(operand, sourceReferencePaths(variable, options));
    }

    private List<Object> buildDbParamList(RuleVariable variable, Object configured, Map<String, Object> values,
                                         VariableResolveOptions options) {
        Map<String, String> paths = options.getDerivedReferencePaths();
        if (paths == null) paths = options.getVariableReferencePaths();
        if (paths == null && variableService != null) paths = variableService.buildRefScriptNameMap(variable.getProjectId());
        Map<String, Object> constants = options.getRuntimeSnapshot() != null || variableService == null
                ? Map.of() : variableService.buildRefConstantValueMap(variable.getProjectId());
        return SqlParameterValues.resolve(configured, values, paths, constants);
    }

    private List<Object> alignQueryParamsWithSql(String sql, List<Object> queryParams) {
        int placeholderCount = countJdbcPlaceholders(sql);
        if (placeholderCount < 0 || queryParams == null || queryParams.size() <= placeholderCount) {
            return queryParams;
        }
        return new ArrayList<>(queryParams.subList(0, placeholderCount));
    }

    private int countJdbcPlaceholders(String sql) {
        return hasText(sql) ? SqlQuerySupport.analyze(sql).placeholderCount() : -1;
    }

    private List<String> buildStringList(Object configValue) {
        List<String> result = new ArrayList<>();
        if (configValue instanceof Iterable) {
            for (Object value : (Iterable<?>) configValue) {
                if (value != null && hasText(String.valueOf(value))) {
                    result.add(String.valueOf(value));
                }
            }
            return result;
        }
        if (configValue != null && configValue.getClass().isArray()) {
            int length = Array.getLength(configValue);
            for (int i = 0; i < length; i++) {
                Object value = Array.get(configValue, i);
                if (value != null && hasText(String.valueOf(value))) {
                    result.add(String.valueOf(value));
                }
            }
            return result;
        }
        if (configValue != null && hasText(String.valueOf(configValue))) {
            String[] parts = String.valueOf(configValue).split(",");
            for (String part : parts) {
                if (hasText(part)) {
                    result.add(part.trim());
                }
            }
        }
        return result;
    }

    private Object defaultDbValue(List<Map<String, Object>> rows, int maxRows) {
        if (rows == null || rows.isEmpty()) {
            return null;
        }
        Map<String, Object> first = rows.get(0);
        if (first == null || first.isEmpty()) {
            return null;
        }
        if (rows.size() == 1 && first.size() == 1) {
            return first.values().iterator().next();
        }
        if (rows.size() == 1) return first;
        return rows;
    }

    private Object parseConfiguredValue(Object value, Map<String, Object> params) {
        if (value instanceof String) {
            String text = (String) value;
            if (text.startsWith("$.")) {
                return readPath(params, text.substring(2));
            }
            if (text.contains("${")) {
                return resolveTemplate(text, params);
            }
            String path = trimToNull(text);
            if (isReferencePathText(path) && containsPath(params, path)) {
                return readPath(params, path);
            }
            return parseJsonOrRaw(text);
        }
        if (value instanceof Map) {
            Map<String, Object> map = parseNestedMap(value);
            Map<String, Object> resolved = new LinkedHashMap<>();
            for (Map.Entry<String, Object> entry : map.entrySet()) {
                resolved.put(entry.getKey(), parseConfiguredValue(entry.getValue(), params));
            }
            return resolved;
        }
        return value;
    }

    private Object parseDefaultValue(RuleVariable variable) {
        String defaultValue = variable.getDefaultValue();
        if ("CONSTANT".equals(variable.getVarSource())) {
            return ConstantValueCodec.toRuntimeValue(variable.getVarType(), defaultValue);
        }
        if (!hasText(defaultValue)) {
            return null;
        }
        String type = variable.getVarType();
        try {
            if ("INTEGER".equals(type)) {
                return Integer.valueOf(defaultValue);
            }
            if ("NUMBER".equals(type) || "DOUBLE".equals(type) || "DECIMAL".equals(type)) {
                return Double.valueOf(defaultValue);
            }
            if ("BOOLEAN".equals(type)) {
                return Boolean.valueOf(defaultValue);
            }
            return parseJsonOrRaw(defaultValue);
        } catch (Exception ignored) {
            return defaultValue;
        }
    }

    private void prepareProtectedFields(List<RuleVariable> variables, Map<String, Object> resolvedParams) {
        if (variables == null || resolvedParams == null) {
            return;
        }
        for (RuleVariable variable : variables) {
            if (variable != null && "ENGINE".equals(variable.getVarSource())) {
                String path = resolveScriptName(variable);
                resolvedParams.put(path, RuntimeContextBridge.currentContext().engineFields().get(variable.getVarCode()));
            }
            if (variable != null && "CONSTANT".equals(variable.getVarSource())) {
                String scriptName = resolveScriptName(variable);
                if (scriptName != null) {
                    resolvedParams.remove(scriptName);
                }
            }
        }
    }

    private void applyConstantValues(List<RuleVariable> variables, Map<String, Object> resolvedParams) {
        if (variables == null || resolvedParams == null) {
            return;
        }
        for (RuleVariable variable : variables) {
            if (variable == null || !"CONSTANT".equals(variable.getVarSource())) {
                continue;
            }
            String scriptName = resolveScriptName(variable);
            if (scriptName == null) {
                continue;
            }
            Object value = MissingValueSemantics.normalize(parseDefaultValue(variable));
            resolvedParams.put(scriptName, value);
            RuntimeContextBridge.registerConstant(scriptName, value);
        }
    }

    private String resolveScriptName(RuleVariable variable) {
        String scriptName = trimToNull(variable.getScriptName());
        return scriptName != null ? scriptName : trimToNull(variable.getVarCode());
    }

    private Map<String, Object> parseJsonMap(String text) {
        if (!hasText(text)) {
            return new LinkedHashMap<>();
        }
        Object parsed = JSON.parse(text);
        return parseNestedMap(parsed);
    }

    private Map<String, Object> parseNestedMap(Object value) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (value instanceof Map) {
            Map<?, ?> map = (Map<?, ?>) value;
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                result.put(String.valueOf(entry.getKey()), entry.getValue());
            }
        }
        return result;
    }

    private Object parseJsonOrRaw(String text) {
        if (!hasText(text)) {
            return text;
        }
        try {
            return JSON.parse(text);
        } catch (Exception e) {
            return text;
        }
    }

    private String resolveTemplate(String template, Map<String, Object> params) {
        String result = template;
        int start = result.indexOf("${");
        while (start >= 0) {
            int end = result.indexOf("}", start);
            if (end < 0) {
                throw new IllegalArgumentException("变量来源模板占位符未闭合");
            }
            String path = result.substring(start + 2, end).trim();
            if (!containsPath(params, path)) {
                throw new IllegalArgumentException("变量来源模板占位变量未配置: " + path);
            }
            Object value = readPath(params, path);
            if (value == null) {
                throw new IllegalArgumentException("变量来源模板占位变量为 null，无法嵌入字符串: " + path);
            }
            result = result.substring(0, start) + String.valueOf(value) + result.substring(end + 1);
            start = result.indexOf("${", start + String.valueOf(value).length());
        }
        return result;
    }

    static Object readPath(Object root, String path) {
        if (root == null || path == null || path.isBlank()) {
            return root;
        }
        String normalized = path.startsWith("$.") ? path.substring(2) : path;
        Object current = root;
        String[] parts = normalized.split("\\.");
        for (String part : parts) {
            if (current instanceof JSONObject) {
                current = ((JSONObject) current).get(part);
            } else if (current instanceof Map) {
                current = ((Map<?, ?>) current).get(part);
            } else if (current instanceof List) {
                Integer index = parseIndex(part);
                if (index == null || index < 0 || index >= ((List<?>) current).size()) {
                    return null;
                }
                current = ((List<?>) current).get(index);
            } else if (current != null && current.getClass().isArray()) {
                Integer index = parseIndex(part);
                if (index == null || index < 0 || index >= Array.getLength(current)) {
                    return null;
                }
                current = Array.get(current, index);
            } else {
                return null;
            }
        }
        return current;
    }

    private boolean containsPath(Object root, String path) {
        if (root == null || !hasText(path)) {
            return false;
        }
        String normalized = path.startsWith("$.") ? path.substring(2) : path;
        Object current = root;
        String[] parts = normalized.split("\\.");
        for (String part : parts) {
            if (current instanceof JSONObject) {
                JSONObject object = (JSONObject) current;
                if (!object.containsKey(part)) {
                    return false;
                }
                current = object.get(part);
            } else if (current instanceof Map) {
                Map<?, ?> map = (Map<?, ?>) current;
                if (!map.containsKey(part)) {
                    return false;
                }
                current = map.get(part);
            } else if (current instanceof List) {
                Integer index = parseIndex(part);
                if (index == null || index < 0 || index >= ((List<?>) current).size()) {
                    return false;
                }
                current = ((List<?>) current).get(index);
            } else if (current != null && current.getClass().isArray()) {
                Integer index = parseIndex(part);
                if (index == null || index < 0 || index >= Array.getLength(current)) {
                    return false;
                }
                current = Array.get(current, index);
            } else {
                return false;
            }
        }
        return true;
    }

    private boolean isReferencePathText(String value) {
        return value != null && value.matches("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)*");
    }

    private static Integer parseIndex(String text) {
        try {
            return Integer.valueOf(text);
        } catch (Exception e) {
            return null;
        }
    }

    private Long longValue(Object value) {
        if (value instanceof Number) {
            return ((Number) value).longValue();
        }
        if (value == null || !hasText(String.valueOf(value))) {
            return null;
        }
        return Long.valueOf(String.valueOf(value));
    }

    private int intValue(Object value, int defaultValue) {
        if (value instanceof Number) {
            return ((Number) value).intValue();
        }
        if (value == null || !hasText(String.valueOf(value))) {
            return defaultValue;
        }
        return Integer.parseInt(String.valueOf(value));
    }

    private boolean booleanValue(Object value) {
        if (value instanceof Boolean) {
            return (Boolean) value;
        }
        return value != null && "true".equalsIgnoreCase(String.valueOf(value));
    }

    private String stringValue(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private Object firstNonNull(Object... values) {
        if (values == null) {
            return null;
        }
        for (Object value : values) {
            if (value != null) {
                return value;
            }
        }
        return null;
    }

    private String firstText(String... values) {
        if (values == null) {
            return null;
        }
        for (String value : values) {
            String text = trimToNull(value);
            if (text != null) {
                return text;
            }
        }
        return null;
    }

    private boolean hasText(String value) {
        return value != null && !value.trim().isEmpty();
    }

    private String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
