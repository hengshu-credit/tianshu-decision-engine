package com.hengshucredit.rule.server.service;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.hengshucredit.rule.model.entity.RuleExternalApiConfig;
import com.hengshucredit.rule.server.mapper.RuleExternalApiConfigMapper;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;

/** 变量与数据对象共用的完整链路入口；只在根执行会话内复用，失败也不重新发起。 */
@Service
public class ExternalApiConsumerService {
    @Resource private RuleExternalApiConfigMapper apiConfigMapper;
    @Resource @org.springframework.context.annotation.Lazy private ResourceVersionService versions;
    @Resource private ExternalApiInvokeService invokeService;
    @Resource private RuleVariableService variableService;
    @Resource private com.hengshucredit.rule.server.mapper.RuleExternalDatasourceMapper datasourceMapper;
    @Resource private EngineFieldValidationService fieldValidationService;

    /**
     * 按消费方所需的结果读取外数响应。调用入口见 {@code DataObjectSourceResolver.load}。
     *
     * @param projectId 业务所属项目的主键
     * @param apiId 接口主键
     * @param binding 资源与目标的绑定关系
     * @param values 按字段名或资源键组织的取值
     * @param options 控制本次取值范围、来源和调用缓存的选项
     * @return 供消费方读取的接口响应字段
     */
    public Map<String, Object> resolve(Long projectId, Long apiId, Map<String, Object> binding,
                                       Map<String, Object> values, VariableResolveOptions options) {
        return resolve(projectId, apiId, binding, values, options, null);
    }

    /**
     * 按消费方所需的结果读取外数响应。调用入口见 {@code DataObjectSourceResolver.load}。
     *
     * @param projectId 业务所属项目的主键
     * @param apiId 接口主键
     * @param binding 资源与目标的绑定关系
     * @param values 按字段名或资源键组织的取值
     * @param options 控制本次取值范围、来源和调用缓存的选项
     * @param sourceKey 来源标识键
     * @return 供消费方读取的接口响应字段
     */
    public Map<String, Object> resolve(Long projectId, Long apiId, Map<String, Object> binding,
                                       Map<String, Object> values, VariableResolveOptions options,
                                       String sourceKey) {
        return resolve(projectId, apiId, binding, values, options, sourceKey, values);
    }

    /**
     * 按消费方所需的结果读取外数响应。调用入口见 {@code DataObjectSourceResolver.load}。
     *
     * @param projectId 业务所属项目的主键
     * @param apiId 接口主键
     * @param binding 资源与目标的绑定关系
     * @param values 按字段名或资源键组织的取值
     * @param options 控制本次取值范围、来源和调用缓存的选项
     * @param sourceKey 来源标识键
     * @param sourceValues 来源取值
     * @return 供消费方读取的接口响应字段
     */
    public Map<String, Object> resolve(Long projectId, Long apiId, Map<String, Object> binding,
                                       Map<String, Object> values, VariableResolveOptions options, String sourceKey,
                                       Map<String, Object> sourceValues) {
        RuleExternalApiConfig selected = null;
        if (versions != null && FrozenExternalApiScope.forApi(apiId) == null && !options.isOfflineReplay() && !options.isSkipApiSources()) {
            selected = versions.selectedSource(binding, "EXTERNAL_API", apiId, projectId, options, RuleExternalApiConfig.class);
            if (selected != null) {
                var live = apiConfigMapper.selectById(apiId);
                if (live == null || !Integer.valueOf(1).equals(live.getStatus())) throw new IllegalArgumentException("外数接口已停用");
            }
        }
        return resolveSelected(projectId, apiId, selected, binding, values, options, sourceKey);
    }

    /**
     * 按指定资源版本发起外数取值。调用入口见 {@code ResourceVersionService.resolve}。
     *
     * @param projectId 业务所属项目的主键
     * @param snapshot 外数接口的请求与响应配置
     * @param values 按字段名或资源键组织的取值
     * @param options 控制本次取值范围、来源和调用缓存的选项
     * @param sourceKey 来源标识键
     * @return 供消费方读取的接口响应字段
     */
    public Map<String, Object> resolveVersion(Long projectId, RuleExternalApiConfig snapshot,
                                              Map<String, Object> values, VariableResolveOptions options, String sourceKey) {
        return resolveSelected(projectId, snapshot.getId(), snapshot, Map.of(), values, options, sourceKey);
    }

    /**
     * 使用已选中的接口配置解析结果。供 {@code resolve} 使用。
     *
     * @param projectId 业务所属项目的主键
     * @param apiId 接口主键
     * @param snapshot 外数接口的请求与响应配置
     * @param binding 资源与目标的绑定关系
     * @param values 按字段名或资源键组织的取值
     * @param options 控制本次取值范围、来源和调用缓存的选项
     * @param sourceKey 来源标识键
     * @return 供消费方读取的接口响应字段
     */
    private Map<String, Object> resolveSelected(Long projectId, Long apiId, RuleExternalApiConfig snapshot,
                                               Map<String, Object> binding, Map<String, Object> values,
                                               VariableResolveOptions options, String sourceKey) {
        try (var ignored = FrozenExternalApiScope.bindApi(snapshot == null ? apiId : null)) {
            return resolveCall(projectId, apiId, snapshot, binding, values, options, sourceKey);
        }
    }

    /**
     * 组织一次外数调用及其复用信息。供 {@code resolveSelected} 使用。
     *
     * @param projectId 业务所属项目的主键
     * @param apiId 接口主键
     * @param snapshot 外数接口的请求与响应配置
     * @param binding 资源与目标的绑定关系
     * @param values 按字段名或资源键组织的取值
     * @param options 控制本次取值范围、来源和调用缓存的选项
     * @param sourceKey 来源标识键
     * @return 供消费方读取的接口响应字段
     */
    private Map<String, Object> resolveCall(Long projectId, Long apiId, RuleExternalApiConfig snapshot,
                                            Map<String, Object> binding, Map<String, Object> values,
                                            VariableResolveOptions options, String sourceKey) {
        if (options.getInvocationCache() == null) options.setInvocationCache(new VariableResolutionInvocationCache());
        if (options.isOfflineReplay() || options.isSkipApiSources()) {
            options.getInvocationCache().recordReplayMissing("EXTERNAL_API", "API:" + apiId, String.valueOf(apiId));
            return Map.of("success", false, "status", Map.of("outcome", "NOT_EXECUTED"));
        }
        var frozen = FrozenExternalApiScope.invocation();
        RuleExternalApiConfig api = frozen != null ? frozen.api(apiId)
                : snapshot == null ? options.getInvocationCache().api(apiId, apiConfigMapper::selectById) : snapshot;
        if (api == null || api.getStatus() != null && api.getStatus() != 1) throw new IllegalArgumentException("外数 API 不存在或已停用: " + apiId);
        com.hengshucredit.rule.model.entity.RuleExternalDatasource datasource = null;
        if (frozen != null || datasourceMapper != null) {
            datasource = frozen != null ? frozen.datasource(api.getDatasourceId())
                    : options.getInvocationCache().datasource(api.getDatasourceId(), datasourceMapper::selectById);
            if (frozen == null && datasource != null && versions != null)
                datasource = versions.apiDatasource(api, datasource, options);
            if (datasource == null || !Integer.valueOf(1).equals(datasource.getStatus()) || !"GLOBAL".equals(datasource.getScope())
                    && !java.util.Objects.equals(projectId, datasource.getProjectId())) throw new IllegalArgumentException("外数 API 不属于当前项目可用范围");
        }
        var caller = options.getProjectAuthContext();
        if (caller != null && caller.isInstitutionAccess() && (datasource == null
                || !caller.allowsDependency(datasource.getScope(), datasource.getProjectId())))
            throw new IllegalArgumentException("外数 API 超出本次执行范围");
        Map<String, String> paths = frozen == null ? options.getDerivedReferencePaths() : frozen.paths();
        if (paths == null) paths = variableService.buildRefScriptNameMap(projectId);
        ExternalApiRequestPlan.validateBinding(binding);
        Map<String, Object> overrides = binding.get("requestOverrides") instanceof Map<?, ?> raw
                ? JSON.parseObject(JSON.toJSONString(raw)) : Map.of();
        RuleExternalApiConfig selected = invokeService.selectRequestBranch(api, values);
        var specification = overrides.isEmpty() ? null : ExternalApiRequestPlan.specification(api);
        if (specification != null && specification.getJSONArray("requestBranches") != null) {
            var declared = new java.util.ArrayList<>(ExternalApiRequestPlan.fields(specification));
            for (Object raw : specification.getJSONArray("requestBranches")) declared.addAll(ExternalApiRequestPlan.fields(JSON.parseObject(JSON.toJSONString(raw))));
            for (String id : overrides.keySet()) {
                if (declared.stream().noneMatch(field -> id.equals(field.getString("id")) && field.getBooleanValue("overridable"))) throw new IllegalArgumentException("API 参数不能覆盖: " + id);
            }
            Map<String, Object> active = new LinkedHashMap<>();
            for (var field : ExternalApiRequestPlan.fields(ExternalApiRequestPlan.specification(selected))) {
                if (overrides.containsKey(field.getString("id"))) active.put(field.getString("id"), overrides.get(field.getString("id")));
            }
            overrides = active;
        }
        ExternalApiRequestPlan prepared = ExternalApiRequestPlan.prepare(selected, values, overrides, paths, datasource == null ? null : datasource.getAuthConfig(), invokeService.linkedRequestInputs(selected));
        ExternalApiRequestPlan plan = invokeService.transportPlan(prepared, datasource, paths);
        if (fieldValidationService != null) {
            fieldValidationService.validateApiPlan(projectId, plan);
        }
        VariableResolutionInvocationCache cache = options.getInvocationCache().originalCalls();
        // 老版本没有记录传输配置；仅按原有入口和原请求身份恢复，模型冻结版本不能据此确认配置等价。
        String checkpoint = plan.identity();
        if (cache.originalCall(plan.legacyIdentity()) != null) checkpoint = plan.legacyIdentity();
        else if (frozen == null && cache.originalCall(prepared.legacyIdentity()) != null) checkpoint = prepared.legacyIdentity();
        final String key = checkpoint;
        // 检查点与 single-flight 使用同一请求身份，变量/对象换取值路径或增加中间值不会重复提交。
        VariableResolutionInvocationCache.SourceStep previous = cache.originalCall(key);
        final Map<String, Object> pendingMetadata = previous != null && "WAITING_EXTERNAL".equals(previous.getStatus())
                ? previous.getMetadata() : null;
        var providerSpec = ExternalApiRequestPlan.specification(selected);
        boolean providerReplay =
                providerSpec != null
                        && (Boolean.TRUE.equals(providerSpec.get("providerIdempotency"))
                                || invokeService.deploymentSupportsProviderKey(
                                        selected, datasource))
                        && (providerSpec.getJSONArray("steps") == null
                                || providerSpec.getJSONArray("steps").isEmpty())
                        && (selected.getRequestMode() == null
                                || "SYNC".equalsIgnoreCase(selected.getRequestMode()));
        // Old UNKNOWN intents never acquire a new key retroactively.
        String providerKey =
                providerReplay && cache.hasSourceStepListener()
                        ? previous == null
                                ? java.util.UUID.randomUUID().toString()
                                : (String) previous.getMetadata().get("providerKey")
                        : null;
        Map<String, Object> intent =
                providerKey == null
                        ? Map.of("apiConfigId", apiId)
                        : Map.of("apiConfigId", apiId, "providerKey", providerKey);
        if (cache.hasSourceStepListener() && previous == null)
            cache.requireOriginalIdentity(sourceKey, apiId, key, frozen == null ? "RULE" : "MODEL");
        if (sourceKey != null) cache.associateResponse(sourceKey, key);
        try {
            return cache.resolve(
                    key,
                    () -> {
                        try {
                            if (previous != null && "SUCCESS".equals(previous.getStatus())) {
                                var original = previous.getResponse();
                                if (original != null) return original;
                            }
                            Map<String, Object> response;
                            if (cache.hasSourceStepListener()) {
                                if (previous != null
                                        && "UNKNOWN".equals(previous.getStatus())
                                        && providerKey == null) {
                                    throw ExternalApiWaitingException.manualReview(
                                            "原外数请求的受理状态尚未确认，已阻止重复提交");
                                }
                                if (pendingMetadata == null) {
                                    // 先记录发送意图。进程中断且缺少回执时，恢复方据此阻止第二次提交。
                                    saveCall(cache, key, sourceKey, "UNKNOWN", null, intent);
                                }
                                response =
                                        providerKey != null
                                                ? invokeService.invokeWithProviderKey(
                                                        plan, providerKey)
                                                : invokeService.invokeCheckpointed(
                                                        plan,
                                                        pendingMetadata,
                                                        receipt ->
                                                                saveCall(
                                                                        cache,
                                                                        key,
                                                                        sourceKey,
                                                                        "WAITING_EXTERNAL",
                                                                        null,
                                                                        receipt));
                                saveCall(
                                        cache,
                                        key,
                                        sourceKey,
                                        Boolean.FALSE.equals(response.get("success"))
                                                ? "FAILED"
                                                : "SUCCESS",
                                        response,
                                        Map.of("apiConfigId", apiId));
                            } else {
                                response =
                                        pendingMetadata == null
                                                ? invokeService.invokePlanned(plan)
                                                : invokeService.invokePending(
                                                        plan, pendingMetadata);
                                if (pendingMetadata != null)
                                    saveCall(
                                            cache,
                                            key,
                                            sourceKey,
                                            "SUCCESS",
                                            response,
                                            Map.of("apiConfigId", apiId));
                            }
                            return response;
                        } catch (ExternalApiInvokeService.ApiInvokeException error) {
                            Map<String, Object> pendingCall = error.getPendingAsync();
                            if (pendingCall != null && !pendingCall.isEmpty()) {
                                saveCall(
                                        cache,
                                        key,
                                        sourceKey,
                                        "WAITING_EXTERNAL",
                                        null,
                                        pendingCall);
                                if (cache.hasSourceStepListener()
                                        && Boolean.TRUE.equals(pendingCall.get("awaitingPoll"))) {
                                    throw new ExternalApiWaitingException(
                                            "供应商尚未完成处理，请沿用本次请求继续轮询", error);
                                }
                            } else if (pendingMetadata != null
                                    && cache.hasSourceStepListener()
                                    && error.isUnknown()) {
                                saveCall(
                                        cache,
                                        key,
                                        sourceKey,
                                        "WAITING_EXTERNAL",
                                        null,
                                        pendingMetadata);
                            } else if (cache.hasSourceStepListener() && !error.isUnknown()) {
                                saveCall(cache, key, sourceKey, "FAILED", null, intent);
                            }
                            throw error;
                        }
                    });
        } catch (ExternalApiInvokeService.ApiInvokeException error) {
            Object configured = binding.get("exceptionStrategy");
            String strategy = configured == null || String.valueOf(configured).isBlank()
                    ? api.getExceptionStrategy() : String.valueOf(configured);
            if ("WAIT".equalsIgnoreCase(strategy)) {
                throw new ExternalApiWaitingException("外数异常已按 WAIT 策略暂停订单，请使用 root trace 查询或恢复", error);
            }
            throw error;
        }
    }

    /**
     * 写入外数调用的诊断信息。供 {@code resolveCall} 使用。
     *
     * @param cache 缓存实例
     * @param key 查找或写入时使用的键
     * @param sourceKey 来源标识键
     * @param status 状态值
     * @param result 用于保存计算结果的键值映射
     * @param metadata 关联元数据
     */
    private static void saveCall(VariableResolutionInvocationCache cache, String key, String sourceKey, String status,
                                 Map<String, Object> result, Map<String, Object> metadata) {
        var details = new LinkedHashMap<>(metadata);
        if (sourceKey != null) details.put("orderSourceKey", sourceKey);
        details.put(
                "orderCallContext", FrozenExternalApiScope.invocation() == null ? "RULE" : "MODEL");
        cache.completeStep(new VariableResolutionInvocationCache.SourceStep(key, "EXTERNAL_API", null, null, null,
                status, null, result, Map.of(), details));
    }

    /**
     * 选取业务配置指定的返回值。调用入口见 {@code selectRuleValue}。
     *
     * @param response 本次响应的字段和值
     * @param path 需要定位的路径
     * @return 按配置路径提取的字段值
     */
    public static Object select(Map<String, Object> response, String path) {
        return ExternalApiRequestPlan.read(response, path == null || path.isBlank() ? "body" : path);
    }

    /**
     * 按字段路径提取供规则读取的响应内容。调用入口见 {@code RuleActionRuntimeService.bindExternalValues}。
     *
     * @param response 本次响应的字段和值
     * @param path 需要定位的路径
     * @return 按配置路径提取的字段值
     * @throws com.hengshucredit.rule.model.PlatformException 采用 FAIL_FAST 且没有降级结果时读取失败响应的业务字段
     */
    static Object selectRuleValue(Map<String, Object> response, String path) {
        String field = path == null || path.isBlank() ? "body" : path;
        if (field.startsWith("$.")) field = field.substring(2);
        boolean businessData = field.equals("body") || field.startsWith("body.") || field.startsWith("body[")
                || field.equals("response.body") || field.startsWith("response.body.") || field.startsWith("response.body[");
        if (businessData && Boolean.FALSE.equals(response.get("success")) && !Boolean.TRUE.equals(response.get("fallback"))
                && "FAIL_FAST".equals(response.get("exceptionStrategy"))) {
            throw new com.hengshucredit.rule.model.PlatformException(com.hengshucredit.rule.model.PlatformCode.EXTERNAL_API_ERROR,
                    "外数调用失败，无法读取业务字段 " + field);
        }
        return select(response, path);
    }

    /**
     * 将本次来源状态写入执行上下文。调用入口见 {@code DataObjectSourceResolver.resolve}。
     *
     * @param response 本次响应的字段和值
     * @param options 控制本次取值范围、来源和调用缓存的选项
     * @param refType 与引用主键配套的资源类型
     * @param refId 被引用资源的主键
     */
    public static void recordStatus(Map<String, Object> response, VariableResolveOptions options, String refType, Long refId) {
        options.recordSourceState(refType, refId, "OUTCOME", response.getOrDefault("sourceOutcome", Boolean.FALSE.equals(response.get("success")) ? "ERROR" : "SUCCESS"));
        if (response.get("status") instanceof Map<?, ?> status) {
            options.recordSourceState(refType, refId, "HTTP_STATUS", status.get("httpStatus"));
            options.recordSourceState(refType, refId, "BILLED", Boolean.TRUE.equals(status.get("billed")) ? "TRUE" : "FALSE");
            options.recordSourceState(refType, refId, "RETRY_COUNT", status.get("retryCount"));
            options.recordSourceState(refType, refId, "RETRIED", status.get("retryCount") instanceof Number count && count.intValue() > 0 ? "TRUE" : "FALSE");
            options.recordSourceState(refType, refId, "CIRCUIT_OPEN", Boolean.TRUE.equals(status.get("circuitOpen")) ? "TRUE" : "FALSE");
            options.recordSourceState(refType, refId, "EXCEPTION", Boolean.TRUE.equals(status.get("exception")) ? "TRUE" : "FALSE");
        }
    }

    /**
     * 显式传入的对象叶子（含 null/false/0/空串）优先。
     *
     * @param existing 现有
     * @param incoming 本次传入的新内容
     * @return 合并后的请求参数与字段值
     */
    public static Object merge(Object existing, Object incoming) {
        if (!(existing instanceof Map<?, ?> current) || !(incoming instanceof Map<?, ?> source)) return existing;
        Map<String, Object> result = new LinkedHashMap<>();
        source.forEach((key, value) -> result.put(String.valueOf(key), value));
        current.forEach((key, value) -> {
            String name = String.valueOf(key);
            result.put(name, result.containsKey(name) ? merge(value, result.get(name)) : value);
        });
        return result;
    }
}
