package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.core.trace.ServiceTrace;
import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.hengshucredit.rule.model.dto.RuleResult;
import com.hengshucredit.rule.model.entity.RuleRuntimeCallLog;
import com.hengshucredit.rule.model.entity.RuleExternalApiConfig;
import com.hengshucredit.rule.model.entity.RuleExternalDatasource;
import com.hengshucredit.rule.model.entity.RulePublished;
import com.hengshucredit.rule.core.util.MissingValueSemantics;
import com.hengshucredit.rule.server.mapper.RuleExternalApiConfigMapper;
import com.hengshucredit.rule.server.mapper.RuleExternalDatasourceMapper;
import com.hengshucredit.rule.server.mapper.RulePublishedMapper;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.util.UriComponents;
import org.springframework.web.util.UriComponentsBuilder;

import jakarta.annotation.Resource;
import java.lang.reflect.Array;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/** 根据请求分支和鉴权配置发起供应商调用，协调令牌、缓存、重试、响应映射与调用记录。在线执行和配置试算共用此入口。 */
@Service
public class ExternalApiInvokeService {
    @Resource @org.springframework.context.annotation.Lazy private ResourceVersionService resourceVersions;
    @Resource private RuleVariableService apiVariableService;
    private final ThreadLocal<List<Map<String, Object>>> authenticationCalls = new ThreadLocal<>();

    @Resource
    private RuleExternalApiConfigMapper apiConfigMapper;

    @Resource
    private RuleExternalDatasourceMapper datasourceMapper;

    @Resource
    private RuleBillingService billingService;

    @Resource
    private RulePublishedMapper publishedMapper;

    @Resource
    @Lazy
    private RuleExecuteService ruleExecuteService;

    @Resource
    private RuleProjectService projectService;

    @Resource
    private RuleRuntimeCallLogService runtimeCallLogService;

    @Resource
    private RuntimeTraceService runtimeTraceService;

    @Resource
    private ExternalApiCallbackStore callbackStore;

    @Resource
    private ExternalApiScriptService externalApiScriptService = new ExternalApiScriptService();

    @Resource
    private ApiHttpClientRegistry apiHttpClientRegistry = new ApiHttpClientRegistry();

    @Resource
    private ExternalTokenCache externalTokenCache = new ExternalTokenCache(
            new ExternalCallProperties(), (ExternalTokenDistributedStore) null);

    @Resource
    private ExternalApiGuardRegistry externalApiGuardRegistry =
            new ExternalApiGuardRegistry(new ExternalCallProperties());

    @Resource
    private ExternalApiCircuitBreakerRegistry circuitBreakerRegistry =
            new ExternalApiCircuitBreakerRegistry(new ExternalCallProperties());

    @Resource
    private ExternalApiResponseCache externalApiResponseCache = new ExternalApiResponseCache(
            new ExternalCallProperties(), null, System::currentTimeMillis);

    @Resource
    private EngineFieldValidationService fieldValidationService;

    @Resource private LocalModelBindingSignature bindingSignature;

    /**
     * 生成供后续发送的接口请求方案。调用入口见 {@code invokeConfigured}。
     *
     * @param plan 已选定分支并绑定输入的外数请求方案
     * @param owner 供应商连接与鉴权配置
     * @param paths 待处理的路径集合
     * @return 外数接口请求方案
     */
    ExternalApiRequestPlan transportPlan(ExternalApiRequestPlan plan, RuleExternalDatasource owner, Map<String, String> paths) {
        return plan.withTransport(owner, paths, bindingSignature);
    }
    /**
     * 使用试算上下文执行本次配置，保留请求分支和响应步骤供控制台排查。调用入口见 {@code ExternalApiTrialService.execute}。
     *
     * @param config 当前使用的接口或鉴权配置
     * @param params 本次调用的业务参数，键为字段原名
     * @param pending 原调用留下的任务标识和已完成步骤
     * @return 外数接口的响应字段和值
     */
    Map<String, Object> invokeTrial(RuleExternalApiConfig config, Map<String, Object> params,
                                    Map<String, Object> pending) {
        ExternalApiTrialContext.check();
        Map<String, String> paths = new LinkedHashMap<>();
        JSONObject savedPaths = ExternalApiTrialContext.current().snapshot.getJSONObject("paths");
        if (savedPaths != null) savedPaths.forEach((key, value) -> paths.put(key, String.valueOf(value)));
        ExternalApiRequestPlan plan = ExternalApiRequestPlan.prepare(selectRequestBranch(config, params), params, Map.of(), paths, invocationDatasource(config).getAuthConfig(), linkedRequestInputs(config));
        validateRequestPlan(plan);
        return pending == null || pending.isEmpty()
                ? invokePlan(plan, false, null, null)
                : invokePending(plan, pending);
    }

    /**
     * 取得当前接口实际绑定的数据源。供 {@code invokeTrial} 使用。
     *
     * @param id 数据源主键
     * @return 外数数据源
     */
    private RuleExternalDatasource invocationDatasource(RuleExternalApiConfig config) {
        var live = invocationDatasource(config.getDatasourceId());
        if (live == null || resourceVersions == null || FrozenExternalApiScope.invocation() != null
                || ExternalApiTrialContext.current() != null) return live;
        return resourceVersions.apiDatasource(config, live, null);
    }

    private RuleExternalDatasource invocationDatasource(Long id) {
        ExternalApiTrialContext trial = ExternalApiTrialContext.current();
        var model = FrozenExternalApiScope.invocation();
        if (trial == null && model != null) return model.datasource(id);
        RuleExternalDatasource frozen = trial == null ? null : trial.datasource(id);
        if (trial != null && frozen == null) throw new IllegalArgumentException("数据源未包含在试运行冻结快照中");
        return trial == null ? datasourceMapper.selectById(id) : frozen;
    }

    /**
     * 定位本次调用实际使用的接口配置。供 {@code invokeById} 使用。
     *
     * @param id 目标记录主键
     * @return 外数接口配置
     */
    private RuleExternalApiConfig invocationApi(Long id) {
        ExternalApiTrialContext trial = ExternalApiTrialContext.current();
        var model = FrozenExternalApiScope.invocation();
        if (trial == null && model != null) return model.api(id);
        RuleExternalApiConfig frozen = trial == null ? null : trial.api(id);
        if (trial != null && frozen == null) throw new IllegalArgumentException("API 未包含在试运行冻结快照中");
        return trial == null ? apiConfigMapper.selectById(id) : frozen;
    }

    /**
     * 取得请求引用的可用字段路径。供 {@code applyAuth} 使用。
     *
     * @param projectId 业务所属项目的主键
     * @return 请求引用的可用字段路径
     */
    private Map<String, String> invocationPaths(Long projectId) {
        ExternalApiTrialContext trial = ExternalApiTrialContext.current();
        var model = FrozenExternalApiScope.invocation();
        if (trial == null && model != null) return model.paths();
        if (trial == null) return apiVariableService == null ? Map.of() : apiVariableService.buildRefScriptNameMap(projectId);
        Map<String, String> paths = new LinkedHashMap<>();
        JSONObject saved = trial.snapshot.getJSONObject("paths");
        if (saved != null) saved.forEach((key, value) -> paths.put(key, String.valueOf(value)));
        return paths;
    }

    /**
     * 列出接口请求直接关联的入参。调用入口见 {@code invokeTrial}。
     *
     * @param api 当前接口配置
     * @return 接口请求直接关联的入参
     */
    Map<String, Object> linkedRequestInputs(RuleExternalApiConfig api) {
        Map<String, Object> inputs = new LinkedHashMap<>();
        collectLinkedRequestInputs(api, inputs, new java.util.HashSet<>());
        return inputs;
    }

    /**
     * 汇总请求分支和步骤使用的输入。供 {@code linkedRequestInputs} 使用。
     *
     * @param api 当前接口配置
     * @param inputs 输入值集合
     * @param visited 已访问节点集合，避免重复遍历
     */
    private void collectLinkedRequestInputs(RuleExternalApiConfig api, Map<String, Object> inputs, Set<String> visited) {
        JSONObject spec = ExternalApiRequestPlan.specification(api);
        if (spec == null || spec.getJSONArray("steps") == null) return;
        for (Object raw : spec.getJSONArray("steps")) {
            JSONObject step = JSON.parseObject(JSON.toJSONString(raw));
            for (String key : List.of("apiConfigId", "authApiConfigId")) {
                Long id = step.getLong(key);
                if (id == null || !visited.add(key + ":" + id)) continue;
                RuleExternalApiConfig linked = invocationApi(id);
                if (linked == null) throw new IllegalArgumentException("关联 API 不存在: " + id);
                Map<String, Object> definition = new LinkedHashMap<>();
                definition.put("authApiConfig", linked.getAuthApiConfig());
                if (linked.getAuthMode() == null || "INHERIT".equals(linked.getAuthMode())) {
                    RuleExternalDatasource source = invocationDatasource(linked);
                    if (source == null) throw new IllegalArgumentException("关联数据源不存在");
                    definition.put("inherited", ExternalApiAuthConfig.inputs(source.getAuthConfig()));
                    definition.put("inheritedDefinition", source.getAuthConfig());
                }
                if ("apiConfigId".equals(key)) {
                    JSONObject execution = ExternalApiRequestPlan.specification(linked);
                    if (execution != null) execution.remove("steps");
                    definition.put("execution", execution);
                }
                inputs.put(key + ":" + id, definition);
            }
        }
    }

    /**
     * 创建计费记录未能持久化的异常。供 {@code invokeSelected} 使用。
     *
     * @param config 当前使用的接口或鉴权配置
     * @param source 供应商连接与鉴权配置
     * @param trace 当前追踪信息
     * @param observed 当前观测到的状态
     * @param cause 捕获的{@code RuntimeException}，用于保留原始失败原因
     * @param cost 成本
     * @return 包含失败原因的 {@code BillingPersistenceException} 实例
     */
    private BillingPersistenceException billingFailure(RuleExternalApiConfig config, RuleExternalDatasource source,
                                                        InvokeTrace trace, Map<String, Object> observed,
                                                        RuntimeException cause, long cost) {
        Map<String, Object> response = observed == null ? new LinkedHashMap<>() : copyResponse(observed);
        response.putIfAbsent("body", trace.responseBody);
        response.putIfAbsent("httpStatus", trace.responseStatus);
        response.put("success", false);
        response.put("sourceOutcome", "UNKNOWN");
        response.put("errorPhase", "BILLING");
        response.put("errorMessage", "调用计费结果未确认，已停止重新发送外部请求");
        attachExternalCall(response, trace);
        @SuppressWarnings("unchecked") Map<String, Object> status = (Map<String, Object>) response.get("status");
        status.put("billingState", "UNKNOWN");
        logDatasourceCall(config, source, trace, false, response, String.valueOf(response.get("errorMessage")), cost);
        return new BillingPersistenceException(String.valueOf(response.get("errorMessage")), cause, response);
    }

    /**
     * 按本次调用结果和计费口径记录费用。供 {@code invokeSelected} 使用。
     *
     * @param config 当前使用的接口或鉴权配置
     * @param source 供应商连接与鉴权配置
     * @param success 本次处理是否成功
     * @param cost 成本
     * @param message 返回或记录的提示信息
     * @return 本次操作是否成功
     */
    private boolean recordInvocationBilling(RuleExternalApiConfig config, RuleExternalDatasource source,
                                             boolean success, long cost, String message) {
        ExternalApiTrialContext trial = ExternalApiTrialContext.current();
        return trial == null ? billingService.recordApiExecution(config, source, success, cost, message)
                : billingService.recordApiTrialExecution(trial.trialId, config, source, success, cost, message);
    }

    /**
     * 释放试算专用的限流、熔断及缓存状态。调用入口见 {@code ExternalApiTrialService.view}。
     *
     * @param rowId 行主键
     * @param snapshot 本次操作所依据的快照
     * @param saved 已保存的记录
     */
    void cleanTrialResources(long rowId, JSONObject snapshot, Map<String, Object> saved) {
        if (snapshot == null) return;
        final long root;
        try {
            root = ExternalApiTrialContext.rootIdentity(rowId);
        } catch (IllegalArgumentException invalidIdentity) {
            // 试运行上下文在创建临时资源前已经拒绝了此身份；这里仅做幂等清理，不能再让查看结果失败。
            return;
        }
        List<Long> ids = new ArrayList<>();
        ids.add(root);
        JSONObject indexes = snapshot.getJSONObject("stepIndexes");
        if (indexes != null) indexes.values().forEach(value -> {
            if (value instanceof Number number) {
                long ordinal = number.longValue();
                if (ordinal > 0 && ordinal <= 65535) ids.add(root - ordinal);
            }
        });
        for (Long id : ids) {
            apiHttpClientRegistry.invalidate("api:" + id);
            externalApiGuardRegistry.invalidateTrial(id);
            circuitBreakerRegistry.invalidateTrial(id);
        }
        if (saved != null) {
            if (saved.get("callbackIds") instanceof Iterable<?> callbacks) callbacks.forEach(id -> callbackStore.close(String.valueOf(id)));
            if (saved.get("tokenKeys") instanceof Iterable<?> tokens) tokens.forEach(key -> externalTokenCache.invalidate(String.valueOf(key)));
        }
    }

    /**
     * 依据外数接口配置发起调用。执行期间使用当前绑定的资源版本，可能访问真实供应商。调用入口见 {@code DataObjectSourceResolver.load}。
     *
     * @param apiConfigId 外数接口配置主键
     * @param params 本次调用的业务参数，键为字段原名
     * @return 外数接口的响应字段和值
     */
    public Map<String, Object> invoke(Long apiConfigId, Map<String, Object> params) {
        try (var ignored = FrozenExternalApiScope.bindApi(apiConfigId)) {
            return invokeById(apiConfigId, params);
        }
    }

    /**
     * 以接口主键定位配置并执行。供 {@code invoke} 使用。
     *
     * @param apiConfigId 外数接口配置主键
     * @param params 本次调用的业务参数，键为字段原名
     * @return 供本次规则使用的接口响应
     */
    private Map<String, Object> invokeById(Long apiConfigId, Map<String, Object> params) {
        RuleExternalApiConfig apiConfig = invocationApi(apiConfigId);
        if (apiConfig == null) {
            throw new IllegalArgumentException("API接口配置不存在");
        }
        if (apiConfig.getStatus() != null && !Integer.valueOf(1).equals(apiConfig.getStatus())) {
            throw new IllegalArgumentException("外数API接口未启用");
        }
        return invokeConfigured(apiConfig, params, true);
    }

    /**
     * 使用页面当前配置执行测试，不要求先覆盖数据库中的已保存配置。
     *
     * @param apiConfig 外数接口配置
     * @param params 本次调用的业务参数，键为字段原名
     * @return 外数接口的响应字段和值
     */
    public Map<String, Object> invoke(RuleExternalApiConfig apiConfig, Map<String, Object> params) {
        return invokeConfigured(apiConfig, params, false);
    }

    /**
     * 根据接口配置选择执行流程和缓存策略。供 {@code invoke} 使用。
     *
     * @param apiConfig 外数接口配置
     * @param params 本次调用的业务参数，键为字段原名
     * @param useResponseCache 是否使用响应缓存
     * @return 供本次规则使用的接口响应
     * @throws IllegalArgumentException 外数 API 必须配置 executionConfig
     */
    private Map<String, Object> invokeConfigured(RuleExternalApiConfig apiConfig, Map<String, Object> params, boolean useResponseCache) {
        try (var versions = bindResourceVersions(apiConfig, params)) {
        if (apiConfig.getExecutionConfig() != null && !apiConfig.getExecutionConfig().isBlank()) {
            RuleExternalDatasource owner = invocationDatasource(apiConfig);
            Map<String, String> paths = invocationPaths(owner.getProjectId());
            ExternalApiRequestPlan plan = ExternalApiRequestPlan.prepare(
                    selectRequestBranch(apiConfig, params), params, Map.of(), paths, owner.getAuthConfig(), linkedRequestInputs(apiConfig));
            validateRequestPlan(plan);
            return invokePlan(transportPlan(plan, owner, paths), useResponseCache, null, null);
        }
        throw new IllegalArgumentException("外数 API 必须配置 executionConfig");
        }
    }

    /**
     * 绑定请求表达式引用的资源版本。供 {@code invokePlan} 使用。
     *
     * @param api 当前接口配置
     * @param params 本次调用的业务参数，键为字段原名
     * @return 资源版本作用域，无可用值时返回 null
     */
    private com.hengshucredit.rule.core.engine.RequestContext.ResourceVersionScope bindResourceVersions(RuleExternalApiConfig api, Map<String, Object> params) {
        if (resourceVersions == null || api == null) return null;
        RuleExternalDatasource owner = invocationDatasource(api);
        Long projectId = owner == null ? null : owner.getProjectId();
        Object rootProject = com.hengshucredit.rule.core.engine.RuntimeContextBridge.currentContext().rootRule().get("projectId");
        if (rootProject instanceof Number number) projectId = number.longValue();
        VariableResolveOptions options = VariableResolveOptions.defaults();
        options.setApiExpression(true);
        return resourceVersions.bind(projectId, params == null ? Map.of() : params, options);
    }

    /**
     * 执行已选定的外数请求方案，避免取值时重新选择业务分支。调用入口见 {@code invokeWorkflowStep}。
     *
     * @param plan 已选定分支并绑定输入的外数请求方案
     * @return 按配置解析得到的外数响应字段
     */
    Map<String, Object> invokePlanned(ExternalApiRequestPlan plan) {
        return invokePlan(plan, true, null, null);
    }

    /**
     * 恢复已经提交过的异步外数。pending 中只保存任务关联信息，恢复时禁止重新发起提交请求。
     *
     * @param plan 已选定分支并绑定输入的外数请求方案
     * @param pending 原调用留下的任务标识和已完成步骤
     * @return 按配置解析得到的外数响应字段
     */
    Map<String, Object> invokePending(ExternalApiRequestPlan plan, Map<String, Object> pending) {
        if (plan == null || pending == null || pending.isEmpty()) {
            throw new IllegalArgumentException("异步外数恢复信息不能为空");
        }
        Object pendingApiId = pending.get("apiConfigId");
        if (pendingApiId != null && plan.config().getId() != null
                && !String.valueOf(plan.config().getId()).equals(String.valueOf(pendingApiId))) {
            throw new IllegalArgumentException("异步外数恢复信息与当前接口不匹配");
        }
        boolean workflowPending = "WORKFLOW".equalsIgnoreCase(String.valueOf(pending.get("kind")));
        if (!workflowPending && (pending.get("taskId") == null || String.valueOf(pending.get("taskId")).isBlank())) {
            throw new IllegalArgumentException("异步外数恢复信息缺少任务号");
        }
        return invokePlan(plan, false, pending, null);
    }

    /**
     * 检查待发请求的参数方案。供 {@code invokeTrial} 使用。
     *
     * @param plan 已选定分支并绑定输入的外数请求方案
     */
    private void validateRequestPlan(ExternalApiRequestPlan plan) {
        if (fieldValidationService == null || plan == null) return;
        RuleExternalDatasource datasource = invocationDatasource(plan.config());
        Long projectId = datasource == null
                || "GLOBAL".equalsIgnoreCase(datasource.getScope())
                ? 0L : datasource.getProjectId();
        fieldValidationService.validateApiPlan(projectId, plan);
    }

    /**
     * 按配置顺序评估请求分支条件，选择本次提交给供应商的请求映射。调用入口见 {@code invokeTrial}。
     *
     * @param source 外数接口的请求与响应配置
     * @param values 按字段名或资源键组织的取值
     * @return 外数接口配置
     */
    RuleExternalApiConfig selectRequestBranch(RuleExternalApiConfig source, Map<String, Object> values) {
        JSONObject spec = ExternalApiRequestPlan.specification(source);
        if (spec == null || spec.getJSONArray("requestBranches") == null) return source;
        Map<String, Object> context = new LinkedHashMap<>(values);
        context.put("input", values);
        for (Object raw : spec.getJSONArray("requestBranches")) {
            JSONObject branch = JSON.parseObject(JSON.toJSONString(raw));
            RuleExternalDatasource owner = datasourceMapper == null ? null : invocationDatasource(source);
            Map<String, String> paths = owner == null ? Map.of() : invocationPaths(owner.getProjectId());
            if (responseConditionMatches(branch.get("condition"), context, context.get("body"), paths)) {
                RuleExternalApiConfig selected = JSON.parseObject(JSON.toJSONString(source), RuleExternalApiConfig.class);
                if (branch.containsKey("requestFields")) spec.put("requestFields", branch.get("requestFields"));
                selected.setExecutionConfig(spec.toJSONString());
                return selected;
            }
        }
        return source;
    }

    /**
     * 按执行检查点处理外数调用，恢复时先核对已完成步骤的结果。调用入口见 {@code invokeWorkflowStep}。
     *
     * @param plan 已选定分支并绑定输入的外数请求方案
     * @param pending 原调用留下的任务标识和已完成步骤
     * @param persist 接收处理结果的回调
     * @return 外数接口的响应字段和值
     */
    Map<String, Object> invokeCheckpointed(ExternalApiRequestPlan plan, Map<String, Object> pending,
                                           java.util.function.Consumer<Map<String, Object>> persist) {
        return invokePlan(plan, pending == null, pending, persist);
    }

    /**
     * 发送已完成参数绑定的请求方案。供 {@code invokeTrial} 使用。
     *
     * @param plan 已选定分支并绑定输入的外数请求方案
     * @param useResponseCache 是否使用响应缓存
     * @param pending 原调用留下的任务标识和已完成步骤
     * @param persist 接收处理结果的回调
     * @return 供本次规则使用的接口响应
     */
    private Map<String, Object> invokePlan(ExternalApiRequestPlan plan, boolean useResponseCache,
                                           Map<String, Object> pending, java.util.function.Consumer<Map<String, Object>> persist) {
        try (var versions = bindResourceVersions(plan.config(), plan.params())) {
            return invokeSelected(ExternalApiExecutionConfig.forInvocation(plan.config()), plan, useResponseCache, pending, persist);
        }
    }

    private java.util.Set<String> replayableEndpoints = java.util.Set.of();

    /**
     * 设置部署环境允许按原身份重放的接口范围。
     *
     * @param configured 已配置
     * @throws IllegalArgumentException 供应商幂等能力需指定 HTTP 方法及精确地址，不含查询串或片段
     */
    @org.springframework.beans.factory.annotation.Value(
            "${rule-engine.external-call.provider-idempotent-endpoints:}")
    void setReplayableEndpoints(String configured) {
        var result = new java.util.HashSet<String>();
        for (String entry : configured.split(",")) {
            if (entry.isBlank()) continue;
            var parts = entry.trim().split("\\s+", 2);
            if (parts.length != 2
                    || !java.util.Set.of("GET", "POST", "PUT").contains(parts[0])
                    || !parts[1].equals(receiptEndpoint(parts[1])))
                throw new IllegalArgumentException("供应商幂等能力需指定 HTTP 方法及精确地址，不含查询串或片段");
            result.add(parts[0] + " " + parts[1]);
        }
        replayableEndpoints = java.util.Set.copyOf(result);
    }

    /**
     * 规范化供应商接单地址，供幂等能力核对。供 {@code exchangeHttp} 使用。
     *
     * @param url 地址
     * @return 供应商接单地址，无可用值时返回 null
     */
    private static String receiptEndpoint(String url) {
        try {
            var uri = java.net.URI.create(url);
            if (uri.getHost() == null
                    || uri.getUserInfo() != null
                    || uri.getFragment() != null
                    || !("http".equals(uri.getScheme()) || "https".equals(uri.getScheme())))
                return null;
            return uri.getScheme()
                    + "://"
                    + uri.getRawAuthority()
                    + (uri.getRawPath() == null ? "" : uri.getRawPath());
        } catch (IllegalArgumentException malformed) {
            return null;
        }
    }

    /**
     * 判断当前部署是否支持向供应商传递幂等键。调用入口见 {@code ExternalApiConsumerService.resolveCall}。
     *
     * @param api 当前接口配置
     * @param source 供应商连接与鉴权配置
     * @return 当前部署是否支持向供应商传递幂等键
     */
    boolean deploymentSupportsProviderKey(
            RuleExternalApiConfig api, RuleExternalDatasource source) {
        if (replayableEndpoints.isEmpty() || source == null || api.getEndpointUrl() == null)
            return false;
        String endpoint = receiptEndpoint(buildUrl(source.getBaseUrl(), api.getEndpointUrl()));
        return endpoint != null
                && replayableEndpoints.contains(api.getRequestMethod() + " " + endpoint);
    }

    /**
     * 使用已确定的供应商幂等键执行请求。调用入口见 {@code ExternalApiConsumerService.resolveCall}。
     *
     * @param plan 已选定分支并绑定输入的外数请求方案
     * @param providerKey 提供方键
     * @return 外数接口的响应字段和值
     */
    Map<String, Object> invokeWithProviderKey(ExternalApiRequestPlan plan, String providerKey) {
        try (var versions = bindResourceVersions(plan.config(), plan.params())) {
            return invokeSelected(
                    ExternalApiExecutionConfig.forInvocation(plan.config()),
                    plan,
                    true,
                    null,
                    null,
                    providerKey);
        }
    }

    /**
     * 执行选中的请求分支。供 {@code invokePlan} 使用。
     *
     * @param apiConfig 外数接口配置
     * @param plan 已选定分支并绑定输入的外数请求方案
     * @param useResponseCache 是否使用响应缓存
     * @param pendingAsync 待处理异步
     * @param persist 接收处理结果的回调
     * @return 供本次规则使用的接口响应
     */
    private Map<String, Object> invokeSelected(RuleExternalApiConfig apiConfig, ExternalApiRequestPlan plan,
                                               boolean useResponseCache, Map<String, Object> pendingAsync,
                                               java.util.function.Consumer<Map<String, Object>> persist) {
        return invokeSelected(apiConfig, plan, useResponseCache, pendingAsync, persist, null);
    }

    /**
     * 执行选中的请求分支。供 {@code invokePlan} 使用。
     *
     * @param apiConfig 外数接口配置
     * @param plan 已选定分支并绑定输入的外数请求方案
     * @param useResponseCache 是否使用响应缓存
     * @param pendingAsync 待处理异步
     * @param persist 接收处理结果的回调
     * @param providerKey 提供方键
     * @return 供本次规则使用的接口响应
     */
    private Map<String, Object> invokeSelected(
            RuleExternalApiConfig apiConfig,
            ExternalApiRequestPlan plan,
            boolean useResponseCache,
            Map<String, Object> pendingAsync,
            java.util.function.Consumer<Map<String, Object>> persist,
            String providerKey) {
        Map<String, Object> params = plan.params();
        if (pendingAsync != null && pendingAsync.get("blockedStepId") != null)
            throw ExternalApiWaitingException.manualReview("原外数步骤 " + pendingAsync.get("blockedStepId") + " 的受理状态未确认，已阻止重复提交");
        if (apiConfig == null) {
            throw new IllegalArgumentException("API接口配置不能为空");
        }
        ExternalApiConfigValidator.validate(apiConfig);
        String requestMode = apiConfig.getRequestMode() == null ? "SYNC"
                : apiConfig.getRequestMode().trim().toUpperCase(java.util.Locale.ROOT);
        int totalTimeoutMs = "ASYNC".equals(requestMode)
                ? (apiConfig.getAsyncTimeoutMs() == null ? 30_000 : Math.max(0, apiConfig.getAsyncTimeoutMs()))
                : (apiConfig.getTimeoutMs() == null ? 3000 : Math.max(1, apiConfig.getTimeoutMs()));
        try (AuthCapture capture = new AuthCapture();
             RequestDeadlineContext.Scope ignored = RequestDeadlineContext.limit(totalTimeoutMs)) {
        RuleExternalDatasource datasource = invocationDatasource(apiConfig);
        if (datasource == null) {
            throw new IllegalArgumentException("外数数据源不存在");
        }
        if (datasource.getStatus() != null && !Integer.valueOf(1).equals(datasource.getStatus())) {
            throw new IllegalArgumentException("外数数据源未启用");
        }
        var caller = VariableResolveOptions.currentProjectAuthContext();
        if (caller != null && caller.isInstitutionAccess()
                && !caller.allowsDependency(datasource.getScope(), datasource.getProjectId()))
            throw new IllegalArgumentException("外数接口不可用");
        int retryCount = configuredRetryLimit(apiConfig);
        int retryIntervalMs = apiConfig.getRetryIntervalMs() == null ? 0 : Math.max(apiConfig.getRetryIntervalMs(), 0);
        // 内部规则结果受试运行/回放/历史时点限制影响，不得与正式请求共用缓存或 single-flight。
        if (isRuleEngineDatasource(datasource) && !com.hengshucredit.rule.core.engine.RequestContext
                .SourceExecutionPolicy.DEFAULT.equals(com.hengshucredit.rule.core.engine.RuntimeContextBridge
                        .currentContext().sourceExecutionPolicy())) useResponseCache = false;
        int responseCacheSeconds = useResponseCache && apiConfig.getResponseCacheSeconds() != null
                ? Math.max(apiConfig.getResponseCacheSeconds(), 0) : 0;
        Map<String, Object> invokeParams = normalizeRequestParams(params);
        String configuredKey = responseCacheSeconds > 0
                ? buildResponseCacheKey(apiConfig.getId(), apiConfig.getCacheKeyConfig(), invokeParams) : null;
        String cacheIdentity = plan.responseCacheIdentity();
        if (caller != null && caller.isInstitutionAccess())
            cacheIdentity = "INSTITUTION:" + caller.getInstitutionId() + ":" + caller.getAuthId()
                    + ":PROJECT:" + caller.getExecutionProjectId() + ":" + cacheIdentity;
        String responseCacheKey = configuredKey == null ? null : apiConfig.getId() + ":" + sha256(cacheIdentity + ":" + configuredKey);
        ExternalApiResponseCache.Lookup cachedResponse = responseCacheKey == null
                ? null : externalApiResponseCache.get(apiConfig, responseCacheKey);
        long start = System.currentTimeMillis();
        InvokeTrace trace = new InvokeTrace();
        trace.stepBilling = ExternalApiStepBilling.from(JSON.parseObject(apiConfig.getBillingCondition()));
        trace.progress = persist;
        trace.pendingAsync = pendingAsync == null ? null : new LinkedHashMap<>(pendingAsync);
        if (pendingAsync != null && "WORKFLOW".equalsIgnoreCase(String.valueOf(pendingAsync.get("kind")))) {
            trace.workflowResume = new LinkedHashMap<>(pendingAsync);
            // A polling transport failure cannot erase a ticket received in an earlier attempt.
            trace.workflowPending = new LinkedHashMap<>(pendingAsync);
            if (trace.stepBilling != null && pendingAsync.get("stepBilled") instanceof Boolean billed) {
                trace.stepBillingProcessed = true;
                trace.billed = billed;
            }
        }
        Object resumedCallId = pendingAsync == null ? null : pendingAsync.get("callId");
        trace.callId = resumedCallId == null || String.valueOf(resumedCallId).isBlank()
                ? UUID.randomUUID().toString() : String.valueOf(resumedCallId);
            trace.providerKey = providerKey;
            var spec = providerKey == null ? null : ExternalApiRequestPlan.specification(apiConfig);
            trace.checkProviderEndpoint =
                    providerKey != null
                            && (spec == null
                                    || !Boolean.TRUE.equals(spec.get("providerIdempotency")));
            if (providerKey != null) trace.callId = providerKey;
        if (ExternalApiTrialContext.current() != null) trace.callId = ExternalApiTrialContext.current().callId(apiConfig.getId());
        trace.apiConfigId = apiConfig.getId();
        trace.resumed = pendingAsync != null;
        apiConfig.setExecutionCallId(trace.callId);
        trace.requestParams = invokeParams;
        if (apiConfig.isBillingSuppressed()) {
            Map<String, Object> loggedParams = new LinkedHashMap<>();
            loggedParams.put("fields", invokeParams.get("__apiFields"));
            if (invokeParams.get("steps") instanceof Map<?, ?> earlier) loggedParams.put("priorStepIds", new ArrayList<>(earlier.keySet()));
            trace.requestParams = loggedParams;
        }
        trace.rootInput = com.hengshucredit.rule.core.engine.RuntimeContextBridge.currentContext().rootInput();
        trace.cacheKey = responseCacheKey;
        trace.cacheStatus = responseCacheSeconds <= 0 ? "DISABLED"
                : responseCacheKey == null ? "CACHE_KEY_INCOMPLETE" : "MISS";
        if (runtimeTraceService != null) {
            trace.runtimeTrace = runtimeTraceService.startModule(
                    "DATASOURCE", datasource.getProjectId(), ExternalApiTrialContext.resourceId(apiConfig.getId()), apiConfig.getApiCode());
        }
        Map<String, Object> rootInputStep = new LinkedHashMap<>();
        rootInputStep.put("rootRequestBody", trace.rootInput);
        rootInputStep.put("apiRequestParams", trace.requestParams);
        recordTraceStep(trace, "REQUEST_INPUT", "规则请求入参", "SUCCESS",
                rootInputStep, null, null);
        if (cachedResponse != null && !cachedResponse.isStale()) {
            trace.cacheStatus = "HIT";
            Map<String, Object> cached = copyCachedResponse(cachedResponse.getResponse(), true, false, 0);
            restoreCachedTrace(cached, trace);
            // 当前调用没有再次访问供应商，也不应沿用上一次调用的计费状态。
            trace.billed = false;
            if (ExternalApiRequestPlan.specification(apiConfig) != null
                    && !Boolean.TRUE.equals(cached.get("responseMapped"))) {
                cached = assembleResponse(apiConfig, cached, invokeParams);
                cached.put("responseMapped", true);
                recordTraceStep(trace, "RESPONSE_MAPPING", "组装缓存响应结果", "SUCCESS", null,
                        cached.get("body"), apiConfig.getId());
            }
            attachExternalCall(cached, trace);
            logDatasourceCall(apiConfig, datasource, trace, true, cached, null, 0);
            return cached;
        }
        Exception lastError = null;
        boolean filesPrepared = false;
        for (int i = 0; i <= retryCount; i++) {
            try {
                if (!filesPrepared) {
                    var fileInputs = ExternalApiFileInputs.prepare(apiConfig, invokeParams, false);
                    invokeParams.putAll(fileInputs.params());
                    filesPrepared = true;
                    if (!fileInputs.files().isEmpty()) recordTraceStep(trace, "FILE_INPUT", "请求文件校验与编码", "SUCCESS", null, fileInputs.files(), apiConfig.getId());
                }
                Map<String, Object> result;
                if (responseCacheKey == null) {
                    result = invokeAndRecord(apiConfig, datasource, invokeParams, trace, start, responseCacheSeconds > 0);
                } else {
                    var loaded = externalApiResponseCache.singleFlight(apiConfig, responseCacheKey,
                            () -> invokeAndRecord(apiConfig, datasource, invokeParams, trace, start, true));
                    result = loaded.getResponse();
                    if (loaded.isShared()) {
                        trace.cacheStatus = "COALESCED";
                        restoreTraceMetadata(result, trace);
                        trace.billed = false;
                        result.put("cacheStatus", trace.cacheStatus);
                        result.put("costTimeMs", System.currentTimeMillis() - start);
                        attachExternalCall(result, trace);
                    }
                }
                logDatasourceCall(apiConfig, datasource, trace, true, result, null, System.currentTimeMillis() - start);
                return result;
            } catch (Exception e) {
                if (e instanceof BillingPersistenceException billingFailure) throw billingFailure;
                if (e instanceof ExternalApiTrialContext.Stopped stopped) throw stopped;
                if (e instanceof RuleRuntimeCallLogService.HistoryLogWriteException historyFailure) throw historyFailure;
                lastError = e;
                if (e instanceof ExternalApiFileInputs.FileInputException) {
                    recordTraceStep(trace, "FILE_INPUT", "请求文件校验与编码", "FAILED", null, Map.of("errorMessage", e.getMessage()), apiConfig.getId());
                    break;
                }
                if (trace.progress != null && trace.requestIssued && trace.pendingAsyncSnapshot() == null
                        && (trace.responseStatus == null || trace.responseStatus / 100 == 2
                        && findCause(e, BusinessResponseException.class) == null)) {
                    // Transport ambiguity or local post-processing failure cannot authorize another paid request.
                    throw new ApiInvokeException("外数已发送，结果需核实，已保留原调用", e, responseCacheSeconds > 0,
                            trace.cacheStatus, true, null, apiConfig.getExceptionStrategy(), true);
                }
                RuleExternalApiConfig retryPolicy = retryPolicy(apiConfig, trace, e);
                if (e instanceof TokenRefreshRejectedException
                        || e instanceof ExternalApiGuardRegistry.RejectedException
                        || e instanceof ExternalApiCircuitBreakerRegistry.OpenException
                        || e instanceof ApiHttpClientRegistry.PoolBusyException) {
                    break;
                }
                if ("ASYNC".equals(apiConfig.getRequestMode())
                        || trace.progress != null && trace.requestIssued && trace.responseStatus == null
                        || !retryAllowedForMethod(retryPolicy)
                        || i >= (retryPolicy.getRetryCount() == null ? 0 : retryPolicy.getRetryCount())
                        || retryPolicy == apiConfig && !shouldRetry(retryPolicy, e)) {
                    break;
                }
                int retryDelayMs = retryDelayMs(retryPolicy,
                        retryPolicy.getRetryIntervalMs() == null ? retryIntervalMs : retryPolicy.getRetryIntervalMs(), i);
                if (retryDelayMs > 0) {
                    try {
                        int remaining = RequestDeadlineContext.remainingMillis();
                        if (remaining == 0) {
                            break;
                        }
                        Thread.sleep(Math.min(retryDelayMs, remaining));
                    } catch (InterruptedException interruptedException) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }
        long cost = System.currentTimeMillis() - start;
        String message = lastError == null ? "调用失败" : lastError.getMessage();
        // 子步骤尚未发送时的本地预算耗尽交给工作流保存检查点，不能被业务异常策略吞成失败结果。
        if (ExternalApiTrialContext.current() != null && !trace.workflow
                && !java.util.Objects.equals(apiConfig.getId(), ExternalApiTrialContext.current().rootIdentity)
                && RequestDeadlineContext.isDeadlineExceeded(lastError)) {
            ApiInvokeException deadlineFailure = new ApiInvokeException(message, lastError,
                    responseCacheSeconds > 0, trace.cacheStatus, trace.requestIssued && trace.responseStatus == null,
                    null, apiConfig.getExceptionStrategy(), trace.requestIssued);
            if (Boolean.FALSE.equals(deadlineFailure.getRequestIssued()) && !deadlineFailure.isUnknown()) {
                logDatasourceCall(apiConfig, datasource, trace, false, null, message, cost);
                throw deadlineFailure;
            }
        }
        if ("USE_CACHE".equals(apiConfig.getExceptionStrategy()) && cachedResponse != null) {
            trace.cacheStatus = "STALE";
            Map<String, Object> cached = copyCachedResponse(cachedResponse.getResponse(), true, true, cost);
            restoreCachedTrace(cached, trace);
            cached.put("sourceOutcome", failureOutcome(lastError));
            cached.put("fallback", true);
            attachExternalCall(cached, trace);
            logDatasourceCall(apiConfig, datasource, trace, true, cached, message, cost);
            return cached;
        }
        if (trace.stepBilling == null && !apiConfig.isBillingSuppressed() && billingService != null && shouldRecordFailedBilling(apiConfig, trace)) {
            try { trace.billed = recordInvocationBilling(apiConfig, datasource, false, cost, message); }
            catch (RuntimeException failure) { throw billingFailure(apiConfig, datasource, trace, null, failure, cost); }
        }
        if (lastError instanceof ExternalApiWorkflow.CallbackRejected) {
            logDatasourceCall(apiConfig, datasource, trace, false, null, message, cost);
            throw new ApiInvokeException(message, lastError, responseCacheSeconds > 0, trace.cacheStatus, false, null,
                    apiConfig.getExceptionStrategy(), trace.requestIssued);
        }
        if ((ExternalApiTrialContext.current() != null || trace.progress != null) && trace.pendingAsyncSnapshot() != null) {
            ExternalApiTrialContext.checkpoint(trace.pendingAsyncSnapshot());
            logDatasourceCall(apiConfig, datasource, trace, false, null, message, cost);
            throw new ApiInvokeException(message, lastError, false, trace.cacheStatus,
                    false, trace.pendingAsyncSnapshot(), apiConfig.getExceptionStrategy(), trace.requestIssued);
        }
        if ("RETURN_DEFAULT".equals(apiConfig.getExceptionStrategy())) {
            Map<String, Object> fallback = new LinkedHashMap<>();
            fallback.put("success", false);
            fallback.put("fallback", true);
            fallback.put("body", parseJsonOrRaw(apiConfig.getFallbackValue()));
            fallback.put("errorMessage", message);
            fallback.put("costTimeMs", cost);
            fallback.put("cacheConfigured", responseCacheSeconds > 0);
            fallback.put("cacheStatus", trace.cacheStatus);
            fallback.put("dataOrigin", "FALLBACK");
            fallback.put("sourceOutcome", failureOutcome(lastError));
            attachExternalCall(fallback, trace);
            logDatasourceCall(apiConfig, datasource, trace, false, fallback, message, cost);
            return fallback;
        }
        if (trace.pendingAsyncSnapshot() != null || trace.requestIssued && trace.responseStatus == null) {
            logDatasourceCall(apiConfig, datasource, trace, false, null, message, cost);
            throw new ApiInvokeException(message, lastError, responseCacheSeconds > 0, trace.cacheStatus,
                    trace.requestIssued && trace.responseStatus == null, trace.pendingAsyncSnapshot(),
                    apiConfig.getExceptionStrategy(), trace.requestIssued);
        }
        if (ExternalApiRequestPlan.specification(apiConfig) != null
                && !"WAIT".equalsIgnoreCase(apiConfig.getExceptionStrategy())) {
            Map<String, Object> failed = new LinkedHashMap<>();
            failed.put("success", false);
            failed.put("errorMessage", message);
            failed.put("sourceOutcome", failureOutcome(lastError));
            failed.put("exceptionStrategy", apiConfig.getExceptionStrategy());
            failed.put("costTimeMs", cost);
            failed.put("body", null);
            attachExternalCall(failed, trace);
            applyExceptionBranch(apiConfig, failed);
            logDatasourceCall(apiConfig, datasource, trace, false, failed, message, cost);
            return failed;
        }
        logDatasourceCall(apiConfig, datasource, trace, false, null, message, cost);
        throw new ApiInvokeException(message, lastError, responseCacheSeconds > 0, trace.cacheStatus,
                trace.requestIssued && trace.responseStatus == null, trace.pendingAsyncSnapshot(),
                apiConfig.getExceptionStrategy(), trace.requestIssued);
        }
    }

    /**
     * 保持业务字符串原样，同时收敛空容器和 Java 非有限浮点值。
     *
     * @param params 本次调用的业务参数，键为字段原名
     * @return 整理后供请求映射使用的参数
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> normalizeRequestParams(Map<String, Object> params) {
        Object normalized = MissingValueSemantics.normalize(params == null ? new HashMap<>() : params);
        if (normalized instanceof Map<?, ?> map) {
            return (Map<String, Object>) map;
        }
        return new LinkedHashMap<>();
    }

    /**
     * 用待验证配置测试供应商鉴权，可能向令牌服务发出请求。
     *
     * @param datasourceId 数据源主键
     * @param params 本次调用的业务参数，键为字段原名
     * @return 包含{@code authType}、{@code datasourceCode}、{@code success}、{@code message}等字段的映射
     */
    public Map<String, Object> testDatasourceAuth(Long datasourceId, Map<String, Object> params) {
        RuleExternalDatasource datasource = datasourceMapper.selectById(datasourceId);
        if (datasource == null) {
            throw new IllegalArgumentException("外数数据源不存在");
        }
        if (datasource.getStatus() != null && !Integer.valueOf(1).equals(datasource.getStatus())) {
            throw new IllegalArgumentException("外数数据源未启用");
        }
        String authType = firstText(datasource.getAuthType(), "NONE")
                .toUpperCase(Locale.ROOT);
        Map<String, Object> config = parseJsonMap(datasource.getAuthConfig());
        long start = System.currentTimeMillis();
        InvokeTrace trace = new InvokeTrace();
        trace.requestParams = params == null ? new HashMap<>() : params;
        try {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("authType", authType);
            result.put("datasourceCode", datasource.getDatasourceCode());
            if (!"TOKEN_API".equals(authType) && !"OAUTH2".equals(authType)) {
                result.put("success", true);
                result.put("message", "当前鉴权方式不需要请求 Token 接口");
                Map<String, String> paths = invocationPaths(datasource.getProjectId());
                ExternalApiAuthConfig.validate(datasource.getAuthConfig(), paths);
                result.put("configPreview", previewStaticAuthConfig(authType, config, params == null ? new HashMap<>() : params, paths));
                logDatasourceAuthTest(datasource, trace, true, result, null, System.currentTimeMillis() - start);
                return result;
            }
            Map<String, Object> tokenResult = requestTokenForTest(datasource, config,
                    params == null ? new HashMap<>() : params, trace);
            tokenResult.put("success", true);
            logDatasourceAuthTest(datasource, trace, true, tokenResult, null, System.currentTimeMillis() - start);
            return tokenResult;
        } catch (Exception e) {
            Map<String, Object> failed = new LinkedHashMap<>();
            failed.put("success", false);
            failed.put("errorMessage", e.getMessage());
            logDatasourceAuthTest(datasource, trace, false, failed, e.getMessage(), System.currentTimeMillis() - start);
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    /**
     * 只构造最终请求并脱敏返回，不访问令牌接口、外部 HTTP 地址或内部规则。
     *
     * @param apiConfig 外数接口配置
     * @param params 本次调用的业务参数，键为字段原名
     * @param previewToken 预览令牌
     * @return 包含{@code fileInputs}、{@code steps}、{@code networkCalled}、{@code method}等字段的映射
     */
    public Map<String, Object> previewRequest(RuleExternalApiConfig apiConfig, Map<String, Object> params,
                                              String previewToken) {
        if (apiConfig == null) {
            throw new IllegalArgumentException("API接口配置不能为空");
        }
        RuleExternalDatasource datasource = invocationDatasource(apiConfig);
        if (datasource == null) {
            throw new IllegalArgumentException("外数数据源不存在");
        }
        Map<String, Object> input = params == null ? new LinkedHashMap<>() : params;
        if (ExternalApiRequestPlan.specification(apiConfig) != null) {
            Map<String, String> paths = apiVariableService == null ? Map.of() : apiVariableService.buildRefScriptNameMap(datasource.getProjectId());
            ExternalApiRequestPlan plan = ExternalApiRequestPlan.prepare(selectRequestBranch(apiConfig, input), input, Map.of(), paths, datasource.getAuthConfig(), linkedRequestInputs(apiConfig));
            validateRequestPlan(plan);
            apiConfig = plan.config();
            input = plan.params();
        }
        Map<String, Object> result = new LinkedHashMap<>();
        var fileInputs = ExternalApiFileInputs.prepare(apiConfig, input, true);
        input = fileInputs.params();
        if (!fileInputs.files().isEmpty()) result.put("fileInputs", fileInputs.files());
        JSONObject workflow = ExternalApiRequestPlan.specification(apiConfig);
        if (workflow != null && workflow.getJSONArray("steps") != null && !workflow.getJSONArray("steps").isEmpty()) {
            Map<String, Object> context = new LinkedHashMap<>(input);
            context.put("input", input);
            Map<String, Object> steps = new LinkedHashMap<>();
            Map<String, Object> callbacks = new LinkedHashMap<>();
            context.put("steps", steps);
            context.put("callbacks", callbacks);
            for (Object raw : workflow.getJSONArray("steps")) {
                JSONObject step = JSON.parseObject(JSON.toJSONString(raw));
                if ("CALLBACK".equals(step.getString("type"))) callbacks.put(step.getString("id"), Map.of("url", step.getJSONObject("callback").getString("url").replace("${invocationId}", "PREVIEW_ONLY")));
            }
            for (Object raw : workflow.getJSONArray("steps")) {
                JSONObject step = JSON.parseObject(JSON.toJSONString(raw));
                Map<String, Object> preview = new LinkedHashMap<>();
                preview.put("type", step.getString("type"));
                preview.put("networkCalled", false);
                if ("HTTP".equals(step.getString("type"))) {
                    try {
                        ExternalApiRequestPlan plan = prepareWorkflowStep(apiConfig, step, context);
                        preview.put("request", previewRequest(plan.config(), plan.params(), previewToken));
                    } catch (IllegalArgumentException missingSample) {
                        preview.put("validationError", missingSample.getMessage());
                    }
                } else preview.put("callback", callbacks.get(step.getString("id")));
                Object sample = step.getOrDefault("responseSample", step.get("sample"));
                if (sample == null && step.getJSONArray("responseBranches") != null && !step.getJSONArray("responseBranches").isEmpty()) sample = step.getJSONArray("responseBranches").getJSONObject(0).get("sample");
                preview.put("body", sample);
                preview.put("response", Map.of("body", sample == null ? Map.of() : sample));
                preview.put("sampleOnly", true);
                steps.put(step.getString("id"), preview);
            }
            result.put("steps", steps);
            result.put("networkCalled", false);
            return result;
        }
        if (isRuleEngineDatasource(datasource)) {
            Map<String, Object> state = new LinkedHashMap<>();
            Map<String, Object> mapping = parseJsonMap(apiConfig.getRequestMapping());
            Object mapped = mapping.get("params");
            Map<String, Object> body = mapped == null ? new LinkedHashMap<>(input)
                    : parseNestedMap(resolveRequestMappingObject(mapped, input, requestNullPolicy(mapping)));
            body = requireScriptBodyMap(executeRequestScript(apiConfig, input, body,
                    new LinkedHashMap<>(), new LinkedHashMap<>(), state, previewToken,
                    apiConfig.getEndpointUrl(), "POST"));
            result.put("method", "POST");
            result.put("url", "rule-engine://local/" + firstText(mapping.get("ruleCode"),
                    apiConfig.getEndpointUrl(), apiConfig.getApiCode()));
            result.put("headers", new LinkedHashMap<>());
            result.put("query", new LinkedHashMap<>());
            result.put("body", maskSensitiveForPreview(body));
        } else {
            PreparedHttpRequest prepared = prepareHttpRequest(apiConfig, datasource, input, true, previewToken);
            result.put("method", prepared.method.name());
            result.put("url", prepared.baseUrl);
            result.put("contentType", prepared.headers.getContentType() == null
                    ? null : prepared.headers.getContentType().toString());
            result.put("headers", maskSensitiveForPreview(headersForScript(prepared.headers)));
            result.put("query", maskSensitiveForPreview(prepared.query));
            result.put("body", maskSensitiveForPreview(prepared.scriptBody));
        }
        result.put("networkCalled", false);
        return result;
    }

    /**
     * 根据接口身份与本次请求参数计算响应缓存键。调用入口见 {@code invokeSelected}。
     *
     * @param apiConfigId 外数接口配置主键
     * @param cacheKeyConfig 缓存键配置
     * @param params 本次调用的业务参数，键为字段原名，读取 {@code __apiAuthIdentity}等字段
     * @return 响应缓存键，无可用值时返回 null
     */
    String buildResponseCacheKey(Long apiConfigId, String cacheKeyConfig, Map<String, Object> params) {
        if (apiConfigId == null) {
            return null;
        }
        String prefix = apiConfigId + ":";
        if (params != null && params.get("__apiAuthIdentity") != null) prefix += params.get("__apiAuthIdentity") + ":";
        if (!hasText(cacheKeyConfig)) {
            return prefix + sha256(canonicalParams(params));
        }
        Map<String, Object> config = parseJsonMap(cacheKeyConfig);
        Object componentsObject = config.get("components");
        if (!(componentsObject instanceof Iterable)) {
            return null;
        }
        List<Object> values = new ArrayList<>();
        for (Object componentObject : (Iterable<?>) componentsObject) {
            String path;
            if (componentObject instanceof Map) {
                Map<String, Object> component = parseNestedMap(componentObject);
                path = firstText(component.get("path"), component.get("sourcePath"));
            } else {
                path = stringValue(componentObject);
            }
            if (!hasText(path)) {
                return null;
            }
            Object value = readPath(params, path);
            if (value == null || (value instanceof CharSequence && !hasText(String.valueOf(value)))) {
                return null;
            }
            values.add(value);
        }
        if (values.isEmpty()) {
            return null;
        }
        return prefix + sha256(JSON.toJSONString(values));
    }

    /**
     * 规则根执行内的 API 幂等键：优先使用配置的缓存键，否则对完整请求参数做摘要。
     *
     * @param apiConfigId 外数接口配置主键
     * @param params 本次调用的业务参数，键为字段原名
     * @return 调用缓存键
     */
    String invocationCacheKey(Long apiConfigId, Map<String, Object> params) {
        if (apiConfigId == null) {
            throw new IllegalArgumentException("API接口配置ID不能为空");
        }
        var frozen = FrozenExternalApiScope.forApi(apiConfigId);
        RuleExternalApiConfig config = frozen != null ? frozen.api(apiConfigId)
                : apiConfigMapper == null ? null : apiConfigMapper.selectById(apiConfigId);
        String configuredKey = config == null ? null
                : buildResponseCacheKey(apiConfigId, config.getCacheKeyConfig(), params);
        String key = configuredKey != null ? "API:" + configuredKey : "API:" + apiConfigId + ":PARAMS:" + sha256(canonicalParams(params));
        return frozen == null ? key : key + ":" + sha256(frozen.identity());
    }

    /**
     * 生成顺序稳定的请求参数表示。供 {@code invocationCacheKey} 使用。
     *
     * @param params 本次调用的业务参数，键为字段原名
     * @return 顺序稳定的请求参数表示
     */
    private String canonicalParams(Map<String, Object> params) {
        return JSON.toJSONString(canonicalize(params == null ? new LinkedHashMap<>() : params));
    }

    /**
     * 统一请求内容的比较表示。供 {@code canonicalParams} 使用。
     *
     * @param value 待处理的原值
     * @return 规范化
     */
    private Object canonicalize(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> sorted = new java.util.TreeMap<>();
            map.forEach((key, item) -> sorted.put(String.valueOf(key), canonicalize(item)));
            return sorted;
        }
        if (value instanceof Iterable<?> iterable) {
            List<Object> values = new ArrayList<>();
            for (Object item : iterable) values.add(canonicalize(item));
            if (value instanceof Set<?>) {
                values.sort((left, right) -> JSON.toJSONString(left).compareTo(JSON.toJSONString(right)));
            }
            return values;
        }
        if (value != null && value.getClass().isArray()) {
            List<Object> values = new ArrayList<>();
            for (int i = 0; i < Array.getLength(value); i++) {
                values.add(canonicalize(Array.get(value, i)));
            }
            return values;
        }
        return value;
    }

    /**
     * 计算输入内容的SHA-256摘要。
     *
     * @param value 待处理的原值
     * @return 计算所得的SHA-256摘要
     * @throws IllegalStateException 当前运行环境不支持 SHA-256
     */
    private String sha256(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder(hash.length * 2);
            for (byte item : hash) {
                result.append(String.format("%02x", item & 0xff));
            }
            return result.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("当前运行环境不支持 SHA-256", e);
        }
    }

    /**
     * 复制缓存中的供应商响应，避免后续映射改写共享数据。调用入口见 {@code invokeSelected}。
     *
     * @param cached 先前命中的缓存记录
     * @param hit 是否命中
     * @param stale 是否过期
     * @param costTimeMs 本次调用耗时，单位为毫秒
     * @return 包含{@code cached}、{@code cacheStale}、{@code costTimeMs}、{@code cacheConfigured}等字段的映射
     */
    Map<String, Object> copyCachedResponse(Map<String, Object> cached, boolean hit, boolean stale, long costTimeMs) {
        Map<String, Object> response = copyResponse(cached);
        response.put("cached", hit);
        response.put("cacheStale", stale);
        response.put("costTimeMs", costTimeMs);
        response.put("cacheConfigured", true);
        response.put("cacheStatus", stale ? "STALE" : (hit ? "HIT" : "MISS"));
        response.put("dataOrigin", stale ? "STALE_CACHE" : (hit ? "CACHE" : "LIVE"));
        return response;
    }

    /**
     * 将缓存调用的追踪字段还原到本次执行中。供 {@code invokeSelected} 使用。
     *
     * @param cached 先前命中的缓存记录
     * @param trace 当前追踪信息
     */
    private void restoreCachedTrace(Map<String, Object> cached, InvokeTrace trace) {
        if (cached == null || trace == null) return;
        restoreTraceMetadata(cached, trace);
        Map<String, Object> cacheStepInput = new LinkedHashMap<>();
        cacheStepInput.put("cacheStatus", trace.cacheStatus);
        recordTraceStep(trace, "CACHE_RESULT", "缓存返回外数结果", "SUCCESS",
                cacheStepInput, maskSensitiveForLog(trace.responseBody), null);
    }

    /**
     * 将已保存的调用信息还原到追踪中。供 {@code invokeSelected} 使用。
     *
     * @param cached 先前命中的缓存记录
     * @param trace 当前追踪信息
     */
    private void restoreTraceMetadata(Map<String, Object> cached, InvokeTrace trace) {
        if (cached == null || trace == null) return;
        trace.responseBody = cached.get("body");
        Object rawRequest = cached.get("rawRequestBody");
        trace.rawRequestBody = rawRequest == null ? null : String.valueOf(rawRequest);
        Object requestMetadata = cached.get("rawRequestMetadata");
        if (requestMetadata instanceof Map) {
            trace.rawRequestMetadata = copyStringKeyedMap(requestMetadata);
        }
        Object raw = cached.get("rawResponseBody");
        trace.rawResponseBody = raw == null && !cached.containsKey("rawResponseMetadata")
                ? rawPayload(cached.get("body")) : stringOrNull(raw);
        trace.originalRequestBody = stringOrNull(cached.get("originalRequestBody"));
        trace.originalResponseBody = stringOrNull(cached.get("originalResponseBody"));
        Object responseMetadata = cached.get("rawResponseMetadata");
        if (responseMetadata instanceof Map) {
            trace.rawResponseMetadata = copyStringKeyedMap(responseMetadata);
        }
        Object externalCall = cached.get("externalCall");
        if (externalCall instanceof Map) {
            Object request = ((Map<?, ?>) externalCall).get("request");
            if (request instanceof Map) {
                Map<?, ?> requestMap = (Map<?, ?>) request;
                trace.requestMethod = stringOrNull(requestMap.get("method"));
                trace.requestUrl = stringOrNull(requestMap.get("url"));
                Object headers = requestMap.get("headers");
                if (headers instanceof Map) trace.requestHeaders = copyStringKeyedMap(headers);
                trace.requestParams = requestMap.get("params");
                trace.requestBody = requestMap.get("body");
            }
        }
        Object status = cached.get("httpStatus");
        if (!(status instanceof Number)) status = cached.get("responseStatus");
        if (status instanceof Number) trace.responseStatus = ((Number) status).intValue();
        if (trace.responseStatus == null && externalCall instanceof Map) {
            Object externalStatus = ((Map<?, ?>) externalCall).get("responseStatus");
            if (externalStatus instanceof Number) trace.responseStatus = ((Number) externalStatus).intValue();
        }
    }

    /**
     * 复制以字符串为键的响应对象。供 {@code restoreTraceMetadata} 使用。
     *
     * @param value 待处理的原值
     * @return 键已转换为字符串的响应副本
     */
    private Map<String, Object> copyStringKeyedMap(Object value) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (!(value instanceof Map<?, ?> raw)) return result;
        for (Map.Entry<?, ?> entry : raw.entrySet()) {
            if (entry.getKey() != null) result.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        return result;
    }

    /**
     * 根据失败原因确定本次请求的处理结论。供 {@code invokeSelected} 使用。
     *
     * @param error 捕获的{@code Throwable}，用于保留原始失败原因
     * @return 失败处理结果
     */
    private String failureOutcome(Throwable error) {
        Throwable current = error;
        while (current != null) {
            String className = current.getClass().getSimpleName().toLowerCase();
            String message = current.getMessage();
            if (className.contains("timeout") || (message != null
                    && (message.toLowerCase().contains("timeout") || message.contains("超时")))) {
                return "TIMEOUT";
            }
            current = current.getCause();
        }
        return "ERROR";
    }

    /**
     * 根据调用结果及重试配置决定是否再次发送。供 {@code invokeSelected} 使用。
     *
     * @param apiConfig 外数接口配置
     * @param error 捕获的{@code Throwable}，用于保留原始失败原因
     * @return 根据调用结果及重试配置决定是否再次发送
     */
    private boolean shouldRetry(RuleExternalApiConfig apiConfig, Throwable error) {
        BusinessResponseException businessError = findCause(error, BusinessResponseException.class);
        if (businessError != null) {
            return businessError.isRetryable();
        }
        HttpStatusCodeException statusError = findCause(error, HttpStatusCodeException.class);
        if (statusError != null) {
            return retryStatusCodes(apiConfig.getRetryStatusCodes()).contains(statusError.getStatusCode().value());
        }
        if (isTimeoutError(error)) {
            return Integer.valueOf(1).equals(apiConfig.getRetryOnTimeout());
        }
        return !Integer.valueOf(0).equals(apiConfig.getRetryOnConnectionError())
                && (findCause(error, ResourceAccessException.class) != null
                || findCause(error, IOException.class) != null);
    }

    /**
     * 检查当前HTTP方法是否允许自动重试。供 {@code invokeHttp} 使用。
     *
     * @param apiConfig 外数接口配置
     * @return 当前HTTP方法是否允许自动重试
     */
    private boolean retryAllowedForMethod(RuleExternalApiConfig apiConfig) {
        String method = firstText(apiConfig == null ? null : apiConfig.getRequestMethod(), "POST")
                .toUpperCase(Locale.ROOT);
        if (Set.of("GET", "HEAD", "OPTIONS").contains(method)) {
            return true;
        }
        return Integer.valueOf(1).equals(apiConfig.getRetryNonIdempotent());
    }

    /**
     * 读取允许重试的HTTP状态码。供 {@code shouldRetry} 使用。
     *
     * @param configured 已配置
     * @return 允许重试的HTTP状态码集合
     */
    private Set<Integer> retryStatusCodes(String configured) {
        String value = hasText(configured) ? configured : "502,503,504";
        Set<Integer> result = new HashSet<>();
        for (String item : value.split(",")) {
            try {
                int status = Integer.parseInt(item.trim());
                if (status >= 100 && status <= 599) result.add(status);
            } catch (NumberFormatException ignored) {
                // Invalid items are ignored; save-time validation prevents new invalid configurations.
            }
        }
        return result;
    }

    /**
     * 计算下一次尝试前的等待毫秒数。供 {@code invokeSelected} 使用。
     *
     * @param apiConfig 外数接口配置
     * @param baseIntervalMs 基础间隔，单位为毫秒
     * @param attemptIndex 尝试索引
     * @return 下一次尝试前的等待毫秒数
     */
    private int retryDelayMs(RuleExternalApiConfig apiConfig, int baseIntervalMs, int attemptIndex) {
        double multiplier = apiConfig.getRetryBackoffMultiplier() == null
                ? 2D : Math.max(1D, apiConfig.getRetryBackoffMultiplier().doubleValue());
        int maxInterval = apiConfig.getRetryMaxIntervalMs() == null
                ? 1000 : Math.max(0, apiConfig.getRetryMaxIntervalMs());
        long exponential = Math.round(Math.max(0, baseIntervalMs) * Math.pow(multiplier, attemptIndex));
        long bounded = Math.min(maxInterval, exponential);
        int jitterBound = (int) Math.min(100L, bounded / 5L);
        long withJitter = bounded + (jitterBound <= 0 ? 0 : ThreadLocalRandom.current().nextInt(jitterBound + 1));
        return (int) Math.min(maxInterval, withJitter);
    }

    /**
     * 判断异常链中是否有超时信号。供 {@code shouldRetry} 使用。
     *
     * @param error 捕获的{@code Throwable}，用于保留原始失败原因
     * @return 异常链中是否有超时信号
     */
    private boolean isTimeoutError(Throwable error) {
        Throwable current = error;
        while (current != null) {
            String name = current.getClass().getSimpleName().toLowerCase();
            String message = current.getMessage();
            if (name.contains("timeout") || (message != null && message.toLowerCase().contains("timed out"))) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    /**
     * 沿异常链查找指定类型的失败。供 {@code shouldRetry} 使用。
     *
     * @param <T> 调用方约定的返回值类型
     * @param error 捕获的{@code Throwable}，用于保留原始失败原因
     * @param type 用于选择处理分支的类型
     * @return 命中的原始异常，未找到时返回null
     */
    private <T extends Throwable> T findCause(Throwable error, Class<T> type) {
        Throwable current = error;
        while (current != null) {
            if (type.isInstance(current)) return type.cast(current);
            current = current.getCause();
        }
        return null;
    }

    /**
     * 复制响应避免后续处理污染缓存。供 {@code billingFailure} 使用。
     *
     * @param response 本次响应的字段和值
     * @return 供本次规则使用的接口响应
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> copyResponse(Map<String, Object> response) {
        if (response == null) {
            return new LinkedHashMap<>();
        }
        return JSON.parseObject(com.hengshucredit.rule.server.artifact.CanonicalJson.write(response), LinkedHashMap.class);
    }

    /**
     * 完成组装、计费和缓存后才唤醒同一请求的等待方。
     *
     * @param apiConfig 外数接口配置
     * @param datasource 供应商连接与鉴权配置
     * @param invokeParams 调用参数
     * @param trace 当前追踪信息
     * @param start 起始
     * @param cacheConfigured 是否缓存已配置
     * @return 包含{@code costTimeMs}、{@code cached}、{@code cacheConfigured}、{@code cacheStatus}等字段的映射
     * @throws Exception 发送外数请求或处理供应商响应失败
     */
    private Map<String, Object> invokeAndRecord(RuleExternalApiConfig apiConfig, RuleExternalDatasource datasource,
                                                Map<String, Object> invokeParams, InvokeTrace trace, long start,
                                                boolean cacheConfigured) throws Exception {
        Map<String, Object> result = doInvoke(apiConfig, datasource, invokeParams, trace);
        // A received response must be receipted even if the HTTP caller has just exhausted its budget.
        if (trace.progress == null) RequestDeadlineContext.check();
        long cost = System.currentTimeMillis() - start;
        result.put("costTimeMs", cost);
        result.put("cached", false);
        result.put("cacheConfigured", cacheConfigured);
        result.put("cacheStatus", trace.cacheStatus);
        result.put("dataOrigin", "LIVE");
        result.put("sourceOutcome", !result.containsKey("success") || booleanValue(result.get("success"))
                ? "SUCCESS" : "ERROR");
        attachExternalCall(result, trace);
        if (ExternalApiRequestPlan.specification(apiConfig) != null) {
            Object mappingInput = result.get("body");
            result = assembleResponse(apiConfig, result, invokeParams);
            result.put("responseMapped", true);
            recordTraceStep(trace, "RESPONSE_MAPPING", "组装响应结果", "SUCCESS", mappingInput,
                    result.get("body"), apiConfig.getId());
        }
        if (trace.stepBilling == null && !apiConfig.isBillingSuppressed() && billingService != null && shouldRecordSuccessBilling(apiConfig, result)) {
            try { trace.billed = recordInvocationBilling(apiConfig, datasource, true, cost, null); }
            catch (RuntimeException failure) { throw billingFailure(apiConfig, datasource, trace, result, failure, cost); }
        }
        if (cacheConfigured && trace.cacheKey != null
                && (!result.containsKey("success") || booleanValue(result.get("success")))) {
            externalApiResponseCache.put(apiConfig, trace.cacheKey, result);
        }
        attachExternalCall(result, trace);
        return result;
    }

    /**
     * 完成外数请求的实际调用。供 {@code invokeAndRecord} 使用。
     *
     * @param apiConfig 外数接口配置
     * @param datasource 供应商连接与鉴权配置
     * @param params 本次调用的业务参数，键为字段原名
     * @param trace 当前追踪信息
     * @return 包含{@code authentication}、{@code exceptionConditionMatched}、{@code success}字段的映射
     * @throws Exception 发送外数请求或处理供应商响应失败
     */
    private Map<String, Object> doInvoke(RuleExternalApiConfig apiConfig, RuleExternalDatasource datasource,
                                         Map<String, Object> params, InvokeTrace trace) throws Exception {
        ExternalApiTrialContext.check();
        JSONObject execution = ExternalApiRequestPlan.specification(apiConfig);
        if (execution != null && execution.getJSONArray("steps") != null && !execution.getJSONArray("steps").isEmpty()) {
            trace.workflow = true;
            try {
                // 收到回执后的断点先于记账持久化。如果两者间进程退出，重放已保存回执，沿用原 callId 去重。
                if (trace.stepBilling != null && trace.workflowResume != null
                        && trace.workflowResume.get("results") instanceof Map<?,?> completed
                        && completed.get(trace.stepBilling.stepId()) instanceof Map<?,?> receipt
                        && !"SKIPPED".equals(receipt.get("status"))) {
                    billAcceptedStep(apiConfig, datasource, trace, trace.stepBilling.stepId(), copyMap(receipt));
                }
                Map<String, Object> result = ExternalApiWorkflow.execute(execution, params,
                        (step, context) -> invokeWorkflowStep(apiConfig, step, context, trace), callbackStore,
                        (condition, context) -> matchesResponseCondition(JSON.toJSONString(condition), context),
                        (step, response) -> {
                            billAcceptedStep(apiConfig, datasource, trace, step.getString("id"), response);
                            if ("CALLBACK".equals(step.getString("type"))) {
                                trace.workflowResults.put(step.getString("id"), response);
                                trace.responseBody = response.get("body");
                                String original = rawPayload(trace.responseBody);
                                var capture = capturePayload(apiConfig, "response", original, trace.responseBody, params);
                                trace.rawResponseBody = capture.capturedBody();
                                trace.rawResponseMetadata = capture.metadata();
                                trace.originalResponseBody = ExternalApiPayloadCapturePolicy.originalBody(apiConfig.getPayloadCaptureConfig(), "response", original, capture);
                                recordTraceStep(trace, "WORKFLOW_CALLBACK", step.getString("name"),
                                        Boolean.FALSE.equals(response.get("success")) ? "FAILED" : "SUCCESS",
                                        Map.of("stepId", step.getString("id")), response, apiConfig.getId());
                            }
                        }, trace.workflowResume, trace.progress == null ? null : point -> {
                            trace.workflowPending = point;
                            if (point.containsKey("blockedStepId")) {
                                trace.requestIssued = false;
                                trace.responseStatus = null;
                            }
                            trace.progress.accept(trace.pendingAsyncSnapshot());
                        });
                result.put("authentication", new ArrayList<>(authenticationCalls.get()));
                if (hasText(apiConfig.getExceptionCondition())
                        && matchesResponseCondition(apiConfig.getExceptionCondition(), result)) {
                    result.put("exceptionConditionMatched", true);
                    recordTraceStep(trace, "EXCEPTION_CONDITION", "接口异常条件命中", "FAILED",
                            apiConfig.getExceptionCondition(), result, apiConfig.getId());
                    boolean retryable = hasText(apiConfig.getRetryCondition())
                            && matchesResponseCondition(apiConfig.getRetryCondition(), result);
                    throw new BusinessResponseException("接口异常条件命中", retryable);
                }
                if (!matchesResponseCondition(apiConfig.getSuccessCondition(), result)) {
                    result.put("success", false);
                    boolean retryable = hasText(apiConfig.getRetryCondition())
                            && matchesResponseCondition(apiConfig.getRetryCondition(), result);
                    throw new BusinessResponseException(businessResponseMessage(result), retryable);
                }
                return result;
            } catch (ExternalApiWorkflow.PendingException pending) {
                trace.workflowPending = pending.toMap();
                throw pending;
            }
        }
        try (ExternalApiGuardRegistry.Permit ignored = externalApiGuardRegistry.acquire(apiConfig)) {
            ExternalApiCircuitBreakerRegistry.CircuitPermit circuitPermit;
            try {
                circuitPermit = circuitBreakerRegistry.acquire(apiConfig);
                trace.circuitState = circuitPermit.getState();
            } catch (ExternalApiCircuitBreakerRegistry.OpenException e) {
                trace.circuitState = e.getState();
                throw e;
            }
            try {
                Map<String, Object> result = doInvokeGuarded(apiConfig, datasource, params, trace);
                circuitPermit.success();
                return result;
            } catch (Exception e) {
                circuitPermit.failure();
                throw e;
            }
        }
    }

    /**
     * 调用多步外数流程中的一个步骤。供 {@code doInvoke} 使用。
     *
     * @param root 遍历的根节点
     * @param step 当前执行步骤
     * @param context 本次调用的上下文
     * @param trace 当前追踪信息
     * @return 供本次规则使用的接口响应
     * @throws ApiInvokeException 外数步骤
     */
    private Map<String, Object> invokeWorkflowStep(RuleExternalApiConfig root, JSONObject step,
                                                    Map<String, Object> context, InvokeTrace trace) {
        ExternalApiRequestPlan plan = prepareWorkflowStep(root, step, context);
        // The enclosing workflow alone owns durable step identities; propagate transport uncertainty to it.
        Map<String,Object> result;
        try {
            result = trace.progress == null ? invokePlanned(plan) : invokeCheckpointed(plan, null, ignored -> { });
        } catch (ApiInvokeException failure) {
            trace.requestIssued |= Boolean.TRUE.equals(failure.getRequestIssued());
            if (failure.isUnknown()) trace.responseStatus = null;
            throw failure;
        }
        restoreTraceMetadata(result, trace);
        if (result.get("authentication") instanceof Iterable<?> calls) {
            for (Object call : calls) authenticationCalls.get().add(parseNestedMap(call));
        }
        trace.requestIssued |= Boolean.TRUE.equals(ExternalApiRequestPlan.read(result, "status.requestIssued"));
        if (Boolean.TRUE.equals(ExternalApiRequestPlan.read(result, "status.circuitOpen"))) trace.circuitState = "OPEN";
        Object retries = ((Map<?, ?>) result.getOrDefault("status", Map.of())).get("retryCount");
        int retryCount = retries instanceof Number count ? count.intValue() : 0;
        trace.workflowRetryCount += retryCount;
        trace.providerAttemptNo += 1 + retryCount;
        Object httpStatus = ExternalApiRequestPlan.read(result, "status.httpStatus");
        trace.responseStatus = httpStatus instanceof Number number ? number.intValue() : null;
        trace.requestDetails = parseNestedMap(result.get("request"));
        trace.responseDetails = parseNestedMap(result.get("response"));
        trace.workflowResults.put(step.getString("id"), result);
        recordTraceStep(trace, "WORKFLOW_STEP", step.getString("name") == null ? step.getString("id") : step.getString("name"),
                Boolean.FALSE.equals(result.get("success")) ? "FAILED" : "SUCCESS", Map.of("stepId", step.getString("id")), result, plan.config().getId());
        if (Boolean.FALSE.equals(result.get("success")))
            throw new ApiInvokeException("外数步骤 " + step.getString("id") + " 失败: " + result.get("errorMessage"),
                    null, false, trace.cacheStatus, false, null, root.getExceptionStrategy(), trace.requestIssued);
        return result;
    }

    /**
     * 对已经受理的步骤记录对应费用。供 {@code doInvoke} 使用。
     *
     * @param api 当前接口配置
     * @param source 供应商连接与鉴权配置
     * @param trace 当前追踪信息
     * @param stepId 步骤标识
     * @param response 本次响应的字段和值
     */
    private void billAcceptedStep(RuleExternalApiConfig api, RuleExternalDatasource source, InvokeTrace trace,
                                  String stepId, Map<String,Object> response) {
        if (trace.stepBilling == null || !trace.stepBilling.stepId().equals(stepId) || trace.stepBillingProcessed) return;
        if (trace.stepBilling.charge(response)) {
            long cost = response.get("costTimeMs") instanceof Number n ? n.longValue() : 0L;
            try {
                trace.billed = recordInvocationBilling(api, source, true, cost, null);
            } catch (RuntimeException failure) {
                throw billingFailure(api, source, trace, response, failure, cost);
            }
        }
        trace.stepBillingProcessed = true;
        if (trace.progress != null && trace.workflowPending != null) trace.progress.accept(trace.pendingAsyncSnapshot());
    }

    /**
     * 从上一步结果和当前输入准备步骤请求。供 {@code previewRequest} 使用。
     *
     * @param root 遍历的根节点
     * @param step 当前执行步骤
     * @param context 本次调用的上下文
     * @return 外数接口请求方案
     */
    private ExternalApiRequestPlan prepareWorkflowStep(RuleExternalApiConfig root, JSONObject step, Map<String, Object> context) {
        Long linkedId = step.getLong("apiConfigId");
        RuleExternalApiConfig template = linkedId == null ? root : invocationApi(linkedId);
        if (template == null || template.getStatus() != null && template.getStatus() != 1) throw new IllegalArgumentException("步骤 API 不存在或已停用");
        RuleExternalDatasource rootSource = invocationDatasource(root);
        RuleExternalDatasource linkedSource = java.util.Objects.equals(template.getDatasourceId(), root.getDatasourceId())
                ? rootSource : invocationDatasource(template);
        if (linkedSource == null || linkedSource.getStatus() != null && linkedSource.getStatus() != 1
                || !"GLOBAL".equals(linkedSource.getScope()) && !java.util.Objects.equals(linkedSource.getProjectId(), rootSource.getProjectId())) {
            throw new IllegalArgumentException("步骤 API 不属于当前可用范围");
        }
        JSONObject config = JSON.parseObject(JSON.toJSONString(template));
        if (linkedId == null) {
            // The workflow's final response may have a completely different schema from its submit/poll responses.
            for (String condition : List.of("successCondition", "exceptionCondition", "retryCondition")) config.remove(condition);
        }
        for (String key : new String[]{"endpointUrl", "requestMethod", "contentType",
                "requestScript", "responseScript", "successCondition", "exceptionCondition", "retryCondition", "retryCount", "retryIntervalMs",
                "retryBackoffMultiplier", "retryMaxIntervalMs", "retryNonIdempotent", "retryStatusCodes", "retryOnTimeout", "retryOnConnectionError",
                "authMode", "authApiConfig", "timeoutMs"}) {
            if (step.containsKey(key)) config.put(key, step.get(key));
        }
        if ("API".equals(step.getString("authMode")) && step.getLong("authApiConfigId") != null) {
            RuleExternalApiConfig auth = invocationApi(step.getLong("authApiConfigId"));
            if (auth == null || auth.getStatus() != null && auth.getStatus() != 1) throw new IllegalArgumentException("关联鉴权 API 不可用");
            RuleExternalDatasource authSource = invocationDatasource(auth);
            if (authSource == null || !"GLOBAL".equals(authSource.getScope()) && !java.util.Objects.equals(authSource.getProjectId(), rootSource.getProjectId())) throw new IllegalArgumentException("鉴权 API 不属于当前可用范围");
            boolean inherit = auth.getAuthMode() == null || "INHERIT".equals(auth.getAuthMode());
            config.put("authMode", inherit ? authSource.getAuthType() : auth.getAuthMode());
            config.put("authApiConfig", inherit ? authSource.getAuthConfig() : auth.getAuthApiConfig());
            JSONObject authSettings = config.getString("authApiConfig") == null ? new JSONObject() : JSON.parseObject(config.getString("authApiConfig"));
            if (authSettings.getString("tokenUrl") != null) authSettings.put("tokenUrl", buildTokenUrl(authSource, authSettings.getString("tokenUrl")));
            config.put("authApiConfig", authSettings.toJSONString());
        } else if ("INHERIT".equals(step.getString("authMode"))) {
            boolean inherited = root.getAuthMode() == null || "INHERIT".equals(root.getAuthMode());
            config.put("authMode", inherited ? rootSource.getAuthType() : root.getAuthMode());
            config.put("authApiConfig", inherited ? rootSource.getAuthConfig() : root.getAuthApiConfig());
            JSONObject settings = config.getString("authApiConfig") == null ? new JSONObject() : JSON.parseObject(config.getString("authApiConfig"));
            if (settings.getString("tokenUrl") != null) settings.put("tokenUrl", buildTokenUrl(rootSource, settings.getString("tokenUrl")));
            config.put("authApiConfig", settings.toJSONString());
        }
        config.put("requestMode", "SYNC");
        if (ExternalApiExecutionConfig.hasCondition(step.get("successConditionTree"))) config.put("successCondition", step.getJSONObject("successConditionTree").toJSONString());
        if (ExternalApiExecutionConfig.hasCondition(step.get("exceptionConditionTree"))) config.put("exceptionCondition", step.getJSONObject("exceptionConditionTree").toJSONString());
        if (ExternalApiExecutionConfig.hasCondition(step.get("retryConditionTree"))) config.put("retryCondition", step.getJSONObject("retryConditionTree").toJSONString());
        config.put("billingSuppressed", true);
        // 子请求不单独结算，不能把父异步流程的计费步骤带入同步步骤的校验。
        if (ExternalApiStepBilling.from(JSON.parseObject(config.getString("billingCondition"))) != null) config.remove("billingCondition");
        config.put("responseMapping", null);
        JSONObject stageSpec = new JSONObject();
        stageSpec.put("version", 2);
        JSONObject linkedSpec = ExternalApiRequestPlan.specification(template);
        if (linkedId != null && linkedSpec != null) stageSpec.putAll(linkedSpec);
        stageSpec.remove("steps");
        if (step.getJSONArray("requestFields") != null && (!step.getJSONArray("requestFields").isEmpty() || linkedId == null)) stageSpec.put("requestFields", step.get("requestFields"));
        if (step.containsKey("responseBranches")) stageSpec.put("responseBranches", step.get("responseBranches"));
        config.put("executionConfig", stageSpec.toJSONString());
        RuleExternalApiConfig stage = config.toJavaObject(RuleExternalApiConfig.class);
        if (ExternalApiTrialContext.current() != null) stage.setId(ExternalApiTrialContext.current().stepIdentity(step.getString("id")));
        Map<String, String> paths = invocationPaths(rootSource.getProjectId());
        ExternalApiRequestPlan plan = ExternalApiRequestPlan.prepare(
                selectRequestBranch(stage, context), context, Map.of(), paths);
        validateRequestPlan(plan);
        return plan;
    }

    /**
     * 将供应商返回值和本次输入按接口的响应配置组织成规则可读的字段。调用入口见 {@code invokeSelected}。
     *
     * @param api 当前接口配置
     * @param response 本次响应的字段和值
     * @return 外数接口的响应字段和值
     */
    Map<String, Object> assembleResponse(RuleExternalApiConfig api, Map<String, Object> response) {
        return assembleResponse(api, response, Map.of());
    }

    /**
     * 将供应商返回值和本次输入按接口的响应配置组织成规则可读的字段。供 {@code invokeSelected} 使用。
     *
     * @param api 当前接口配置
     * @param response 本次响应的字段和值
     * @param input 供本次处理读取的输入字段，读取 {@code steps}、{@code callbacks}等字段
     * @return 包含{@code body}、{@code responseBranchId}字段的映射
     * @throws IllegalArgumentException 外数 API 必须配置 executionConfig
     */
    private Map<String, Object> assembleResponse(RuleExternalApiConfig api, Map<String, Object> response, Map<String, Object> input) {
        JSONObject spec = ExternalApiRequestPlan.specification(api);
        if (spec == null) throw new IllegalArgumentException("外数 API 必须配置 executionConfig");
        Map<String, Object> context = new LinkedHashMap<>(response);
        context.put("input", input.getOrDefault("input", input));
        if (api.isBillingSuppressed() && input.get("steps") instanceof Map<?, ?> prior) context.put("steps", prior);
        if (input.get("callbacks") != null) context.put("callbacks", input.get("callbacks"));
        if (spec.getJSONArray("responseBranches") != null) {
            for (Object raw : spec.getJSONArray("responseBranches")) {
                JSONObject branch = JSON.parseObject(JSON.toJSONString(raw));
                if (!matchesResponseCondition(JSON.toJSONString(branch.get("condition")), context)) continue;
                Object assembled = ExternalApiRequestPlan.evaluate(branch.get("value"), context, frozenExpressionPaths());
                if (!"VALUE".equals(branch.getString("mode")) && branch.getJSONArray("outputFields") != null) {
                    Map<String, Object> fields = new LinkedHashMap<>();
                    for (Object rawField : branch.getJSONArray("outputFields")) {
                        JSONObject field = JSON.parseObject(JSON.toJSONString(rawField));
                        ExternalApiRequestPlan.write(fields, field.getString("path"), ExternalApiRequestPlan.evaluate(field.get("value"), context, frozenExpressionPaths()));
                    }
                    assembled = fields;
                }
                String outputPath = branch.getString("outputPath");
                if ("VALUE".equals(branch.getString("mode")) && outputPath != null && !outputPath.isBlank()) {
                    Map<String, Object> mapped = new LinkedHashMap<>();
                    ExternalApiRequestPlan.write(mapped, outputPath, assembled);
                    assembled = mapped;
                }
                response.put("body", assembled);
                response.put("responseBranchId", branch.getString("id"));
                break;
            }
        }
        return response;
    }

    /**
     * 读取接口允许的最大重试次数。供 {@code invokeSelected} 使用。
     *
     * @param api 当前接口配置
     * @return 接口允许的最大重试次数
     */
    private int configuredRetryLimit(RuleExternalApiConfig api) {
        int limit = api.getRetryCount() == null ? 0 : api.getRetryCount();
        JSONObject spec = ExternalApiRequestPlan.specification(api);
        if (spec != null && spec.getJSONArray("retryBranches") != null) {
            for (Object raw : spec.getJSONArray("retryBranches")) {
                JSONObject branch = JSON.parseObject(JSON.toJSONString(raw));
                limit = Math.max(limit, branch.getIntValue("retryCount"));
            }
        }
        return Math.min(10, limit);
    }

    /**
     * 读取当前步骤适用的重试策略。供 {@code invokeSelected} 使用。
     *
     * @param api 当前接口配置
     * @param trace 当前追踪信息
     * @param error 捕获的{@code Exception}，用于保留原始失败原因
     * @return 外数接口配置
     */
    private RuleExternalApiConfig retryPolicy(RuleExternalApiConfig api, InvokeTrace trace, Exception error) {
        JSONObject spec = ExternalApiRequestPlan.specification(api);
        if (spec == null || spec.getJSONArray("retryBranches") == null) return api;
        Map<String, Object> context = new LinkedHashMap<>();
        context.put("response", trace.responseDetails);
        context.put("httpStatus", trace.responseStatus);
        context.put("body", trace.responseBody);
        context.put("errorMessage", error.getMessage());
        for (Object raw : spec.getJSONArray("retryBranches")) {
            JSONObject branch = JSON.parseObject(JSON.toJSONString(raw));
            if (!matchesResponseCondition(JSON.toJSONString(branch.get("condition")), context)) continue;
            JSONObject selected = JSON.parseObject(JSON.toJSONString(api));
            for (String key : new String[]{"retryCount", "retryIntervalMs", "retryBackoffMultiplier", "retryMaxIntervalMs", "retryOnTimeout", "retryOnConnectionError", "retryStatusCodes", "retryNonIdempotent"}) {
                if (branch.containsKey(key)) selected.put(key, branch.get(key));
            }
            return selected.toJavaObject(RuleExternalApiConfig.class);
        }
        return api;
    }

    /**
     * 根据失败分支配置生成替代结果或继续抛出异常。供 {@code invokeSelected} 使用。
     *
     * @param api 当前接口配置
     * @param response 本次响应的字段和值
     */
    private void applyExceptionBranch(RuleExternalApiConfig api, Map<String, Object> response) {
        JSONObject spec = ExternalApiRequestPlan.specification(api);
        if (spec == null || spec.getJSONArray("exceptionBranches") == null) return;
        for (Object raw : spec.getJSONArray("exceptionBranches")) {
            JSONObject branch = JSON.parseObject(JSON.toJSONString(raw));
            if (!matchesResponseCondition(JSON.toJSONString(branch.get("condition")), response)) continue;
            response.put("body", ExternalApiRequestPlan.evaluate(branch.get("value"), response, frozenExpressionPaths()));
            response.put("fallback", true);
            response.put("exceptionBranchId", branch.getString("id"));
            break;
        }
    }

    /**
     * 使用响应样本验证字段映射，供配置页面预览提取结果。
     *
     * @param api 当前接口配置
     * @param sample 样例
     * @return 包含{@code response}、{@code networkCalled}字段的映射
     */
    public Map<String, Object> previewResponse(RuleExternalApiConfig api, Map<String, Object> sample) {
        ExternalApiConfigValidator.validate(api);
        Map<String, Object> result = JSON.parseObject(JSON.toJSONString(sample));
        if (!result.containsKey("response")) {
            Map<String, Object> original = new LinkedHashMap<>(result);
            result.put("response", original);
        }
        result = assembleResponse(api, result);
        result.put("networkCalled", false);
        return result;
    }

    /**
     * 组装运行时请求数据。供 {@code invokeHttp} 使用。
     *
     * @param request 准备结果HTTP请求
     * @return 包含{@code url}、{@code method}、{@code headers}、{@code query}等字段的映射
     */
    private Map<String, Object> runtimeRequest(PreparedHttpRequest request) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("url", request.finalUrl);
        result.put("method", request.method.name());
        result.put("headers", headersForScript(request.headers));
        result.put("query", request.query);
        result.put("cookies", cookiesForScript(request.headers));
        result.put("body", request.scriptBody);
        MediaType contentType = request.headers.getContentType();
        result.put("contentType", contentType == null ? null : contentType.toString());
        result.put("form", contentType != null && (MediaType.APPLICATION_FORM_URLENCODED.includes(contentType)
                || MediaType.MULTIPART_FORM_DATA.includes(contentType)) ? request.scriptBody : null);
        result.put("json", contentType != null && MediaType.APPLICATION_JSON.includes(contentType) ? request.scriptBody : null);
        return result;
    }

    /**
     * 将本次请求的Cookie整理给脚本使用。供 {@code runtimeRequest} 使用。
     *
     * @param headers 请求或响应的头字段
     * @return 供受控脚本读取的请求字段
     */
    private Map<String, Object> cookiesForScript(HttpHeaders headers) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (headers == null) return result;
        String raw = headers.getFirst(HttpHeaders.COOKIE);
        if (!hasText(raw)) return result;
        for (String part : raw.split(";")) {
            int separator = part.indexOf('=');
            if (separator <= 0) continue;
            result.put(part.substring(0, separator).trim(), part.substring(separator + 1).trim());
        }
        return result;
    }

    /** 外数接口使用的鉴权记录。 */
    private final class AuthCapture implements AutoCloseable {
        private final List<Map<String, Object>> previous = authenticationCalls.get();
        /** 构造鉴权记录，供外数接口使用。 */
        private AuthCapture() { authenticationCalls.set(new ArrayList<>()); }
        /** 结束外数接口的使用，释放本次调用占用的资源。 */
        @Override public void close() {
            if (previous == null) authenticationCalls.remove();
            else authenticationCalls.set(previous);
        }
    }

    /**
     * 在限流和熔断许可范围内完成调用。供 {@code doInvoke} 使用。
     *
     * @param apiConfig 外数接口配置
     * @param datasource 供应商连接与鉴权配置
     * @param params 本次调用的业务参数，键为字段原名
     * @param trace 当前追踪信息
     * @return 包含{@code exceptionConditionMatched}、{@code success}字段的映射
     * @throws IllegalArgumentException 内部规则数据源不支持异步外数协议
     */
    private Map<String, Object> doInvokeGuarded(RuleExternalApiConfig apiConfig,
                                                RuleExternalDatasource datasource,
                                                Map<String, Object> params, InvokeTrace trace) throws Exception {
        String requestMode = apiConfig.getRequestMode() == null ? "SYNC"
                : apiConfig.getRequestMode().trim().toUpperCase(java.util.Locale.ROOT);
        if (isRuleEngineDatasource(datasource)) {
            if ("ASYNC".equals(requestMode)) {
                throw new IllegalArgumentException("内部规则数据源不支持异步外数协议");
            }
            Map<String, Object> result = doInvokeRuleEngine(apiConfig, datasource, params, trace);
            if (hasText(apiConfig.getExceptionCondition())
                    && matchesResponseCondition(apiConfig.getExceptionCondition(), result)) {
                result.put("exceptionConditionMatched", true);
                recordTraceStep(trace, "EXCEPTION_CONDITION", "接口异常条件命中", "FAILED",
                        apiConfig.getExceptionCondition(), result, apiConfig.getId());
                boolean retryable = hasText(apiConfig.getRetryCondition())
                        && matchesResponseCondition(apiConfig.getRetryCondition(), result);
                throw new BusinessResponseException("接口异常条件命中", retryable);
            }
            return result;
        }
        Map<String, Object> result;
        try {
            result = invokeHttp(apiConfig, datasource, params, trace);
        } catch (HttpStatusCodeException httpError) {
            Map<String, Object> errorResponse = errorResponse(httpError, trace);
            if (hasText(apiConfig.getExceptionCondition())
                    && matchesResponseCondition(apiConfig.getExceptionCondition(), errorResponse)) {
                errorResponse.put("exceptionConditionMatched", true);
                recordTraceStep(trace, "EXCEPTION_CONDITION", "接口异常条件命中", "FAILED",
                        apiConfig.getExceptionCondition(), errorResponse, apiConfig.getId());
                boolean retryable = hasText(apiConfig.getRetryCondition())
                        && matchesResponseCondition(apiConfig.getRetryCondition(), errorResponse);
                throw new BusinessResponseException("接口异常条件命中", retryable);
            }
            throw httpError;
        }
        if (hasText(apiConfig.getExceptionCondition())
                && matchesResponseCondition(apiConfig.getExceptionCondition(), result)) {
            result.put("exceptionConditionMatched", true);
            recordTraceStep(trace, "EXCEPTION_CONDITION", "接口异常条件命中", "FAILED",
                    apiConfig.getExceptionCondition(), result, apiConfig.getId());
            boolean retryable = hasText(apiConfig.getRetryCondition())
                    && matchesResponseCondition(apiConfig.getRetryCondition(), result);
            throw new BusinessResponseException("接口异常条件命中", retryable);
        }
        if (!matchesResponseCondition(apiConfig.getSuccessCondition(), result)) {
            result.put("success", false);
            boolean retryable = hasText(apiConfig.getRetryCondition())
                    && matchesResponseCondition(apiConfig.getRetryCondition(), result);
            throw new BusinessResponseException(businessResponseMessage(result), retryable);
        }
        return attachExternalCall(result, trace);
    }

    /**
     * 组装失败响应。供 {@code doInvokeGuarded} 使用。
     *
     * @param error 捕获的{@code HttpStatusCodeException}，用于保留原始失败原因
     * @param trace 当前追踪信息
     * @return 包含{@code success}、{@code httpStatus}、{@code body}、{@code response}等字段的映射
     */
    private Map<String, Object> errorResponse(HttpStatusCodeException error, InvokeTrace trace) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("success", false);
        result.put("httpStatus", error.getStatusCode().value());
        result.put("body", parseJsonOrRaw(error.getResponseBodyAsString()));
        result.put("response", trace == null || trace.responseDetails == null
                ? Map.of("httpStatus", error.getStatusCode().value(),
                "body", parseJsonOrRaw(error.getResponseBodyAsString())) : trace.responseDetails);
        result.put("errorMessage", error.getMessage());
        return result;
    }

    /**
     * 执行外部HTTP交互。供 {@code doInvokeGuarded} 使用。
     *
     * @param config 当前使用的接口或鉴权配置
     * @param datasource 供应商连接与鉴权配置
     * @param params 本次调用的业务参数，键为字段原名
     * @param trace 当前追踪信息
     * @return 包含{@code httpStatus}、{@code headers}、{@code body}、{@code response}等字段的映射
     * @throws Exception 发送外数请求或处理供应商响应失败
     */
    private Map<String, Object> invokeHttp(RuleExternalApiConfig config, RuleExternalDatasource datasource,
                                          Map<String, Object> params, InvokeTrace trace) throws Exception {
        boolean refresh = false;
        while (true) {
            ExternalApiTrialContext.check();
            RequestDeadlineContext.check();
            PreparedHttpRequest prepared = prepareHttpRequest(config, datasource, params, false, null, refresh);
            ExternalApiTrialContext.check();
            trace.requestDetails = runtimeRequest(prepared);
            updateRequestTrace(config, trace, prepared);
            ResponseEntity<String> response;
            HttpStatusCodeException httpError = null;
            try (var span = ServiceTrace.order(null, null)) {
                response = exchangeHttp(config, datasource, prepared, effectiveTimeout(config.getTimeoutMs()), trace);
            } catch (HttpStatusCodeException error) {
                recordHttpError(trace, error);
                httpError = error;
                response = new ResponseEntity<>(error.getResponseBodyAsString(), error.getResponseHeaders(), error.getStatusCode());
            }
            ExternalApiPayloadCapturePolicy.Capture originalResponseCapture = capturePayload(
                    config, "response", response.getBody(), null, params);
            trace.originalResponseBody = ExternalApiPayloadCapturePolicy.originalBody(
                    config.getPayloadCaptureConfig(), "response", response.getBody(), originalResponseCapture);
            trace.rawResponseBody = originalResponseCapture.capturedBody();
            trace.rawResponseMetadata = originalResponseCapture.metadata();
            Map<String, Object> envelope = new LinkedHashMap<>();
            envelope.put("httpStatus", response.getStatusCode().value());
            envelope.put("headers", headersForScript(response.getHeaders()));
            envelope.put("body", MissingValueSemantics.normalize(parseJsonOrRaw(response.getBody())));
            Map<String, Object> providerResponse = new LinkedHashMap<>();
            providerResponse.put("httpStatus", response.getStatusCode().value());
            providerResponse.put("headers", headersForScript(response.getHeaders()));
            providerResponse.put("body", parseJsonOrRaw(response.getBody()));
            providerResponse.put("text", response.getBody());
            trace.responseDetails = providerResponse;
            trace.requestDetails = runtimeRequest(prepared);
            envelope.put("response", providerResponse);
            envelope.put("request", trace.requestDetails);
            if (prepared.tokenCacheKey != null && shouldRefreshToken(config, envelope)) {
                // exchangeHttp verified the endpoint and sent this persisted key on the first attempt.
                // A rejected token must not poison later orders even when this POST cannot be replayed.
                if (trace.tokenRefreshAttempted || (trace.providerKey == null && !retryAllowedForMethod(config))) {
                    externalTokenCache.invalidate(prepared.tokenCacheKey);
                    throw new TokenRefreshRejectedException(httpError);
                }
                trace.tokenRefreshAttempted = true;
                refresh = true;
                continue;
            }
            if (httpError != null) throw httpError;
            Object body;
            try {
                body = executeResponseScript(config, params, envelope.get("body"), response.getBody(),
                        response.getStatusCode().value(), response.getHeaders(), prepared.state);
            } catch (RuntimeException scriptError) {
                recordTraceStep(trace, "RESPONSE_PROCESSING", "响应脚本处理", "FAILED",
                        envelope.get("body"), Map.of("errorMessage", scriptError.getMessage()), config.getId());
                throw scriptError;
            }
            envelope.put("body", body);
            envelope.put("success", response.getStatusCode().is2xxSuccessful());
            trace.responseStatus = response.getStatusCode().value();
            trace.responseBody = body;
            trace.processedResponseBody = prepared.state.containsKey("logResponseBody")
                    ? prepared.state.get("logResponseBody") : body;
            ExternalApiPayloadCapturePolicy.Capture processedResponseCapture = capturePayload(
                    config, "response", response.getBody(), trace.processedResponseBody, params);
            trace.rawResponseBody = processedResponseCapture.capturedBody();
            trace.rawResponseMetadata = processedResponseCapture.metadata();
            trace.originalResponseBody = ExternalApiPayloadCapturePolicy.originalBody(
                    config.getPayloadCaptureConfig(), "response", response.getBody(), processedResponseCapture);
            if (hasText(config.getResponseScript())
                    || prepared.state.containsKey("logResponseBody")) {
                recordTraceStep(trace, "RESPONSE_PROCESSING", "响应脚本与映射结果", "SUCCESS",
                        trace.processedResponseBody, body, config.getId());
            }
            return envelope;
        }
    }

    /**
     * 在当前调用剩余时间内等待下一次尝试。
     *
     * @param millis 毫秒
     * @throws Exception 发送外数请求或处理供应商响应失败
     */
    private void waitWithinDeadline(int millis) throws Exception {
        ExternalApiTrialContext.check();
        RequestDeadlineContext.check();
        try {
            Thread.sleep(Math.min(millis, RequestDeadlineContext.remainingMillis()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw e;
        }
        RequestDeadlineContext.check();
    }

    /**
     * 提取供应商返回的业务错误说明。供 {@code doInvoke} 使用。
     *
     * @param response 本次响应的字段和值
     * @return 供应商返回的业务错误说明
     */
    private String businessResponseMessage(Map<String, Object> response) {
        Object body = response == null ? null : response.get("body");
        if (!(body instanceof Map)) {
            return "供应商业务响应未满足成功条件";
        }
        Map<?, ?> bodyMap = (Map<?, ?>) body;
        Object code = bodyMap.containsKey("response_code")
                ? bodyMap.get("response_code") : bodyMap.get("code");
        Object message = bodyMap.containsKey("message")
                ? bodyMap.get("message") : bodyMap.get("response_msg");
        StringBuilder result = new StringBuilder("供应商业务响应未满足成功条件");
        if (code != null && hasText(String.valueOf(code))) {
            result.append("，code=").append(code);
        }
        if (message != null && hasText(String.valueOf(message))) {
            result.append("，message=").append(message);
        }
        return result.toString();
    }

    /**
     * 按请求方案发出HTTP请求，将本次调用关联到接口追踪。供 {@code invokeHttp} 使用。
     *
     * @param apiConfig 外数接口配置
     * @param datasource 供应商连接与鉴权配置
     * @param prepared 本次准备阶段得到的配置或数据
     * @param timeout 超时
     * @param trace 当前追踪信息
     * @return 带HTTP状态和响应内容的结果
     * @throws IllegalArgumentException 实际供应商请求地址与部署确认的幂等端点不一致
     */
    private ResponseEntity<String> exchangeHttp(RuleExternalApiConfig apiConfig,
                                                RuleExternalDatasource datasource,
                                                PreparedHttpRequest prepared, int timeout,
                                                InvokeTrace trace) {
        if (trace.checkProviderEndpoint
                && !replayableEndpoints.contains(
                        prepared.method.name() + " " + receiptEndpoint(prepared.finalUrl)))
            throw new IllegalArgumentException("实际供应商请求地址与部署确认的幂等端点不一致");
        int attemptNo = ++trace.providerAttemptNo;
        prepared.attemptNo = attemptNo;
        long start = System.currentTimeMillis();
        String clientKey = "api:" + String.valueOf(apiConfig.getId());
        ApiHttpClientRegistry.ClientSettings settings =
                ApiHttpClientRegistry.ClientSettings.from(apiConfig, timeout);
        try {
            ResponseEntity<String> response;
            try (ApiHttpClientRegistry.ClientLease lease = apiHttpClientRegistry.acquire(clientKey, settings)) {
                ExternalApiTrialContext.check();
                effectiveTimeout(timeout);
                // 累计发送事实不能因重试清零；仅清理本次响应，避免前次 503/401 掩盖本次未知结果。
                trace.responseStatus = null;
                trace.responseDetails = null;
                trace.responseBody = null;
                trace.processedResponseBody = null;
                trace.rawResponseBody = null;
                trace.originalResponseBody = null;
                trace.rawResponseMetadata = null;
                trace.requestIssued = true;
                recordTraceStep(trace, "EXTERNAL_REQUEST", "发起外部请求", "SENT",
                        externalRequestStep(prepared), null, apiConfig.getId());
                if (trace.providerKey != null)
                    prepared.headers.set("Idempotency-Key", trace.providerKey);
                response = lease.getRestTemplate().exchange(prepared.finalUrl, prepared.method,
                        new HttpEntity<>(prepared.requestBody, prepared.headers), String.class);
                trace.responseStatus = response.getStatusCode().value();
            }
            Map<String, Object> responseInput = responseStepInput(response.getStatusCode().value());
            responseInput.put("attemptNo", attemptNo);
            recordTraceStep(trace, "EXTERNAL_RESPONSE", "外部数据响应",
                    response.getStatusCode().is2xxSuccessful() ? "SUCCESS" : "FAILED",
                    responseInput, parseJsonOrRaw(response.getBody()),
                    apiConfig.getId());
            logApiAttempt(apiConfig, datasource, prepared, trace, attemptNo,
                    response.getStatusCode().value(), parseJsonOrRaw(response.getBody()), response.getBody(), null,
                    System.currentTimeMillis() - start);
            return response;
        } catch (RuntimeException e) {
            HttpStatusCodeException statusError = findCause(e, HttpStatusCodeException.class);
            Integer status = statusError == null ? null : statusError.getStatusCode().value();
            Object responseBody = statusError == null ? null
                    : parseJsonOrRaw(statusError.getResponseBodyAsString());
            Map<String, Object> responseInput = responseStepInput(status);
            responseInput.put("attemptNo", attemptNo);
            recordTraceStep(trace, "EXTERNAL_RESPONSE", "外部数据响应", "FAILED",
                    responseInput, statusError == null ? Map.of("errorMessage", e.getMessage()) : responseBody,
                    apiConfig.getId());
            logApiAttempt(apiConfig, datasource, prepared, trace, attemptNo,
                    status, responseBody, statusError == null ? null : statusError.getResponseBodyAsString(),
                    e, System.currentTimeMillis() - start);
            throw e;
        }
    }

    /**
     * 在追踪中记录实际发送的请求信息。供 {@code invokeHttp} 使用。
     *
     * @param config 当前使用的接口或鉴权配置
     * @param trace 当前追踪信息
     * @param prepared 本次准备阶段得到的配置或数据
     */
    private void updateRequestTrace(RuleExternalApiConfig config, InvokeTrace trace, PreparedHttpRequest prepared) {
        trace.requestMethod = prepared.method.name();
        trace.requestUrl = requestUrlForLog(prepared);
        trace.requestHeaders = headersToLog(prepared.headers);
        trace.requestBody = prepared.requestBody;
        String originalRequestBody = rawRequestPayload(prepared.requestBody, prepared.headers.getContentType());
        trace.processedRequestBody = prepared.state != null && prepared.state.containsKey("logRequestBody")
                ? prepared.state.get("logRequestBody") : prepared.scriptBody;
        ExternalApiPayloadCapturePolicy.Capture capture = capturePayload(
                config, "request", originalRequestBody,
                trace.processedRequestBody, prepared.sourceParams);
        trace.rawRequestBody = capture.capturedBody();
        trace.rawRequestMetadata = capture.metadata();
        trace.originalRequestBody = ExternalApiPayloadCapturePolicy.originalBody(
                config.getPayloadCaptureConfig(), "request", originalRequestBody, capture);
        trace.tokenCacheStatus = prepared.tokenCacheStatus;
        recordTraceStep(trace, "API_REQUEST", "API请求报文拼装", "SUCCESS",
                requestStepInput(trace), maskSensitiveForLog(trace.requestBody), config.getId());
        recordTraceStep(trace, "AUTHENTICATION", "外数鉴权（已脱敏）", "SUCCESS",
                authenticationStepInput(prepared), authenticationStepOutput(prepared), config.getId());
    }

    /**
     * 记录HTTP请求失败的状态和原因。供 {@code invokeHttp} 使用。
     *
     * @param trace 当前追踪信息
     * @param error 捕获的{@code HttpStatusCodeException}，用于保留原始失败原因
     */
    private void recordHttpError(InvokeTrace trace, HttpStatusCodeException error) {
        trace.responseStatus = error.getStatusCode().value();
        trace.responseBody = parseJsonOrRaw(error.getResponseBodyAsString());
        trace.rawResponseBody = error.getResponseBodyAsString();
        trace.originalResponseBody = error.getResponseBodyAsString();
    }

    /**
     * 记录本次调用步骤的执行结论。供 {@code doInvoke} 使用。
     *
     * @param trace 当前追踪信息
     * @param type 用于选择处理分支的类型，分支判断包括{@code WORKFLOW_STEP}
     * @param label 对外展示的标签
     * @param status 状态值
     * @param input 输入数据
     * @param output 输出数据
     * @param resourceId 资源在所属类型下的主键
     */
    private void recordTraceStep(InvokeTrace trace, String type, String label, String status,
                                 Object input, Object output, Long resourceId) {
        if (trace == null) return;
        Map<String, Object> step = new LinkedHashMap<>();
        step.put("sequence", trace.traceSteps.size() + 1);
        step.put("type", type);
        step.put("label", label);
        step.put("status", status);
        step.put("callId", trace.callId);
        if (trace.runtimeTrace != null) step.put("traceId", trace.runtimeTrace.getTraceId());
        if (ExternalApiTrialContext.resourceId(resourceId) != null) step.put("resourceId", resourceId);
        if (ExternalApiTrialContext.current() != null) step.put("trialId", ExternalApiTrialContext.current().trialId);
        if (input instanceof Map && ((Map<?, ?>) input).get("attemptNo") != null) {
            step.put("attemptNo", ((Map<?, ?>) input).get("attemptNo"));
        }
        if (input != null) step.put("input", traceSnapshot(maskSensitiveForLog(input)));
        if (output != null) {
            Object maskedOutput = maskSensitiveForLog(output);
            Object snapshot = traceSnapshot(maskedOutput);
            step.put("output", snapshot);
            if ("WORKFLOW_STEP".equals(type) && snapshot instanceof Map<?, ?> summary
                    && Boolean.TRUE.equals(summary.get("truncated")) && maskedOutput instanceof Map<?, ?> response
                    && response.get("externalCall") instanceof Map<?, ?> call && call.get("traceSteps") instanceof List<?> children) {
                // 报文可以摘要，已逐阶段脱敏和限长的内部步骤必须保留。
                step.put("children", children);
            }
        }
        trace.traceSteps.add(step);
        syncTraceSteps(trace);
    }

    /**
     * 将各步骤的追踪信息更新到本次调用。供 {@code recordTraceStep} 使用。
     *
     * @param trace 当前追踪信息
     */
    private void syncTraceSteps(InvokeTrace trace) {
        if (trace == null || runtimeTraceService == null || trace.runtimeTrace == null) return;
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("callId", trace.callId);
        details.put("traceSteps", trace.traceSteps);
        runtimeTraceService.updateModuleDetails(trace.runtimeTrace, details);
    }

    /**
     * 取得当前追踪的独立快照。供 {@code recordTraceStep} 使用。
     *
     * @param value 待处理的原值
     * @return 当前追踪的独立快照，无可用值时返回 null
     */
    private Object traceSnapshot(Object value) {
        if (value == null) return null;
        String serialized;
        try {
            serialized = JSON.toJSONString(value);
        } catch (RuntimeException error) {
            serialized = String.valueOf(value);
        }
        int byteLength = serialized.getBytes(StandardCharsets.UTF_8).length;
        if (byteLength <= 32768) return value;
        Map<String, Object> omitted = new LinkedHashMap<>();
        omitted.put("truncated", true);
        omitted.put("bytes", byteLength);
        omitted.put("reason", "阶段追踪字段超过32KiB，仅保留摘要");
        return omitted;
    }

    /**
     * 为请求处理步骤构造输入信息。供 {@code updateRequestTrace} 使用。
     *
     * @param trace 当前追踪信息
     * @return 包含{@code rootRequestBody}、{@code params}、{@code cacheStatus}字段的映射
     */
    private Map<String, Object> requestStepInput(InvokeTrace trace) {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("rootRequestBody", trace == null ? null : trace.rootInput);
        input.put("params", trace == null ? null : trace.requestParams);
        input.put("cacheStatus", trace == null ? null : trace.cacheStatus);
        return input;
    }

    /**
     * 生成外部请求步骤的记录。供 {@code exchangeHttp} 使用。
     *
     * @param prepared 本次准备阶段得到的配置或数据
     * @return 包含{@code method}、{@code url}、{@code headers}、{@code body}等字段的映射
     */
    private Map<String, Object> externalRequestStep(PreparedHttpRequest prepared) {
        Map<String, Object> request = new LinkedHashMap<>();
        if (prepared == null) return request;
        request.put("method", prepared.method == null ? null : prepared.method.name());
        request.put("url", requestUrlForLog(prepared));
        request.put("headers", headersToLog(prepared.headers));
        request.put("body", prepared.requestBody);
        request.put("attemptNo", prepared.attemptNo);
        return request;
    }

    /**
     * 组装响应处理步骤的输入字段。供 {@code exchangeHttp} 使用。
     *
     * @param status 状态值
     * @return 包含{@code httpStatus}字段的映射
     */
    private Map<String, Object> responseStepInput(Integer status) {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("httpStatus", status);
        return input;
    }

    /**
     * 准备鉴权步骤需要的输入。供 {@code updateRequestTrace} 使用。
     *
     * @param prepared 本次准备阶段得到的配置或数据
     * @return 包含{@code authMode}、{@code tokenCacheKey}、{@code tokenCacheStatus}字段的映射
     */
    private Map<String, Object> authenticationStepInput(PreparedHttpRequest prepared) {
        Map<String, Object> input = new LinkedHashMap<>();
        if (prepared == null) return input;
        input.put("authMode", prepared.authMode);
        input.put("tokenCacheKey", prepared.tokenCacheKey);
        input.put("tokenCacheStatus", prepared.tokenCacheStatus);
        return input;
    }

    /**
     * 提取鉴权过程供后续步骤使用的结果。供 {@code updateRequestTrace} 使用。
     *
     * @param prepared 本次准备阶段得到的配置或数据
     * @return 包含{@code headers}、{@code query}、{@code tokenApplied}字段的映射
     */
    private Map<String, Object> authenticationStepOutput(PreparedHttpRequest prepared) {
        Map<String, Object> output = new LinkedHashMap<>();
        if (prepared == null) return output;
        output.put("headers", headersToLog(prepared.headers));
        output.put("query", prepared.query == null ? Map.of() : maskSensitiveForLog(prepared.query));
        output.put("tokenApplied", prepared.tokenCacheKey != null || prepared.authMode != null
                && ("BASIC".equals(prepared.authMode) || "BEARER".equals(prepared.authMode)
                || "API_KEY".equals(prepared.authMode) || "TOKEN_API".equals(prepared.authMode)
                || "OAUTH2".equals(prepared.authMode)));
        return output;
    }

    /**
     * 判断本次响应是否要求刷新令牌。供 {@code invokeHttp} 使用。
     *
     * @param apiConfig 外数接口配置
     * @param response 本次响应的字段和值
     * @return 本次响应是否要求刷新令牌
     */
    private boolean shouldRefreshToken(RuleExternalApiConfig apiConfig, Map<String, Object> response) {
        if (Integer.valueOf(0).equals(apiConfig.getTokenRefreshOnUnauthorized())) return false;
        if (hasText(apiConfig.getTokenFailureCondition())) {
            return matchesResponseCondition(apiConfig.getTokenFailureCondition(), response);
        }
        return Integer.valueOf(401).equals(response.get("httpStatus"))
                || Integer.valueOf(403).equals(response.get("httpStatus"));
    }

    /**
     * 判断接口是否连接另一套规则引擎，供调用流程选择适配逻辑。调用入口见 {@code invokeSelected}。
     *
     * @param datasource 供应商连接与鉴权配置
     * @return 接口是否连接另一套规则引擎
     */
    boolean isRuleEngineDatasource(RuleExternalDatasource datasource) {
        if (datasource == null) {
            return false;
        }
        if ("RULE_ENGINE".equalsIgnoreCase(datasource.getProtocol())) {
            return true;
        }
        return "tianshu_rule_engine".equalsIgnoreCase(datasource.getDatasourceCode());
    }

    /**
     * 调用作为外数来源的另一条规则。供 {@code doInvokeGuarded} 使用。
     *
     * @param apiConfig 外数接口配置
     * @param datasource 供应商连接与鉴权配置
     * @param params 本次调用的业务参数，键为字段原名
     * @param trace 当前追踪信息
     * @return 包含{@code success}、{@code body}、{@code errorMessage}、{@code executeTimeMs}等字段的映射
     * @throws IllegalArgumentException 内部规则不存在或未发布
     */
    private Map<String, Object> doInvokeRuleEngine(RuleExternalApiConfig apiConfig, RuleExternalDatasource datasource,
                                                  Map<String, Object> params, InvokeTrace trace) {
        Map<String, Object> config = parseJsonMap(apiConfig.getRequestMapping());
        String ruleCode = firstText(config.get("ruleCode"), apiConfig.getEndpointUrl(), apiConfig.getApiCode());
        if (ruleCode.startsWith("/")) {
            ruleCode = ruleCode.substring(ruleCode.lastIndexOf('/') + 1);
        }
        LambdaQueryWrapper<RulePublished> wrapper = new LambdaQueryWrapper<RulePublished>()
                .eq(RulePublished::getRuleCode, ruleCode)
                .eq(RulePublished::getStatus, 1);
        String projectCode = resolveProjectCode(datasource.getProjectId());
        var caller = VariableResolveOptions.currentProjectAuthContext();
        if (caller != null && caller.isInstitutionAccess()) {
            RulePublishedMapper.restrictToExecutionProject(wrapper, caller.getExecutionProjectId());
        } else if (projectCode != null && !projectCode.trim().isEmpty()) {
            wrapper.and(w -> w.eq(RulePublished::getProjectCode, projectCode)
                    .or()
                    .exists(buildLinkedGlobalRuleExistsSql(datasource.getProjectId())));
        } else if (datasource.getProjectId() != null && datasource.getProjectId() > 0) {
            wrapper.exists(buildLinkedGlobalRuleExistsSql(datasource.getProjectId()));
        }
        RulePublished published = publishedMapper.selectOne(wrapper);
        if (published == null) {
            throw new IllegalArgumentException("内部规则不存在或未发布: " + ruleCode);
        }
        Object mapped = config.get("params");
        Map<String, Object> ruleParams = mapped == null ? params
                : parseNestedMap(resolveRequestMappingObject(mapped, params, requestNullPolicy(config)));
        Map<String, Object> state = new LinkedHashMap<>();
        ruleParams = requireScriptBodyMap(executeRequestScript(apiConfig, params, ruleParams,
                new LinkedHashMap<>(), new LinkedHashMap<>(), state, "",
                "rule-engine://local/" + ruleCode, "POST"));
        trace.requestMethod = "POST";
        trace.requestUrl = "rule-engine://local/" + ruleCode;
        trace.requestBody = ruleParams;
        trace.originalRequestBody = rawPayload(ruleParams);
        trace.processedRequestBody = ruleParams;
        ExternalApiPayloadCapturePolicy.Capture requestCapture = capturePayload(
                apiConfig, "request", rawPayload(ruleParams), trace.processedRequestBody, params);
        trace.originalRequestBody = ExternalApiPayloadCapturePolicy.originalBody(
                apiConfig.getPayloadCaptureConfig(), "request", rawPayload(ruleParams), requestCapture);
        trace.rawRequestBody = requestCapture.capturedBody();
        trace.rawRequestMetadata = requestCapture.metadata();
        ExternalApiTrialContext.check();
        trace.requestIssued = true;
        Map<String, Object> executionParams = ruleParams;
        var policy = com.hengshucredit.rule.core.engine.RuntimeContextBridge.currentContext().sourceExecutionPolicy();
        RuleResult result = ExternalApiTrialContext.outside(() -> {
            if (com.hengshucredit.rule.core.engine.RequestContext.SourceExecutionPolicy.DEFAULT.equals(policy)) {
                return ruleExecuteService.executePublished(
                        published, executionParams, datasource.getProjectId(), "RULE_ENGINE_DATASOURCE");
            }
            return ruleExecuteService.executePublishedWithOptions(published, executionParams,
                    datasource.getProjectId(), "RULE_ENGINE_DATASOURCE",
                    VariableResolveOptions.fromSourceExecutionPolicy(policy), "INTERNAL_RULE").getResult();
        });
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("success", result.isSuccess());
        Object responseBody = executeResponseScript(apiConfig, params, result.getResult(),
                JSON.toJSONString(result.getResult()), result.isSuccess() ? 200 : 500, new HttpHeaders(), state);
        response.put("body", responseBody);
        response.put("errorMessage", result.getErrorMessage());
        response.put("executeTimeMs", result.getExecuteTimeMs());
        response.put("traces", result.getTraces());
        trace.responseStatus = result.isSuccess() ? 200 : 500;
        trace.responseBody = responseBody;
        String originalResponseBody = rawPayload(responseBody);
        trace.processedResponseBody = responseBody;
        ExternalApiPayloadCapturePolicy.Capture responseCapture = capturePayload(
                apiConfig, "response", rawPayload(responseBody), trace.processedResponseBody, params);
        trace.originalResponseBody = ExternalApiPayloadCapturePolicy.originalBody(
                apiConfig.getPayloadCaptureConfig(), "response", originalResponseBody, responseCapture);
        trace.rawResponseBody = responseCapture.capturedBody();
        trace.rawResponseMetadata = responseCapture.metadata();
            return response;
    }

    /**
     * 根据请求方案准备HTTP正文、请求头和地址。供 {@code invokeHttp} 使用。
     *
     * @param apiConfig 外数接口配置
     * @param datasource 供应商连接与鉴权配置
     * @param params 本次调用的业务参数，键为字段原名
     * @param preview 是否预览
     * @param previewToken 预览令牌
     * @return 准备结果HTTP请求
     */
    private PreparedHttpRequest prepareHttpRequest(RuleExternalApiConfig apiConfig,
                                                   RuleExternalDatasource datasource,
                                                   Map<String, Object> params,
                                                   boolean preview,
                                                   String previewToken) {
        return prepareHttpRequest(apiConfig, datasource, params, preview, previewToken, false);
    }

    /**
     * 根据请求方案准备HTTP正文、请求头和地址。供 {@code invokeHttp} 使用。
     *
     * @param apiConfig 外数接口配置
     * @param datasource 供应商连接与鉴权配置
     * @param params 本次调用的业务参数，键为字段原名
     * @param preview 是否预览
     * @param previewToken 预览令牌
     * @param forceTokenRefresh 是否强制令牌刷新
     * @return 准备结果HTTP请求
     */
    private PreparedHttpRequest prepareHttpRequest(RuleExternalApiConfig apiConfig,
                                                   RuleExternalDatasource datasource,
                                                   Map<String, Object> params,
                                                   boolean preview,
                                                   String previewToken,
                                                   boolean forceTokenRefresh) {
        String url = resolveRequestUrl(datasource, apiConfig, params);
        HttpHeaders headers = new HttpHeaders();
        if (hasText(apiConfig.getContentType())) {
            headers.setContentType(MediaType.parseMediaType(apiConfig.getContentType()));
        }
        RequestNullPolicy nullPolicy = requestNullPolicy(parseJsonMap(apiConfig.getRequestMapping()));
        NonJsonNullPolicy nonJsonPolicy = nonJsonNullPolicy(parseJsonMap(apiConfig.getRequestMapping()));
        applyJsonHeaders(headers, apiConfig.getHeaderConfig(), params, nullPolicy, nonJsonPolicy);
        applyCookies(headers, apiConfig.getRequestMapping(), params);
        UriComponentsBuilder initialBuilder = httpUrlBuilder(url);
        applyQueryParams(initialBuilder, apiConfig.getQueryConfig(), params, nullPolicy, nonJsonPolicy);
        AppliedAuth appliedAuth = applyAuth(initialBuilder, headers, datasource, apiConfig, params,
                preview, previewToken, forceTokenRefresh, nonJsonPolicy);
        String token = appliedAuth.token;

        Map<String, Object> scriptHeaders = headersForScript(headers);
        Map<String, Object> scriptQuery = queryForScript(initialBuilder);
        Map<String, Object> state = new LinkedHashMap<>();
        Object scriptBody = executeRequestScript(apiConfig, params, buildBody(apiConfig, params),
                scriptHeaders, scriptQuery, state, token, url, firstText(apiConfig.getRequestMethod(), "POST"));
        replaceHeaders(headers, scriptHeaders);
        UriComponentsBuilder finalBuilder = httpUrlBuilder(url);
        applyPreparedQuery(finalBuilder, scriptQuery);

        PreparedHttpRequest prepared = new PreparedHttpRequest();
        prepared.sourceParams = params;
        prepared.baseUrl = url;
        prepared.finalUrl = finalBuilder.build(false).encode(StandardCharsets.UTF_8).toUriString();
        prepared.headers = headers;
        prepared.query = scriptQuery;
        prepared.scriptBody = scriptBody;
        prepared.state = state;
        prepared.requestBody = buildHttpRequestBody(scriptBody, headers.getContentType());
        prepared.tokenCacheKey = appliedAuth.tokenCacheKey;
        prepared.tokenCacheStatus = appliedAuth.tokenCacheStatus;
        prepared.authMode = resolveAuthMode(apiConfig, datasource);
        prepared.method = resolveHttpMethod(apiConfig.getRequestMethod());
        if (prepared.method == null) prepared.method = HttpMethod.POST;
        return prepared;
    }

    /**
     * 确定接口应使用的鉴权方式。供 {@code prepareHttpRequest} 使用。
     *
     * @param apiConfig 外数接口配置
     * @param datasource 供应商连接与鉴权配置
     * @return 接口应使用的鉴权方式
     */
    private String resolveAuthMode(RuleExternalApiConfig apiConfig, RuleExternalDatasource datasource) {
        String mode = firstText(apiConfig == null ? null : apiConfig.getAuthMode(), "INHERIT")
                .toUpperCase(Locale.ROOT);
        if ("INHERIT".equals(mode)) {
            mode = firstText(datasource == null ? null : datasource.getAuthType(), "NONE")
                    .toUpperCase(Locale.ROOT);
        }
        return mode;
    }

    /**
     * 确定外数调用实际采用的HTTP方法。供 {@code prepareHttpRequest} 使用。
     *
     * @param methodText 方法文本
     * @return HTTP请求方法，无可用值时返回 null
     */
    private HttpMethod resolveHttpMethod(String methodText) {
        if (methodText == null) {
            return null;
        }
        for (HttpMethod method : HttpMethod.values()) {
            if (method.matches(methodText)) {
                return method;
            }
        }
        return null;
    }

    /**
     * 创建请求地址构造器。供 {@code requestUrlForLog} 使用。
     *
     * @param url 地址
     * @return URI组件构造器
     */
    private UriComponentsBuilder httpUrlBuilder(String url) {
        UriComponentsBuilder builder = UriComponentsBuilder.fromUriString(url);
        UriComponents components = builder.build();
        String scheme = components.getScheme();
        if (!("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))
                || !hasText(components.getHost())) {
            throw new IllegalArgumentException("Invalid HTTP URL: " + url);
        }
        return builder;
    }

    /**
     * 在发送前执行请求处理脚本。供 {@code previewRequest} 使用。
     *
     * @param apiConfig 外数接口配置
     * @param input 供本次处理读取的输入字段
     * @param body 请求内容
     * @param headers 请求或响应的头字段
     * @param query 查询条件
     * @param state 当前处理状态
     * @param token 用于核验访问身份的令牌
     * @param endpoint 端点
     * @param method 调用方法
     * @return 请求脚本处理后的数据
     */
    private Object executeRequestScript(RuleExternalApiConfig apiConfig, Map<String, Object> input,
                                        Object body, Map<String, Object> headers,
                                        Map<String, Object> query, Map<String, Object> state, String token,
                                        String endpoint, String method) {
        Map<String, Object> context = new LinkedHashMap<>();
        context.put("input", input);
        context.put("body", body);
        context.put("headers", headers);
        context.put("query", query);
        context.put("state", state);
        context.put("vars", scriptVariables(apiConfig, input));
        context.put("token", token);
        context.put("endpoint", endpoint);
        context.put("method", method);
        context.put("nowMillis", System.currentTimeMillis());
        context.put("requestId", resolveRequestId(input));
        return externalApiScriptService.executeRequest(apiConfig.getRequestScript(), context);
    }

    /**
     * 收到供应商响应后运行结果处理脚本。供 {@code invokeHttp} 使用。
     *
     * @param apiConfig 外数接口配置
     * @param input 供本次处理读取的输入字段
     * @param body 请求内容
     * @param rawBody 原始报文内容
     * @param httpStatus HTTP状态
     * @param responseHeaders 响应请求头
     * @param state 当前处理状态
     * @return 响应脚本计算得到的值
     */
    private Object executeResponseScript(RuleExternalApiConfig apiConfig, Map<String, Object> input,
                                         Object body, String rawBody, int httpStatus,
                                         HttpHeaders responseHeaders, Map<String, Object> state) {
        Map<String, Object> context = new LinkedHashMap<>();
        context.put("input", input);
        context.put("body", body);
        context.put("rawBody", rawBody);
        context.put("httpStatus", httpStatus);
        context.put("headers", headersForScript(responseHeaders));
        context.put("state", state == null ? new LinkedHashMap<>() : state);
        context.put("vars", scriptVariables(apiConfig, input));
        return externalApiScriptService.executeResponse(apiConfig.getResponseScript(), context);
    }

    /**
     * 确定用于关联本次请求的标识。供 {@code executeRequestScript} 使用。
     *
     * @param input 供本次处理读取的输入字段，读取 {@code request_id}、{@code requestId}等字段
     * @return 请求标识
     */
    private String resolveRequestId(Map<String, Object> input) {
        String value = firstText(input == null ? null : input.get("request_id"),
                input == null ? null : input.get("requestId"));
        return hasText(value) ? value : UUID.randomUUID().toString().replace("-", "");
    }

    /**
     * 检查请求脚本返回的正文可以按字段访问。供 {@code previewRequest} 使用。
     *
     * @param body 请求内容
     * @return 请求脚本返回的正文可以按字段访问
     * @throws IllegalArgumentException 内部规则请求脚本必须返回对象
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> requireScriptBodyMap(Object body) {
        if (!(body instanceof Map)) {
            throw new IllegalArgumentException("内部规则请求脚本必须返回对象");
        }
        return (Map<String, Object>) body;
    }

    /**
     * 将请求头转换为脚本可读的字段表。供 {@code invokeHttp} 使用。
     *
     * @param headers 请求或响应的头字段
     * @return 供受控脚本读取的请求字段
     */
    private Map<String, Object> headersForScript(HttpHeaders headers) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (headers == null) return result;
        for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
            if (entry.getValue() == null || entry.getValue().isEmpty()) continue;
            result.put(entry.getKey(), entry.getValue().size() == 1
                    ? entry.getValue().get(0) : new ArrayList<>(entry.getValue()));
        }
        return result;
    }

    /**
     * 按脚本处理结果更新请求头。供 {@code prepareHttpRequest} 使用。
     *
     * @param headers 请求或响应的头字段
     * @param values 按字段名或资源键组织的取值
     */
    private void replaceHeaders(HttpHeaders headers, Map<String, Object> values) {
        headers.clear();
        for (Map.Entry<String, Object> entry : values.entrySet()) {
            if (entry.getValue() instanceof Iterable) {
                for (Object item : (Iterable<?>) entry.getValue()) {
                    if (item == null) throw new IllegalArgumentException("Header[" + entry.getKey() + "]为 null");
                    headers.add(entry.getKey(), String.valueOf(item));
                }
            } else {
                if (entry.getValue() == null) throw new IllegalArgumentException("Header[" + entry.getKey() + "]为 null");
                headers.set(entry.getKey(), String.valueOf(entry.getValue()));
            }
        }
    }

    /**
     * 将查询参数整理为脚本输入。供 {@code prepareHttpRequest} 使用。
     *
     * @param builder 构造器
     * @return 供受控脚本读取的请求字段
     */
    private Map<String, Object> queryForScript(UriComponentsBuilder builder) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> entry : builder.build(false).getQueryParams().entrySet()) {
            result.put(entry.getKey(), entry.getValue().size() == 1
                    ? entry.getValue().get(0) : new ArrayList<>(entry.getValue()));
        }
        return result;
    }

    /**
     * 将已绑定查询值写入请求地址。供 {@code prepareHttpRequest} 使用。
     *
     * @param builder 构造器
     * @param query 查询条件
     */
    private void applyPreparedQuery(UriComponentsBuilder builder, Map<String, Object> query) {
        for (Map.Entry<String, Object> entry : query.entrySet()) {
            if (entry.getValue() instanceof Iterable) {
                for (Object item : (Iterable<?>) entry.getValue()) {
                    if (item == null) throw new IllegalArgumentException("Query[" + entry.getKey() + "]为 null");
                    builder.queryParam(entry.getKey(), item);
                }
            } else {
                if (entry.getValue() == null) throw new IllegalArgumentException("Query[" + entry.getKey() + "]为 null");
                builder.queryParam(entry.getKey(), entry.getValue());
            }
        }
    }

    /**
     * 生成日志使用的请求地址。供 {@code logApiAttempt} 使用。
     *
     * @param prepared 本次准备阶段得到的配置或数据
     * @return 可以写入日志的请求地址
     */
    private String requestUrlForLog(PreparedHttpRequest prepared) {
        UriComponentsBuilder builder = httpUrlBuilder(prepared.baseUrl);
        Map<String, Object> query = prepared.query == null ? new LinkedHashMap<>() : prepared.query;
        for (Map.Entry<String, Object> entry : query.entrySet()) {
            Object value = isSensitiveKey(entry.getKey()) ? "******" : entry.getValue();
            if (value instanceof Iterable) {
                for (Object item : (Iterable<?>) value) builder.queryParam(entry.getKey(), item);
            } else if (value != null) {
                builder.queryParam(entry.getKey(), value);
            }
        }
        return builder.build(false).encode(StandardCharsets.UTF_8).toUriString();
    }

    /**
     * 构造用于判断全局规则是否关联当前项目的SQL条件。供 {@code doInvokeRuleEngine} 使用。
     *
     * @param projectId 业务所属项目的主键
     * @return 关联的全局规则存在SQL
     */
    private String buildLinkedGlobalRuleExistsSql(Long projectId) {
        return "SELECT 1 FROM rule_definition_ref rdr " +
                "WHERE rdr.definition_id = rule_published.definition_id " +
                "AND rdr.project_id = " + projectId;
    }

    /**
     * 确定本次外数调用所属的项目编码。供 {@code doInvokeRuleEngine} 使用。
     *
     * @param projectId 业务所属项目的主键
     * @return 本次外数调用所属的项目编码，无可用值时返回 null
     */
    private String resolveProjectCode(Long projectId) {
        if (projectId == null) {
            return null;
        }
        com.hengshucredit.rule.model.entity.RuleProject project = projectService.getById(projectId);
        return project == null ? null : project.getProjectCode();
    }

    /**
     * 将JSON头字段写入HTTP请求。供 {@code prepareHttpRequest} 使用。
     *
     * @param headers 请求或响应的头字段
     * @param headerConfig 请求头配置
     * @param params 本次调用的业务参数，键为字段原名
     * @param policy 本次生效的策略
     */
    private void applyJsonHeaders(HttpHeaders headers, String headerConfig, Map<String, Object> params,
                                  RequestNullPolicy policy) {
        applyJsonHeaders(headers, headerConfig, params, policy, NonJsonNullPolicy.DEFAULT);
    }

    /**
     * 将JSON头字段写入HTTP请求。供 {@code prepareHttpRequest} 使用。
     *
     * @param headers 请求或响应的头字段
     * @param headerConfig 请求头配置
     * @param params 本次调用的业务参数，键为字段原名
     * @param policy 本次生效的策略
     * @param nonJsonPolicy 非JSON策略
     */
    private void applyJsonHeaders(HttpHeaders headers, String headerConfig, Map<String, Object> params,
                                  RequestNullPolicy policy, NonJsonNullPolicy nonJsonPolicy) {
        Map<String, Object> map = parseJsonMap(headerConfig);
        for (Map.Entry<String, Object> entry : map.entrySet()) {
            ResolvedRequestValue resolved = resolveRequestValue(entry.getValue(), params, policy);
            if (!resolved.present || resolved.value == null) {
                String value = nonJsonValue(resolved, entry.getKey(), "Header", nonJsonPolicy.header);
                if (value == null) continue;
                headers.set(entry.getKey(), value);
                continue;
            }
            headers.set(entry.getKey(), String.valueOf(resolved.value));
        }
    }

    /**
     * 将Cookie应用到待发送请求。供 {@code prepareHttpRequest} 使用。
     *
     * @param headers 请求或响应的头字段
     * @param requestMapping 请求映射
     * @param params 本次调用的业务参数，键为字段原名
     * @throws IllegalArgumentException Cookie 名称不能为空
     */
    private void applyCookies(HttpHeaders headers, String requestMapping, Map<String, Object> params) {
        Map<String, Object> mapping = parseJsonMap(requestMapping);
        Map<String, Object> cookies = parseNestedMap(mapping.get("_cookies"));
        if (cookies.isEmpty()) return;
        List<String> parts = new ArrayList<>();
        for (Map.Entry<String, Object> entry : cookies.entrySet()) {
            ResolvedRequestValue resolved = resolveRequestValue(entry.getValue(), params);
            if (!resolved.present || resolved.value == null) continue;
            String name = entry.getKey() == null ? "" : entry.getKey().trim();
            if (name.isEmpty()) throw new IllegalArgumentException("Cookie 名称不能为空");
            parts.add(name + "=" + String.valueOf(resolved.value));
        }
        if (parts.isEmpty()) return;
        String existing = headers.getFirst(HttpHeaders.COOKIE);
        headers.set(HttpHeaders.COOKIE, hasText(existing) ? existing + "; " + String.join("; ", parts) : String.join("; ", parts));
    }

    /**
     * 把查询参数加入请求地址。供 {@code prepareHttpRequest} 使用。
     *
     * @param builder 构造器
     * @param queryConfig 查询配置
     * @param params 本次调用的业务参数，键为字段原名
     * @param policy 本次生效的策略
     */
    private void applyQueryParams(UriComponentsBuilder builder, String queryConfig, Map<String, Object> params,
                                  RequestNullPolicy policy) {
        applyQueryParams(builder, queryConfig, params, policy, NonJsonNullPolicy.DEFAULT);
    }

    /**
     * 把查询参数加入请求地址。供 {@code prepareHttpRequest} 使用。
     *
     * @param builder 构造器
     * @param queryConfig 查询配置
     * @param params 本次调用的业务参数，键为字段原名
     * @param policy 本次生效的策略
     * @param nonJsonPolicy 非JSON策略
     */
    private void applyQueryParams(UriComponentsBuilder builder, String queryConfig, Map<String, Object> params,
                                  RequestNullPolicy policy, NonJsonNullPolicy nonJsonPolicy) {
        Map<String, Object> map = parseJsonMap(queryConfig);
        for (Map.Entry<String, Object> entry : map.entrySet()) {
            ResolvedRequestValue resolved = resolveRequestValue(entry.getValue(), params, policy);
            if (resolved.present && resolved.value == null
                    && nonJsonPolicy.query == NonJsonAction.PRESERVE_NULL) {
                builder.queryParam(entry.getKey(), (Object) null);
                continue;
            }
            if (!resolved.present || resolved.value == null) {
                String value = nonJsonValue(resolved, entry.getKey(), "Query", nonJsonPolicy.query);
                if (value == null) continue;
                builder.queryParam(entry.getKey(), value);
                continue;
            }
            builder.queryParam(entry.getKey(), resolved.value);
        }
    }

    /**
     * 将鉴权结果写入当前请求。供 {@code prepareHttpRequest} 使用。
     *
     * @param builder 构造器
     * @param headers 请求或响应的头字段
     * @param datasource 供应商连接与鉴权配置
     * @param apiConfig 外数接口配置
     * @param params 本次调用的业务参数，键为字段原名
     * @param preview 是否预览
     * @param previewToken 预览令牌
     * @param forceTokenRefresh 是否强制令牌刷新
     * @param nonJsonPolicy 非JSON策略
     * @return 已生效鉴权
     */
    private AppliedAuth applyAuth(UriComponentsBuilder builder, HttpHeaders headers,
                                  RuleExternalDatasource datasource, RuleExternalApiConfig apiConfig,
                                  Map<String, Object> params,
                                  boolean preview, String previewToken,
                                  boolean forceTokenRefresh, NonJsonNullPolicy nonJsonPolicy) {
        String authMode = firstText(apiConfig.getAuthMode(), "INHERIT")
                .toUpperCase(Locale.ROOT);
        String authConfig = apiConfig.getAuthApiConfig();
        if ("INHERIT".equals(authMode)) {
            authMode = firstText(datasource.getAuthType(), "NONE")
                    .toUpperCase(Locale.ROOT);
            authConfig = datasource.getAuthConfig();
        }
        if (authMode == null || "NONE".equals(authMode)) {
            return new AppliedAuth("", null, null);
        }
        Map<String, String> paths = invocationPaths(datasource.getProjectId());
        ExternalApiAuthConfig.validate(authConfig, paths);
        Map<String, Object> config = parseJsonMap(authConfig);
        NonJsonAction authMissingPolicy = NonJsonAction.parse(config.get("nullPolicy"), NonJsonAction.FAIL);
        if ("BASIC".equals(authMode)) {
            String username = authValue(resolveValue(config.get("username"), params, paths), "Basic username", authMissingPolicy);
            String password = authValue(resolveValue(config.get("password"), params, paths), "Basic password", authMissingPolicy);
            if (username == null || password == null) return new AppliedAuth("", null, null);
            String raw = username + ":" + password;
            headers.set(HttpHeaders.AUTHORIZATION, "Basic " + Base64.getEncoder().encodeToString(raw.getBytes(StandardCharsets.UTF_8)));
        } else if ("BEARER".equals(authMode)) {
            String token = authValue(resolveValue(config.get("token"), params, paths), "Bearer token", authMissingPolicy);
            if (token == null) return new AppliedAuth("", null, null);
            headers.setBearerAuth(token);
        } else if ("API_KEY".equals(authMode)) {
            String name = authValue(config.get("name"), "API Key name", authMissingPolicy);
            String value = authValue(resolveValue(config.get("value"), params, paths), "API Key value", authMissingPolicy);
            if (name == null || value == null) return new AppliedAuth("", null, null);
            String location = stringValue(config.get("location"));
            if ("QUERY".equalsIgnoreCase(location)) {
                builder.queryParam(name, value);
            } else {
                headers.set(name, value);
            }
        } else if ("TOKEN_API".equals(authMode) || "OAUTH2".equals(authMode)) {
            int cacheSeconds = apiConfig.getTokenCacheSeconds() != null && apiConfig.getTokenCacheSeconds() > 0
                    ? apiConfig.getTokenCacheSeconds()
                    : (datasource.getTokenCacheSeconds() == null ? 0 : datasource.getTokenCacheSeconds());
            String tokenUrl = buildTokenUrl(datasource, stringValue(config.get("tokenUrl")));
            String cacheKey = buildTokenCacheKey(datasource, apiConfig, authMode, tokenUrl, config, params, paths);
            ExternalTokenCache.TokenResult tokenResult = preview ? null
                    : requestToken(datasource, config, params, tokenUrl, cacheKey, cacheSeconds,
                    effectiveTimeout(apiConfig.getTimeoutMs()), forceTokenRefresh, apiConfig, paths);
            String token = preview ? firstText(previewToken, "") : tokenResult.getToken();
            if (token != null && !token.isEmpty() && shouldWriteTokenHeader(config)) {
                applyTokenHeader(headers, config, token);
            }
            return new AppliedAuth(token, preview ? null : cacheKey,
                    tokenResult == null ? null : tokenResult.getCacheStatus());
        }
        return new AppliedAuth("", null, null);
    }

    /**
     * 判断令牌是否应放入请求头。供 {@code applyAuth} 使用。
     *
     * @param config 当前使用的接口或鉴权配置
     * @return 令牌是否应放入请求头
     * @throws IllegalArgumentException Token 放置方式仅支持 HEADER 或 SCRIPT_ONLY
     */
    private boolean shouldWriteTokenHeader(Map<String, Object> config) {
        String placement = firstText(config.get("tokenPlacement"), "HEADER").trim().toUpperCase();
        if ("HEADER".equals(placement)) {
            return true;
        }
        if ("SCRIPT_ONLY".equals(placement)) {
            return false;
        }
        throw new IllegalArgumentException("Token 放置方式仅支持 HEADER 或 SCRIPT_ONLY");
    }

    /**
     * 按鉴权配置将令牌加入请求头。供 {@code applyAuth} 使用。
     *
     * @param headers 请求或响应的头字段
     * @param config 当前使用的接口或鉴权配置
     * @param token 用于核验访问身份的令牌
     * @throws IllegalArgumentException Token Header名称不能为空
     */
    private void applyTokenHeader(HttpHeaders headers, Map<String, Object> config, String token) {
        String headerName = config.containsKey("tokenHeaderName")
                ? stringValue(config.get("tokenHeaderName")).trim()
                : HttpHeaders.AUTHORIZATION;
        if (headerName.isEmpty()) {
            throw new IllegalArgumentException("Token Header名称不能为空");
        }
        String prefix = config.containsKey("tokenPrefix") ? stringValue(config.get("tokenPrefix")) : "";
        headers.set(headerName, prefix + token);
    }

    /**
     * 按令牌策略复用已有凭据或获取新令牌。供 {@code applyAuth} 使用。
     *
     * @param datasource 供应商连接与鉴权配置
     * @param config 当前使用的接口或鉴权配置
     * @param params 本次调用的业务参数，键为字段原名
     * @param tokenUrl 令牌地址
     * @param cacheKey 缓存读写使用的键
     * @param cacheSeconds 缓存，单位为秒
     * @param timeoutMs 超时时间，单位为毫秒
     * @param forceRefresh 是否强制刷新
     * @param apiConfig 外数接口配置
     * @param paths 待处理的路径集合
     * @return 令牌结果
     * @throws IllegalArgumentException Token接口地址不能为空
     */
    private ExternalTokenCache.TokenResult requestToken(RuleExternalDatasource datasource,
                                                        Map<String, Object> config,
                                                        Map<String, Object> params, String tokenUrl,
                                                        String cacheKey, int cacheSeconds, int timeoutMs,
                                                        boolean forceRefresh,
                                                        RuleExternalApiConfig apiConfig,
                                                        Map<String, String> paths) {
        if (tokenUrl.isEmpty()) {
            throw new IllegalArgumentException("Token接口地址不能为空");
        }
        ExternalApiTrialContext.check();
        if (ExternalApiTrialContext.current() != null) ExternalApiTrialContext.current().token(cacheKey);
        if (forceRefresh) {
            logTokenCacheEvent(datasource, apiConfig, "TOKEN_INVALIDATE", cacheKey,
                    "INVALIDATED", true);
        }
        ExternalTokenCache.TokenResult result = externalTokenCache.getOrLoadResult(cacheKey, forceRefresh,
                () -> {
                    try (var span = ServiceTrace.order(null, null)) {
                        return requestTokenFromProvider(datasource, config, params, tokenUrl, cacheKey,
                                cacheSeconds, timeoutMs, forceRefresh, apiConfig, paths);
                    }
                });
        if (result.getCacheStatus().endsWith("HIT") || "COALESCED".equals(result.getCacheStatus())) {
            logTokenCacheEvent(datasource, apiConfig, "TOKEN_CACHE_HIT", cacheKey,
                    result.getCacheStatus(), true);
        }
        return result;
    }

    /**
     * 按鉴权配置生成令牌缓存键。供 {@code applyAuth} 使用。
     *
     * @param datasource 供应商连接与鉴权配置
     * @param apiConfig 外数接口配置
     * @param authMode 鉴权模式
     * @param tokenUrl 令牌地址
     * @param config 当前使用的接口或鉴权配置
     * @param params 本次调用的业务参数，键为字段原名
     * @param paths 待处理的路径集合
     * @return 令牌缓存键
     */
    private String buildTokenCacheKey(RuleExternalDatasource datasource, RuleExternalApiConfig apiConfig,
                                      String authMode, String tokenUrl, Map<String, Object> config,
                                      Map<String, Object> params, Map<String, String> paths) {
        Map<String, Object> identity = new LinkedHashMap<>();
        identity.put("datasourceId", datasource.getId());
        var frozen = FrozenExternalApiScope.invocation();
        if (frozen != null) identity.put("modelBinding", frozen.identity());
        identity.put("apiConfigId", apiConfig.getId());
        identity.put("authMode", authMode);
        identity.put("tokenUrl", tokenUrl);
        identity.put("method", firstText(config.get("method"), "POST").toUpperCase());
        identity.put("username", resolveValue(config.get("username"), params, paths));
        Map<String, Object> resolvedHeaders = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : parseNestedMap(config.get("headers")).entrySet()) {
            resolvedHeaders.put(entry.getKey(), resolveValue(entry.getValue(), params, paths));
        }
        identity.put("headers", resolvedHeaders);
        identity.put("body", buildTokenRequestBody(config.get("body"), params, resolveTokenContentType(config), paths));
        identity.put("authConfigDigest", sha256(JSON.toJSONString(config)));
        String material = JSON.toJSONString(identity);
        return bindingSignature == null ? sha256(material) : bindingSignature.sign("external-api-token-cache", material);
    }

    /**
     * 从供应商的鉴权端点获取令牌。供 {@code requestToken} 使用。
     *
     * @param datasource 供应商连接与鉴权配置
     * @param config 当前使用的接口或鉴权配置
     * @param params 本次调用的业务参数，键为字段原名
     * @param tokenUrl 令牌地址
     * @param cacheKey 缓存读写使用的键
     * @param cacheSeconds 缓存，单位为秒
     * @param timeoutMs 超时时间，单位为毫秒
     * @param forceRefresh 是否强制刷新
     * @param apiConfig 外数接口配置
     * @param paths 待处理的路径集合
     * @return 已缓存的令牌
     * @throws IllegalStateException Token接口返回了空Token
     */
    private ExternalTokenCache.CachedToken requestTokenFromProvider(
            RuleExternalDatasource datasource, Map<String, Object> config, Map<String, Object> params,
            String tokenUrl, String cacheKey, int cacheSeconds, int timeoutMs,
            boolean forceRefresh, RuleExternalApiConfig apiConfig, Map<String, String> paths) {
        long start = System.currentTimeMillis();
        HttpHeaders headers = new HttpHeaders();
        NonJsonAction authMissingPolicy = NonJsonAction.parse(config.get("nullPolicy"), NonJsonAction.FAIL);
        MediaType contentType = resolveTokenContentType(config);
        headers.setContentType(contentType);
        Map<String, Object> tokenHeaders = parseNestedMap(config.get("headers"));
        for (Map.Entry<String, Object> entry : tokenHeaders.entrySet()) {
            Object headerValue = resolveValue(entry.getValue(), params, paths);
            String value = authValue(headerValue, "Token Header[" + entry.getKey() + "]", authMissingPolicy);
            if (value != null) headers.set(entry.getKey(), value);
        }
        Object body = buildTokenRequestBody(config.get("body"), params, contentType, paths);
        String methodText = stringValue(config.get("method"));
        HttpMethod method = methodText.isEmpty() ? HttpMethod.POST : resolveHttpMethod(methodText);
        if (method == null) {
            method = HttpMethod.POST;
        }
        ResponseEntity<String> response = null;
        Map<String, Object> authentication = new LinkedHashMap<>();
        authentication.put("request", Map.of("url", tokenUrl, "method", method.name(), "headers", headersForScript(headers),
                "body", body == null ? Map.of() : body));
        try {
            ApiHttpClientRegistry.ClientSettings settings =
                    ApiHttpClientRegistry.ClientSettings.from(apiConfig, timeoutMs);
            try (ApiHttpClientRegistry.ClientLease lease = apiHttpClientRegistry.acquire(
                    "api:" + String.valueOf(apiConfig.getId()), settings)) {
                ExternalApiTrialContext.check();
                response = lease.getRestTemplate().exchange(tokenUrl, method,
                        new HttpEntity<>(body, headers), String.class);
            }
            Object parsed = parseJsonOrRaw(response.getBody());
            authentication.put("response", Map.of("httpStatus", response.getStatusCode().value(),
                    "headers", headersForScript(response.getHeaders()), "body", parsed == null ? "" : parsed));
            parsed = executeTokenResponseScript(config, params, response, parsed, paths);
            Object token = readToken(response, parsed, stringValue(config.get("tokenPath")));
            String tokenText = token == null ? "" : stripBearerPrefix(String.valueOf(token));
            if (!hasText(tokenText)) {
                throw new IllegalStateException("Token接口返回了空Token");
            }
            int ttlSeconds = resolveTokenTtlSeconds(config, response, parsed, cacheSeconds);
            long now = System.currentTimeMillis();
            long expiresAt = ttlSeconds > 0 ? now + ttlSeconds * 1000L : now;
            int configuredAhead = apiConfig.getTokenRefreshAheadSeconds() == null
                    ? 60 : Math.max(0, apiConfig.getTokenRefreshAheadSeconds());
            int refreshAheadSeconds = ttlSeconds <= 0 ? 0 : Math.min(configuredAhead, ttlSeconds / 2);
            long usableExpiresAt = expiresAt - refreshAheadSeconds * 1000L;
            logTokenCall(datasource, apiConfig, params, forceRefresh, cacheKey, method, tokenUrl,
                    headers, body, response.getStatusCode().value(), true, ttlSeconds, null,
                    response.getBody(),
                    System.currentTimeMillis() - start);
            return new ExternalTokenCache.CachedToken(tokenText, expiresAt, usableExpiresAt);
        } catch (RuntimeException e) {
            Integer status = response == null ? null : response.getStatusCode().value();
            HttpStatusCodeException statusError = findCause(e, HttpStatusCodeException.class);
            if (statusError != null) status = statusError.getStatusCode().value();
            authentication.put("errorMessage", e.getMessage());
            if (statusError != null) authentication.put("response", Map.of("httpStatus", statusError.getStatusCode().value(),
                    "headers", headersForScript(statusError.getResponseHeaders()), "body", statusError.getResponseBodyAsString()));
            logTokenCall(datasource, apiConfig, params, forceRefresh, cacheKey, method, tokenUrl,
                    headers, body, status, false, null, e.getMessage(),
                    statusError == null ? null : statusError.getResponseBodyAsString(),
                    System.currentTimeMillis() - start);
            throw e;
        } finally {
            if (authenticationCalls.get() != null) authenticationCalls.get().add(authentication);
        }
    }

    /**
     * 在鉴权试算中验证令牌请求和响应映射。供 {@code testDatasourceAuth} 使用。
     *
     * @param datasource 供应商连接与鉴权配置
     * @param config 当前使用的接口或鉴权配置
     * @param params 本次调用的业务参数，键为字段原名
     * @param trace 当前追踪信息
     * @return 包含{@code authType}、{@code tokenUrl}、{@code method}、{@code contentType}等字段的映射
     * @throws IllegalArgumentException Token接口地址 tokenUrl 不能为空
     */
    private Map<String, Object> requestTokenForTest(RuleExternalDatasource datasource, Map<String, Object> config,
                                                    Map<String, Object> params, InvokeTrace trace) {
        Map<String, String> paths = invocationPaths(datasource.getProjectId());
        ExternalApiAuthConfig.validate(JSON.toJSONString(config), paths);
        String tokenUrl = buildTokenUrl(datasource, stringValue(config.get("tokenUrl")));
        if (!hasText(tokenUrl)) {
            throw new IllegalArgumentException("Token接口地址 tokenUrl 不能为空");
        }
        HttpHeaders headers = new HttpHeaders();
        MediaType contentType = resolveTokenContentType(config);
        headers.setContentType(contentType);
        Map<String, Object> tokenHeaders = parseNestedMap(config.get("headers"));
        for (Map.Entry<String, Object> entry : tokenHeaders.entrySet()) {
            Object headerValue = resolveValue(entry.getValue(), params, paths);
            String value = authValue(headerValue, "Token Header[" + entry.getKey() + "]", NonJsonAction.parse(config.get("nullPolicy"), NonJsonAction.FAIL));
            if (value != null) headers.set(entry.getKey(), value);
        }
        Object body = buildTokenRequestBody(config.get("body"), params, contentType, paths);
        String methodText = stringValue(config.get("method"));
        HttpMethod method = methodText.isEmpty() ? HttpMethod.POST : resolveHttpMethod(methodText);
        if (method == null) {
            method = HttpMethod.POST;
        }
        trace.requestMethod = method.name();
        trace.requestUrl = tokenUrl;
        trace.requestHeaders = headersToLog(headers);
        trace.requestBody = body;
        trace.originalRequestBody = rawPayload(body);
        int timeout = effectiveTimeout(3000);
        ResponseEntity<String> response;
        try (ApiHttpClientRegistry.ClientLease lease = apiHttpClientRegistry.acquire(
                "token-test:" + String.valueOf(datasource.getId()), timeout, timeout)) {
            response = lease.getRestTemplate().exchange(tokenUrl, method,
                    new HttpEntity<>(body, headers), String.class);
        }
        Object parsed = parseJsonOrRaw(response.getBody());
        parsed = executeTokenResponseScript(config, params, response, parsed, paths);
        Object token = readToken(response, parsed, stringValue(config.get("tokenPath")));
        int ttlSeconds = resolveTokenTtlSeconds(config, response, parsed,
                datasource.getTokenCacheSeconds() == null ? 0 : datasource.getTokenCacheSeconds());

        Map<String, Object> responseDetail = new LinkedHashMap<>();
        responseDetail.put("httpStatus", response.getStatusCode().value());
        responseDetail.put("headers", headersToLog(response.getHeaders()));
        responseDetail.put("body", parsed);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("authType", datasource.getAuthType());
        result.put("tokenUrl", tokenUrl);
        result.put("method", method.name());
        result.put("contentType", contentType.toString());
        result.put("tokenPath", firstText(config.get("tokenPath"), "body.data.access_token/body.access_token/body.token/headers.Authorization"));
        result.put("expiresInPath", stringValue(config.get("expiresInPath")));
        result.put("token", maskToken(token == null ? "" : String.valueOf(token)));
        result.put("expiresInSeconds", ttlSeconds);
        result.put("request", requestDetail(trace));
        result.put("response", responseDetail);
        trace.responseStatus = response.getStatusCode().value();
        trace.responseBody = responseDetail;
        trace.originalResponseBody = response.getBody();
        return result;
    }

    /**
     * 对获取令牌的响应执行配置脚本。供 {@code requestTokenForTest} 使用。
     *
     * @param config 当前使用的接口或鉴权配置
     * @param params 本次调用的业务参数，键为字段原名
     * @param response 本次调用的响应
     * @param parsed 从原始配置解析出的数据
     * @param paths 待处理的路径集合
     * @return 令牌响应脚本
     */
    private Object executeTokenResponseScript(Map<String, Object> config, Map<String, Object> params,
                                              ResponseEntity<String> response, Object parsed, Map<String, String> paths) {
        String script = stringValue(config.get("tokenResponseScript"));
        if (!hasText(script)) return parsed;
        Map<String, Object> context = new LinkedHashMap<>();
        context.put("input", params);
        context.put("body", parsed);
        context.put("rawBody", response.getBody());
        context.put("httpStatus", response.getStatusCode().value());
        context.put("headers", headersForScript(response.getHeaders()));
        context.put("vars", ExternalApiAuthConfig.resolveVariables(JSON.toJSONString(config), params, paths));
        return externalApiScriptService.executeResponse(script, context);
    }

    /**
     * 结合剩余时间计算实际可用超时。供 {@code applyAuth} 使用。
     *
     * @param configuredTimeoutMs 已配置超时，单位为毫秒
     * @return 生效超时
     */
    private int effectiveTimeout(Integer configuredTimeoutMs) {
        int configured = configuredTimeoutMs == null ? 3000 : Math.max(1, configuredTimeoutMs);
        int remaining = RequestDeadlineContext.remainingMillis();
        if (remaining == 0) {
            throw new IllegalStateException("项目请求总超时", new RequestDeadlineContext.DeadlineTimeoutException());
        }
        return Math.min(configured, remaining);
    }

    /**
     * 根据数据源和鉴权配置构造令牌地址。供 {@code applyAuth} 使用。
     *
     * @param datasource 供应商连接与鉴权配置
     * @param tokenUrl 令牌地址
     * @return 令牌地址
     */
    private String buildTokenUrl(RuleExternalDatasource datasource, String tokenUrl) {
        if (!hasText(tokenUrl)) {
            return "";
        }
        if (tokenUrl.startsWith("http://") || tokenUrl.startsWith("https://")) {
            return tokenUrl;
        }
        return buildUrl(datasource.getBaseUrl(), tokenUrl);
    }

    /**
     * 选择获取令牌时使用的正文类型。调用入口见 {@code buildTokenCacheKey}。
     *
     * @param config 当前使用的接口或鉴权配置
     * @return 媒体类型
     */
    MediaType resolveTokenContentType(Map<String, Object> config) {
        String contentType = firstText(config.get("contentType"), config.get("content_type"), "application/json");
        return MediaType.parseMediaType(contentType);
    }

    /**
     * 按鉴权配置的内容类型构造获取令牌时提交的请求体。调用入口见 {@code buildTokenCacheKey}。
     *
     * @param bodyConfig 请求体配置
     * @param params 本次调用的业务参数，键为字段原名
     * @param contentType 媒体类型
     * @return 令牌请求体
     */
    Object buildTokenRequestBody(Object bodyConfig, Map<String, Object> params, MediaType contentType) {
        return buildTokenRequestBody(bodyConfig, params, contentType, Map.of());
    }

    /**
     * 按鉴权配置的内容类型构造获取令牌时提交的请求体。调用入口见 {@code buildTokenCacheKey}。
     *
     * @param bodyConfig 请求体配置
     * @param params 本次调用的业务参数，键为字段原名
     * @param contentType 媒体类型
     * @param paths 待处理的路径集合
     * @return 令牌请求体
     */
    Object buildTokenRequestBody(Object bodyConfig, Map<String, Object> params, MediaType contentType,
                                 Map<String, String> paths) {
        Object body = resolveValue(bodyConfig, params, paths);
        if (MediaType.MULTIPART_FORM_DATA.includes(contentType)
                || MediaType.APPLICATION_FORM_URLENCODED.includes(contentType)) {
            MultiValueMap<String, Object> form = new LinkedMultiValueMap<>();
            Map<String, Object> bodyMap = parseNestedMap(body);
            for (Map.Entry<String, Object> entry : bodyMap.entrySet()) {
                if (entry.getValue() == null) throw new IllegalArgumentException("Token Form[" + entry.getKey() + "]为 null");
                form.add(entry.getKey(), entry.getValue());
            }
            return form;
        }
        return body;
    }

    /**
     * 依据请求映射和媒体类型生成实际发送的正文。调用入口见 {@code prepareHttpRequest}。
     *
     * @param body 请求内容
     * @param contentType 媒体类型
     * @return HTTP请求体
     */
    Object buildHttpRequestBody(Object body, MediaType contentType) {
        if (body instanceof Map<?, ?> map && contentType != null && MediaType.MULTIPART_FORM_DATA.includes(contentType)) {
            MultiValueMap<String, Object> form = new LinkedMultiValueMap<>();
            map.forEach((key, value) -> { if (value != null) form.add(String.valueOf(key), value); });
            return form;
        }
        if (!(body instanceof Map) || contentType == null
                || !MediaType.APPLICATION_FORM_URLENCODED.includes(contentType)) {
            return body;
        }
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        for (Map.Entry<String, Object> entry : parseNestedMap(body).entrySet()) {
            // 表单协议没有 JSON null；删除空字段不会改变请求语义，避免把 null 编码成字符串。
            if (entry.getValue() != null) form.add(entry.getKey(), String.valueOf(entry.getValue()));
        }
        return form;
    }

    /**
     * 从鉴权结果中提取实际访问令牌。供 {@code requestTokenForTest} 使用。
     *
     * @param response 本次调用的响应
     * @param parsed 从原始配置解析出的数据
     * @param tokenPath 令牌路径
     * @return 令牌
     */
    private Object readToken(ResponseEntity<String> response, Object parsed, String tokenPath) {
        if (hasText(tokenPath)) {
            return readResponsePath(response, parsed, tokenPath);
        }
        Object token = readResponsePath(response, parsed, "body.data.access_token");
        if (token != null) {
            return token;
        }
        token = readResponsePath(response, parsed, "body.access_token");
        if (token != null) {
            return token;
        }
        token = readResponsePath(response, parsed, "body.token");
        return token != null ? token : readResponsePath(response, parsed, "headers.Authorization");
    }

    /**
     * 计算本次令牌可供缓存的有效秒数。供 {@code requestTokenForTest} 使用。
     *
     * @param config 当前使用的接口或鉴权配置
     * @param response 本次调用的响应
     * @param tokenResponse 令牌响应
     * @param defaultCacheSeconds 默认缓存，单位为秒
     * @return 本次令牌可供缓存的有效秒数
     */
    private int resolveTokenTtlSeconds(Map<String, Object> config, ResponseEntity<String> response,
                                       Object tokenResponse, int defaultCacheSeconds) {
        Object expiresIn = readResponsePath(response, tokenResponse, stringValue(config.get("expiresInPath")));
        if (expiresIn instanceof Number) {
            return ((Number) expiresIn).intValue();
        }
        if (expiresIn != null) {
            try {
                return Integer.parseInt(String.valueOf(expiresIn));
            } catch (NumberFormatException ignored) {
                return defaultCacheSeconds;
            }
        }
        return defaultCacheSeconds;
    }

    /**
     * 按映射路径读取响应头或响应体。供 {@code readToken} 使用。
     *
     * @param response 本次调用的响应
     * @param body 请求内容
     * @param path 需要定位的路径
     * @return 响应路径
     */
    private Object readResponsePath(ResponseEntity<String> response, Object body, String path) {
        if (!hasText(path)) {
            return body;
        }
        String normalized = path.startsWith("$.") ? path.substring(2) : path;
        if (normalized.startsWith("body.")) {
            return readPath(body, normalized.substring("body.".length()));
        }
        String headerName = headerNameFromPath(normalized);
        if (headerName != null) {
            return response == null ? null : response.getHeaders().getFirst(headerName);
        }
        return readPath(body, normalized);
    }

    /**
     * 解析配置路径所对应的HTTP头名称。供 {@code readResponsePath} 使用。
     *
     * @param normalized 经规范化处理的值
     * @return 配置路径所对应的HTTP头名称，无可用值时返回 null
     */
    private String headerNameFromPath(String normalized) {
        String[] prefixes = {"headers.", "header.", "responseHeaders."};
        for (String prefix : prefixes) {
            if (normalized.startsWith(prefix)) {
                String name = normalized.substring(prefix.length());
                return hasText(name) ? name : null;
            }
        }
        return null;
    }

    /**
     * 按传输格式构造请求内容。供 {@code prepareHttpRequest} 使用。
     *
     * @param apiConfig 外数接口配置
     * @param params 本次调用的业务参数，键为字段原名
     * @return 请求体，无可用值时返回 null
     */
    private Object buildBody(RuleExternalApiConfig apiConfig, Map<String, Object> params) {
        if ("GET".equals(apiConfig.getRequestMethod()) || "DELETE".equals(apiConfig.getRequestMethod())) {
            return null;
        }
        Map<String, Object> mapping = parseJsonMap(apiConfig.getRequestMapping());
        if (!mapping.isEmpty() && mapping.keySet().stream().anyMatch(key -> !key.startsWith("_"))) {
            return resolveRequestMappingObject(mapping, params, requestNullPolicy(mapping));
        }
        if (apiConfig.getBodyTemplate() != null && !apiConfig.getBodyTemplate().trim().isEmpty()) {
            Object template = parseRequestTemplate(apiConfig.getBodyTemplate(), apiConfig.getContentType());
            RequestNullPolicy policy = requestNullPolicy(mapping);
            if (template instanceof Map || template instanceof List) {
                return resolveTemplateObject(template, params, policy);
            }
            if (template == null) return null;
            // 非 JSON 模板没有字段边界可以安全删除；缺失占位符直接报错，避免静默发出错误请求。
            return template instanceof String ? resolveTemplate((String) template, params) : template;
        }
        return params;
    }

    /**
     * 先解析 JSON 结构，再按字段替换；同时兼容历史模板中未加引号的 ${path}。
     *
     * @param template 模板
     * @param contentType 媒体类型
     * @return 请求模板
     */
    private Object parseRequestTemplate(String template, String contentType) {
        StringBuilder json = new StringBuilder();
        char quote = 0;
        boolean escaped = false;
        for (int i = 0; i < template.length(); i++) {
            char ch = template.charAt(i);
            if (quote != 0) {
                json.append(ch);
                if (escaped) escaped = false;
                else if (ch == '\\') escaped = true;
                else if (ch == quote) quote = 0;
            } else if (ch == '"' || ch == '\'') {
                quote = ch;
                json.append(ch);
            } else if (ch == '$' && i + 1 < template.length() && template.charAt(i + 1) == '{') {
                int end = template.indexOf('}', i + 2);
                if (end < 0) throw new IllegalArgumentException("请求模板占位符未闭合");
                json.append(JSON.toJSONString(template.substring(i, end + 1)));
                i = end;
            } else {
                json.append(ch);
            }
        }
        try {
            return JSON.parse(json.toString());
        } catch (RuntimeException error) {
            if (contentType == null || contentType.toLowerCase(Locale.ROOT).contains("json")) {
                throw new IllegalArgumentException("请求体模板不是有效 JSON", error);
            }
            return template;
        }
    }

    /**
     * 递归替换结构化模板中的参数。供 {@code buildBody} 使用。
     *
     * @param value 待处理的原值
     * @param params 本次调用的业务参数，键为字段原名
     * @param policy 本次生效的策略
     * @return 替换字段引用后的请求结构
     */
    private Object resolveTemplateObject(Object value, Map<String, Object> params,
                                         RequestNullPolicy policy) {
        if (value instanceof Map) {
            Map<String, Object> result = new LinkedHashMap<>();
            for (Map.Entry<String, Object> entry : parseNestedMap(value).entrySet()) {
                ResolvedRequestValue resolved = resolveTemplateValue(entry.getValue(), params, policy);
                if (!resolved.present && policy.omitMissing) continue;
                if (resolved.present && resolved.value == null && policy.omitExplicitNull) continue;
                result.put(entry.getKey(), resolved.value);
            }
            return result;
        }
        if (value instanceof List) {
            List<Object> result = new ArrayList<>();
            for (Object item : (List<?>) value) {
                ResolvedRequestValue resolved = resolveTemplateValue(item, params, policy);
                result.add(resolved.present ? resolved.value : null);
            }
            return result;
        }
        ResolvedRequestValue resolved = resolveTemplateValue(value, params, policy);
        return resolved.present ? resolved.value : null;
    }

    /**
     * 解析单个模板值。供 {@code resolveTemplateObject} 使用。
     *
     * @param value 待处理的原值
     * @param params 本次调用的业务参数，键为字段原名
     * @param policy 本次生效的策略
     * @return 计算后的实际字段值
     * @throws IllegalArgumentException 请求模板占位符未闭合
     */
    private ResolvedRequestValue resolveTemplateValue(Object value, Map<String, Object> params,
                                                       RequestNullPolicy policy) {
        if (value instanceof Map || value instanceof List) {
            return ResolvedRequestValue.present(resolveTemplateObject(value, params, policy));
        }
        if (!(value instanceof String text) || !text.contains("${")) {
            return ResolvedRequestValue.present(MissingValueSemantics.normalize(value));
        }
        String trimmed = text.trim();
        if (trimmed.startsWith("${") && trimmed.endsWith("}")
                && trimmed.indexOf("${", 2) < 0) {
            String path = trimmed.substring(2, trimmed.length() - 1).trim();
            if (!containsPath(params, path)) return ResolvedRequestValue.missing();
            return ResolvedRequestValue.present(MissingValueSemantics.normalize(readPath(params, path)));
        }
        for (int start = text.indexOf("${"); start >= 0; start = text.indexOf("${", start + 2)) {
            int end = text.indexOf('}', start + 2);
            if (end < 0) throw new IllegalArgumentException("请求模板占位符未闭合");
            String path = text.substring(start + 2, end).trim();
            if (!containsPath(params, path)) return ResolvedRequestValue.missing();
            if (readPath(params, path) == null) return ResolvedRequestValue.present(null);
        }
        return ResolvedRequestValue.present(resolveTemplate(text, params));
    }

    /**
     * 对请求映射中的对象逐项取值。供 {@code buildBody} 使用。
     *
     * @param value 待处理的原值
     * @param params 本次调用的业务参数，键为字段原名
     * @return 请求映射对象
     */
    private Object resolveRequestMappingObject(Object value, Map<String, Object> params) {
        return resolveRequestMappingObject(value, params, RequestNullPolicy.DEFAULT);
    }

    /**
     * 对请求映射中的对象逐项取值。供 {@code buildBody} 使用。
     *
     * @param value 待处理的原值
     * @param params 本次调用的业务参数，键为字段原名
     * @param policy 本次生效的策略
     * @return 请求映射对象
     */
    private Object resolveRequestMappingObject(Object value, Map<String, Object> params,
                                               RequestNullPolicy policy) {
        if (value instanceof Map) {
            Map<String, Object> source = parseNestedMap(value);
            Map<String, Object> result = new LinkedHashMap<>();
            for (Map.Entry<String, Object> entry : source.entrySet()) {
                if (entry.getKey().startsWith("_")) continue;
                ResolvedRequestValue resolved = resolveRequestValue(entry.getValue(), params, policy);
                if (!resolved.present && policy.omitMissing) continue;
                if (resolved.present && resolved.value == null && policy.omitExplicitNull) continue;
                putMappedRequestValue(result, normalizeOutputFieldName(entry.getKey()),
                        resolved.value);
            }
            return result;
        }
        if (value instanceof List) {
            List<Object> result = new ArrayList<>();
            for (Object item : (List<?>) value) {
                ResolvedRequestValue resolved = resolveRequestValue(item, params, policy);
                result.add(resolved.present ? resolved.value : null);
            }
            return result;
        }
        ResolvedRequestValue resolved = resolveRequestValue(value, params, policy);
        return resolved.present ? resolved.value : null;
    }

    /**
     * 读取请求空值的传输规则。供 {@code buildBody} 使用。
     *
     * @param mapping 映射
     * @return 请求空值策略
     */
    private RequestNullPolicy requestNullPolicy(Map<String, Object> mapping) {
        Object configured = mapping == null ? null : mapping.get("_nullPolicy");
        if (configured == null && mapping != null) configured = mapping.get("nullValuePolicy");
        String value = configured == null ? "" : String.valueOf(configured).trim().toUpperCase(Locale.ROOT);
        return switch (value) {
            case "SEND_ALL", "SEND_MISSING_SEND_NULL" -> new RequestNullPolicy(false, false);
            case "OMIT_ALL", "OMIT_MISSING_OMIT_NULL" -> new RequestNullPolicy(true, true);
            default -> RequestNullPolicy.DEFAULT;
        };
    }

    /**
     * 读取非JSON正文中空值的处理方式。供 {@code prepareHttpRequest} 使用。
     *
     * @param mapping 映射
     * @return 非JSON响应空值策略
     */
    private NonJsonNullPolicy nonJsonNullPolicy(Map<String, Object> mapping) {
        Object configured = mapping == null ? null : mapping.get("_nonJsonNullPolicy");
        if (!(configured instanceof Map<?, ?> values)) return NonJsonNullPolicy.DEFAULT;
        return new NonJsonNullPolicy(
                NonJsonAction.parse(values.get("header"), NonJsonAction.OMIT),
                NonJsonAction.parse(values.get("query"), NonJsonAction.PRESERVE_NULL),
                NonJsonAction.parse(values.get("auth"), NonJsonAction.EMPTY));
    }

    /**
     * 根据传输规则构造非JSON参数值。供 {@code applyJsonHeaders} 使用。
     *
     * @param resolved 解析后得到的数据
     * @param name 配置名称
     * @param location 位置
     * @param action 本次操作类型
     * @return 非JSON值，无可用值时返回 null
     */
    private String nonJsonValue(ResolvedRequestValue resolved, String name, String location,
                                NonJsonAction action) {
        if (action == NonJsonAction.OMIT) return null;
        if (action == NonJsonAction.PRESERVE_NULL) return null;
        if (action == NonJsonAction.EMPTY) return "";
        throw new IllegalArgumentException(location + "[" + name + "]为缺失值；请在请求配置中选择省略、空字符串或报错策略");
    }

    /**
     * 读取鉴权配置需要的字段值。供 {@code applyAuth} 使用。
     *
     * @param value 待处理的原值
     * @param label 对外展示的标签
     * @param action 本次操作类型
     * @return 鉴权配置需要的字段值，无可用值时返回 null
     */
    private String authValue(Object value, String label, NonJsonAction action) {
        if (value != null) return String.valueOf(value);
        if (action == NonJsonAction.OMIT) return null;
        if (action == NonJsonAction.PRESERVE_NULL) return null;
        if (action == NonJsonAction.EMPTY) return "";
        throw new IllegalArgumentException(label + " 为空；请在请求配置中选择省略、空字符串或报错策略");
    }

    /**
     * 解析一个待发送的请求字段。供 {@code applyCookies} 使用。
     *
     * @param value 待处理的原值
     * @param params 本次调用的业务参数，键为字段原名
     * @return 计算后的实际字段值
     */
    private ResolvedRequestValue resolveRequestValue(Object value, Map<String, Object> params) {
        return resolveRequestValue(value, params, RequestNullPolicy.DEFAULT);
    }

    /**
     * 解析一个待发送的请求字段。供 {@code applyCookies} 使用。
     *
     * @param value 待处理的原值
     * @param params 本次调用的业务参数，键为字段原名
     * @param policy 本次生效的策略
     * @return 计算后的实际字段值
     */
    private ResolvedRequestValue resolveRequestValue(Object value, Map<String, Object> params,
                                                     RequestNullPolicy policy) {
        if (value instanceof String text && text.startsWith("$.")) {
            String path = text.substring(2);
            if (!containsPath(params, path)) return ResolvedRequestValue.missing();
            return ResolvedRequestValue.present(MissingValueSemantics.normalize(readPath(params, path)));
        }
        if (value instanceof String text && text.trim().startsWith("${")
                && text.trim().endsWith("}") && text.trim().indexOf("${", 2) < 0) {
            String path = text.trim().substring(2, text.trim().length() - 1).trim();
            if (!containsPath(params, path)) return ResolvedRequestValue.missing();
            return ResolvedRequestValue.present(MissingValueSemantics.normalize(readPath(params, path)));
        }
        if (value instanceof Map || value instanceof List) {
            return ResolvedRequestValue.present(resolveRequestMappingObject(value, params, policy));
        }
        return ResolvedRequestValue.present(MissingValueSemantics.normalize(resolveValue(value, params)));
    }

    /**
     * 判断报文是否提供了指定路径。供 {@code resolveTemplate} 使用。
     *
     * @param root 遍历的根节点
     * @param path 需要定位的路径
     * @return 报文是否提供了指定路径
     */
    private boolean containsPath(Object root, String path) {
        if (root == null || path == null || path.trim().isEmpty()) return false;
        Object current = root;
        for (String part : pathSegments(normalizePath(path))) {
            if (current instanceof Map<?, ?> map && map.containsKey(part)) {
                current = map.get(part);
            } else if (current instanceof List<?> list) {
                Integer index = parseIndex(part);
                if (index == null || index < 0 || index >= list.size()) return false;
                current = list.get(index);
            } else if (current != null && current.getClass().isArray()) {
                Integer index = parseIndex(part);
                if (index == null || index < 0 || index >= Array.getLength(current)) return false;
                current = Array.get(current, index);
            } else {
                return false;
            }
        }
        return true;
    }

    /** 外数接口使用的请求空值策略。 */
    private static final class RequestNullPolicy {
        private static final RequestNullPolicy DEFAULT = new RequestNullPolicy(true, false);
        private final boolean omitMissing;
        private final boolean omitExplicitNull;

        /**
         * 构造请求空值策略，供外数接口使用。
         *
         * @param omitMissing 是否省略缺失
         * @param omitExplicitNull 是否省略显式空值
         */
        private RequestNullPolicy(boolean omitMissing, boolean omitExplicitNull) {
            this.omitMissing = omitMissing;
            this.omitExplicitNull = omitExplicitNull;
        }
    }

    /** 外数接口使用的非JSON响应处理动作枚举。 */
    private enum NonJsonAction {
        OMIT, EMPTY, PRESERVE_NULL, FAIL;

        /**
         * 按当前协议解析配置或响应内容。
         *
         * @param value 转换前的原始值
         * @param fallback 未取得有效值时的备用值
         * @return 非JSON响应处理动作
         */
        private static NonJsonAction parse(Object value, NonJsonAction fallback) {
            if (value == null) return fallback;
            try {
                return valueOf(String.valueOf(value).trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException ignored) {
                return fallback;
            }
        }
    }

    /** 外数接口使用的非JSON响应空值策略。 */
    private static final class NonJsonNullPolicy {
        private static final NonJsonNullPolicy DEFAULT =
                new NonJsonNullPolicy(NonJsonAction.OMIT, NonJsonAction.PRESERVE_NULL, NonJsonAction.EMPTY);
        private final NonJsonAction header;
        private final NonJsonAction query;
        private final NonJsonAction auth;

        /**
         * 构造非JSON响应空值策略，供外数接口使用。
         *
         * @param header 请求头
         * @param query 查询条件
         * @param auth 调用身份或鉴权配置
         */
        private NonJsonNullPolicy(NonJsonAction header, NonJsonAction query, NonJsonAction auth) {
            this.header = header;
            this.query = query;
            this.auth = auth;
        }
    }

    /** 外数接口使用的已解析请求值。 */
    private static final class ResolvedRequestValue {
        private final boolean present;
        private final Object value;

        /**
         * 构造已解析请求值，供外数接口使用。
         *
         * @param present 是否存在
         * @param value 待处理的原值
         */
        private ResolvedRequestValue(boolean present, Object value) {
            this.present = present;
            this.value = value;
        }

        /**
         * 判断取值是否缺失。
         *
         * @return 已解析请求值
         */
        private static ResolvedRequestValue missing() {
            return new ResolvedRequestValue(false, null);
        }

        /**
         * 检查是否提供了外数接口。
         *
         * @param value 待处理的原值
         * @return 已解析请求值
         */
        private static ResolvedRequestValue present(Object value) {
            return new ResolvedRequestValue(true, value);
        }
    }

    /** 外数接口使用的响应映射后的值。 */
    private static final class ResponseMappedValue {
        private final boolean present;
        private final Object value;

        /**
         * 构造响应映射后的值，供外数接口使用。
         *
         * @param present 是否存在
         * @param value 待处理的原值
         */
        private ResponseMappedValue(boolean present, Object value) {
            this.present = present;
            this.value = value;
        }

        /**
         * 判断取值是否缺失。
         *
         * @return 响应映射后的值
         */
        private static ResponseMappedValue missing() {
            return new ResponseMappedValue(false, null);
        }

        /**
         * 检查是否提供了外数接口。
         *
         * @param value 待处理的原值
         * @return 响应映射后的值
         */
        private static ResponseMappedValue present(Object value) {
            return new ResponseMappedValue(true, value);
        }

        /**
         * 创建外数接口实例。
         *
         * @param value 路径读取
         * @return 响应映射后的值
         */
        private static ResponseMappedValue of(PathRead value) {
            return new ResponseMappedValue(value.present, value.value);
        }
    }

    /** 保存取值路径解析后的值及其可用状态。 */
    private static final class PathRead {
        private final boolean present;
        private final Object value;

        /**
         * 构造路径读取，供外数接口使用。
         *
         * @param present 是否存在
         * @param value 待处理的原值
         */
        private PathRead(boolean present, Object value) {
            this.present = present;
            this.value = value;
        }
    }

    /**
     * 整理映射输出字段的写入名称。供 {@code resolveRequestMappingObject} 使用。
     *
     * @param name 配置名称
     * @return 输出字段名称
     */
    private String normalizeOutputFieldName(String name) {
        if (name == null) {
            return "";
        }
        String text = String.valueOf(name).trim();
        return text.startsWith("$.") ? text.substring(2) : text;
    }

    /**
     * 按请求空值策略写入当前字段。供 {@code resolveRequestMappingObject} 使用。
     *
     * @param result 用于保存计算结果的键值映射
     * @param outputPath 输出路径
     * @param value 待处理的原值
     */
    private void putMappedRequestValue(Map<String, Object> result, String outputPath, Object value) {
        if (!hasText(outputPath)) {
            return;
        }
        String[] parts = outputPath.split("\\.");
        Map<String, Object> current = result;
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i] == null ? "" : parts[i].trim();
            if (part.isEmpty()) {
                continue;
            }
            if (i == parts.length - 1) {
                current.put(part, value);
                return;
            }
            Object next = current.get(part);
            if (!(next instanceof Map)) {
                next = new LinkedHashMap<String, Object>();
                current.put(part, next);
            }
            current = castStringObjectMap(next);
        }
    }

    /**
     * 将输入转换为可按字符串键读取的映射。供 {@code putMappedRequestValue} 使用。
     *
     * @param value 待处理的原值
     * @return 以字符串为键的字段表
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> castStringObjectMap(Object value) {
        return (Map<String, Object>) value;
    }

    /**
     * 构造实际调用地址。供 {@code buildTokenUrl} 使用。
     *
     * @param baseUrl 基础地址
     * @param endpointUrl 端点地址
     * @return 实际调用地址
     */
    private String buildUrl(String baseUrl, String endpointUrl) {
        if (endpointUrl != null && (endpointUrl.startsWith("http://") || endpointUrl.startsWith("https://"))) {
            return endpointUrl;
        }
        String base = baseUrl == null ? "" : baseUrl;
        String endpoint = endpointUrl == null ? "" : endpointUrl;
        if (base.endsWith("/") && endpoint.startsWith("/")) {
            return base + endpoint.substring(1);
        }
        if (!base.endsWith("/") && !endpoint.startsWith("/")) {
            return base + "/" + endpoint;
        }
        return base + endpoint;
    }

    /**
     * 组合数据源地址和接口路径。供 {@code prepareHttpRequest} 使用。
     *
     * @param datasource 供应商连接与鉴权配置
     * @param apiConfig 外数接口配置
     * @param params 本次调用的业务参数，键为字段原名
     * @return 请求地址
     */
    private String resolveRequestUrl(RuleExternalDatasource datasource, RuleExternalApiConfig apiConfig,
                                     Map<String, Object> params) {
        Map<String, Object> context = new LinkedHashMap<>();
        if (params != null) {
            context.putAll(params);
        }
        Map<String, Object> variables = scriptVariables(apiConfig, params);
        context.putAll(variables);
        context.put("input", params == null ? new LinkedHashMap<>() : params);
        context.put("vars", variables);
        String baseUrl = resolveRequiredTemplate(datasource.getBaseUrl(), context, "基础地址");
        String endpointUrl = resolveRequiredTemplate(apiConfig.getEndpointUrl(), context, "接口地址");
        return buildUrl(baseUrl, endpointUrl);
    }

    /**
     * 解析必填模板并拒绝未能替换的引用。供 {@code resolveRequestUrl} 使用。
     *
     * @param template 模板
     * @param context 本次调用的上下文
     * @param label 对外展示的标签
     * @return 必填模板
     */
    private String resolveRequiredTemplate(String template, Map<String, Object> context, String label) {
        if (!hasText(template) || !template.contains("${")) {
            return template;
        }
        String result = template;
        int start = result.indexOf("${");
        while (start >= 0) {
            int end = result.indexOf("}", start);
            if (end < 0) {
                throw new IllegalArgumentException(label + "占位符未闭合");
            }
            String path = result.substring(start + 2, end).trim();
            Object value = readPath(context, path);
            if (value == null || String.valueOf(value).trim().isEmpty()) {
                throw new IllegalArgumentException(label + "占位变量未配置: " + path);
            }
            result = result.substring(0, start) + value + result.substring(end + 1);
            start = result.indexOf("${", start + String.valueOf(value).length());
        }
        return result;
    }

    /**
     * 解析JSON对象，供配置或响应映射读取。供 {@code applyAuth} 使用。
     *
     * @param text 输入文本
     * @return JSON对象
     */
    private Map<String, Object> parseJsonMap(String text) {
        if (text == null || text.trim().isEmpty()) {
            return new LinkedHashMap<>();
        }
        Object parsed = JSON.parse(text);
        return parseNestedMap(parsed);
    }

    /**
     * 读取嵌套对象配置。供 {@code applyCookies} 使用。
     *
     * @param value 转换前的原始值
     * @return 嵌套对象配置
     */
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

    /**
     * 优先读取JSON内容，无法解析时保留原值。供 {@code invokeHttp} 使用。
     *
     * @param text 输入文本
     * @return JSON或原始，无可用值时返回 null
     */
    private Object parseJsonOrRaw(String text) {
        if (text == null || text.trim().isEmpty()) {
            return null;
        }
        try {
            return JSON.parse(text);
        } catch (Exception e) {
            return text;
        }
    }

    /**
     * 读取响应映射配置对应的字段。
     *
     * @param response 本次响应的字段和值
     * @param body 请求内容
     * @param path 需要定位的路径
     * @return 响应映射配置对应的字段
     */
    private Object readMappedPath(Map<String, Object> response, Object body, String path) {
        return readMappedPathValue(response, body, path).value;
    }

    /**
     * 读取路径值并保留该路径是否存在的信息。供 {@code readMappedPath} 使用。
     *
     * @param response 本次响应的字段和值
     * @param body 请求内容
     * @param path 需要定位的路径
     * @return 响应映射后的值
     */
    private ResponseMappedValue readMappedPathValue(Map<String, Object> response, Object body, String path) {
        PathRead responseValue = readPathValue(response, path);
        if (responseValue.present) return ResponseMappedValue.of(responseValue);
        if (body != null) {
            PathRead bodyValue = readPathValue(body, path);
            if (bodyValue.present) return ResponseMappedValue.of(bodyValue);
        }
        return ResponseMappedValue.missing();
    }

    /**
     * 根据供应商返回内容判断是否命中响应分支。供 {@code selectRequestBranch} 使用。
     *
     * @param conditionObject 条件对象
     * @param response 本次响应的字段和值
     * @param body 请求内容
     * @return 根据供应商返回内容判断是否命中响应分支
     */
    private boolean responseConditionMatches(Object conditionObject, Map<String, Object> response, Object body) {
        return responseConditionMatches(conditionObject, response, body, frozenExpressionPaths());
    }

    /**
     * 读取冻结配置中表达式可引用的路径。
     *
     * @return 冻结配置中表达式可引用的路径
     */
    private Map<String, String> frozenExpressionPaths() {
        var frozen = FrozenExternalApiScope.invocation();
        return frozen == null ? Map.of() : frozen.paths();
    }

    /**
     * 根据供应商返回内容判断是否命中响应分支。供 {@code selectRequestBranch} 使用。
     *
     * @param conditionObject 条件对象
     * @param response 本次响应的字段和值
     * @param body 请求内容
     * @param paths 待处理的路径集合
     * @return 根据供应商返回内容判断是否命中响应分支
     */
    private boolean responseConditionMatches(Object conditionObject, Map<String, Object> response, Object body, Map<String, String> paths) {
        if (conditionObject == null) {
            return true;
        }
        Map<String, Object> condition = parseNestedMap(conditionObject);
        String type = firstText(condition.get("type"));
        if ("group".equalsIgnoreCase(type)) {
            Object childrenObject = condition.get("children");
            if (!(childrenObject instanceof Iterable)) {
                return true;
            }
            String op = firstText(condition.get("operator"), condition.get("op"), "AND");
            boolean hasChild = false;
            if ("OR".equalsIgnoreCase(op)) {
                for (Object child : (Iterable<?>) childrenObject) {
                    hasChild = true;
                    if (responseConditionMatches(child, response, body, paths)) {
                        return true;
                    }
                }
                return !hasChild;
            }
            for (Object child : (Iterable<?>) childrenObject) {
                hasChild = true;
                if (!responseConditionMatches(child, response, body, paths)) {
                    return false;
                }
            }
            return true;
        }
        String path = firstText(condition.get("varCode"), condition.get("path"), condition.get("field"));
        if (!hasText(path) && !condition.containsKey("left")) {
            return true;
        }
        ResponseMappedValue actualRead = readMappedPathValue(response, body, path);
        String operator = firstText(condition.get("operator"), "==").toLowerCase();
        Object actual = condition.containsKey("left") ? ExternalApiRequestPlan.evaluate(condition.get("left"), response, paths) : actualRead.value;
        boolean actualPresent = condition.containsKey("left")
                ? conditionOperandPresent(condition.get("left"), response, body, paths)
                : actualRead.present;
        Object expected = condition.containsKey("values") ? condition.get("values") : condition.get("value");
        boolean expectedPresent = true;
        boolean noValueOperator = Set.of("missing", "not_exists", "absent", "exists", "present", "is_null", "not_null", "is_empty", "blank", "not_empty", "not_blank").contains(operator);
        if (condition.containsKey("right") && !noValueOperator) {
            expected = ExternalApiRequestPlan.evaluate(condition.get("right"), response, paths);
            expectedPresent = conditionOperandPresent(condition.get("right"), response, body, paths);
        }
        if ("VAR".equalsIgnoreCase(firstText(condition.get("valueKind")))) {
            ResponseMappedValue expectedRead = readMappedPathValue(response, body, stringValue(expected));
            expected = expectedRead.value;
            expectedPresent = expectedRead.present;
        }
        return compareConditionValue(actual, expected, operator, actualPresent, expectedPresent);
    }

    /**
     * 检查条件需要的操作数是否存在。供 {@code responseConditionMatches} 使用。
     *
     * @param operand 结构化表达式节点
     * @param response 本次响应的字段和值
     * @param body 请求内容
     * @param paths 待处理的路径集合
     * @return 条件需要的操作数是否存在
     */
    private boolean conditionOperandPresent(Object operand, Map<String, Object> response,
                                            Object body, Map<String, String> paths) {
        Map<String, Object> value = parseNestedMap(operand);
        String kind = firstText(value.get("kind"));
        if ("PATH".equalsIgnoreCase(kind) && value.get("refId") == null) {
            return readMappedPathValue(response, body, stringValue(value.get("value"))).present;
        }
        if (("PATH".equalsIgnoreCase(kind) || "REFERENCE".equalsIgnoreCase(kind))
                && value.get("refId") != null) {
            String reference = firstText(value.get("refType"), "") + ":" + value.get("refId");
            String path = paths == null ? null : paths.get(reference);
            return path == null || readMappedPathValue(response, body, path).present;
        }
        return true;
    }

    /**
     * 按配置的比较方式核对条件值。供 {@code responseConditionMatches} 使用。
     *
     * @param actual 实际值
     * @param expected 预期值
     * @param operator 比较或计算使用的运算符
     * @return 本次操作是否成功
     */
    private boolean compareConditionValue(Object actual, Object expected, String operator) {
        return compareConditionValue(actual, expected, operator, true, true);
    }

    /**
     * 按配置的比较方式核对条件值。供 {@code responseConditionMatches} 使用。
     *
     * @param actual 实际值
     * @param expected 预期值
     * @param operator 比较或计算使用的运算符
     * @param actualPresent 是否实际存在
     * @param expectedPresent 是否预期存在
     * @return 本次操作是否成功
     */
    private boolean compareConditionValue(Object actual, Object expected, String operator,
                                           boolean actualPresent, boolean expectedPresent) {
        String op = operator == null ? "==" : operator.toLowerCase();
        if ("*".equals(op)) return true;
        if ("is_null".equals(op)) return actualPresent && actual == null;
        if ("not_null".equals(op)) return actualPresent && actual != null;
        if ("exists".equals(op) || "present".equals(op)) return actualPresent;
        if ("missing".equals(op) || "not_exists".equals(op) || "absent".equals(op)) return !actualPresent;
        if ("is_empty".equals(op) || "blank".equals(op)) return actualPresent && isEmptyValue(actual);
        if ("not_empty".equals(op) || "not_blank".equals(op)) return actualPresent && !isEmptyValue(actual);
        if ("type_is".equals(op) || "type_not".equals(op) || "type_changed".equals(op)) {
            String actualType = valueType(actualPresent, actual);
            String expectedType = normalizeValueType(expected);
            boolean same = expectedType.equals(actualType);
            return "type_is".equals(op) ? same : !same;
        }
        if ("is_true".equals(op)) return actual != null && booleanValue(actual);
        if ("is_false".equals(op)) return actual != null && !booleanValue(actual);

        // 未返回字段与返回 null 都是缺失语义，但映射条件不能把它们误当作显式 null。
        if (!actualPresent || !expectedPresent) return false;

        if (MissingValueSemantics.isMissing(actual) || MissingValueSemantics.isMissing(expected)) {
            if ("==".equals(op) || "eq".equals(op)) return valuesEqual(actual, expected);
            if ("!=".equals(op) || "<>".equals(op) || "ne".equals(op)) return !valuesEqual(actual, expected);
            return false;
        }

        boolean equal = valuesEqual(actual, expected);
        if ("==".equals(op) || "eq".equals(op)) return equal;
        if ("!=".equals(op) || "<>".equals(op) || "ne".equals(op)) return !equal;

        java.math.BigDecimal actualNumber = toBigDecimal(actual);
        java.math.BigDecimal expectedNumber = toBigDecimal(expected);
        if (actualNumber != null && expectedNumber != null) {
            int cmp = actualNumber.compareTo(expectedNumber);
            if (">".equals(op)) return cmp > 0;
            if (">=".equals(op)) return cmp >= 0;
            if ("<".equals(op)) return cmp < 0;
            if ("<=".equals(op)) return cmp <= 0;
            if ("between".equals(op) || "not_between".equals(op)) {
                List<String> values = splitConditionValues(expected);
                if (values.size() < 2) return false;
                java.math.BigDecimal left = toBigDecimal(values.get(0));
                java.math.BigDecimal right = toBigDecimal(values.get(1));
                boolean inRange = left != null && right != null
                        && actualNumber.compareTo(left) >= 0
                        && actualNumber.compareTo(right) <= 0;
                return "between".equals(op) ? inRange : !inRange;
            }
        }

        String actualText = actual == null ? "" : String.valueOf(actual);
        String expectedText = expected == null ? "" : String.valueOf(expected);
        if ("contains".equals(op)) return containsValue(actual, expected);
        if ("not_contains".equals(op)) return !containsValue(actual, expected);
        if ("starts_with".equals(op)) return actualText.startsWith(expectedText);
        if ("not_starts_with".equals(op)) return !actualText.startsWith(expectedText);
        if ("ends_with".equals(op)) return actualText.endsWith(expectedText);
        if ("not_ends_with".equals(op)) return !actualText.endsWith(expectedText);
        if ("regex".equals(op) || "matches".equals(op) || "string_matches".equals(op)) {
            try {
                return Pattern.compile(expectedText).matcher(actualText).matches();
            } catch (PatternSyntaxException e) {
                return false;
            }
        }
        if ("not_regex".equals(op) || "not_matches".equals(op)) {
            try {
                return !Pattern.compile(expectedText).matcher(actualText).matches();
            } catch (PatternSyntaxException e) {
                return false;
            }
        }
        if ("in".equals(op) || "not_in".equals(op)) {
            boolean found = splitConditionValues(expected).stream().anyMatch(item -> valuesEqual(actual, item));
            return "in".equals(op) ? found : !found;
        }
        if ("contains_any".equals(op) || "contains_all".equals(op)) {
            List<String> values = splitConditionValues(expected);
            boolean matched = "contains_all".equals(op)
                    ? values.stream().allMatch(item -> containsValue(actual, item))
                    : values.stream().anyMatch(item -> containsValue(actual, item));
            return matched;
        }
        if ("has_key".equals(op) || "not_has_key".equals(op)) {
            boolean hasKey = actual instanceof Map && ((Map<?, ?>) actual).containsKey(expectedText);
            return "has_key".equals(op) ? hasKey : !hasKey;
        }
        return equal;
    }

    /**
     * 判断字段值是否应按空值处理。供 {@code compareConditionValue} 使用。
     *
     * @param value 待处理的原值
     * @return 字段值是否应按空值处理
     */
    private boolean isEmptyValue(Object value) {
        if (value == null) return true;
        if (value instanceof CharSequence) return String.valueOf(value).trim().isEmpty();
        if (value instanceof Map) return ((Map<?, ?>) value).isEmpty();
        if (value instanceof Iterable) return !((Iterable<?>) value).iterator().hasNext();
        if (value.getClass().isArray()) return Array.getLength(value) == 0;
        return false;
    }

    /**
     * 判断参与条件比较的值类型。供 {@code compareConditionValue} 使用。
     *
     * @param present 是否存在
     * @param value 待处理的原值
     * @return 值类型
     */
    private String valueType(boolean present, Object value) {
        if (!present) return "MISSING";
        if (value == null) return "NULL";
        if (value instanceof Boolean) return "BOOLEAN";
        if (value instanceof Number) return "NUMBER";
        if (value instanceof CharSequence || value instanceof Character) return "STRING";
        if (value instanceof Map) return "OBJECT";
        if (value instanceof Iterable || value.getClass().isArray()) return "ARRAY";
        return "OBJECT";
    }

    /**
     * 统一条件比较使用的类型编码。供 {@code compareConditionValue} 使用。
     *
     * @param value 待处理的原值
     * @return 值类型
     */
    private String normalizeValueType(Object value) {
        String type = value == null ? "" : String.valueOf(value).trim().toUpperCase(Locale.ROOT);
        return switch (type) {
            case "TEXT", "CHAR", "STRING" -> "STRING";
            case "BOOL", "BOOLEAN" -> "BOOLEAN";
            case "INT", "INTEGER", "LONG", "FLOAT", "DOUBLE", "DECIMAL", "NUMBER" -> "NUMBER";
            case "LIST", "ARRAY", "SET", "COLLECTION" -> "ARRAY";
            case "MAP", "OBJECT", "JSON" -> "OBJECT";
            case "NULL", "MISSING" -> type;
            default -> type;
        };
    }

    /**
     * 判断目标集合是否包含当前值。供 {@code compareConditionValue} 使用。
     *
     * @param actual 实际值
     * @param expected 预期值
     * @return 目标集合是否包含当前值
     */
    private boolean containsValue(Object actual, Object expected) {
        if (actual == null) return false;
        if (actual instanceof Map) return ((Map<?, ?>) actual).containsKey(String.valueOf(expected));
        if (actual instanceof Iterable) {
            for (Object item : (Iterable<?>) actual) {
                if (valuesEqual(item, expected)) return true;
            }
            return false;
        }
        if (actual.getClass().isArray()) {
            int length = Array.getLength(actual);
            for (int i = 0; i < length; i++) {
                if (valuesEqual(Array.get(actual, i), expected)) return true;
            }
            return false;
        }
        return String.valueOf(actual).contains(String.valueOf(expected));
    }

    /**
     * 拆分多值匹配条件。供 {@code compareConditionValue} 使用。
     *
     * @param value 待处理的原值
     * @return 条件取值列表
     */
    private List<String> splitConditionValues(Object value) {
        if (value instanceof Iterable) {
            List<String> result = new ArrayList<>();
            for (Object item : (Iterable<?>) value) {
                if (item != null && hasText(String.valueOf(item))) result.add(String.valueOf(item).trim());
            }
            return result;
        }
        String text = value == null ? "" : String.valueOf(value);
        String[] parts = text.split(",");
        List<String> result = new ArrayList<>();
        for (String part : parts) {
            if (hasText(part)) result.add(part.trim());
        }
        return result;
    }

    /**
     * 根据响应判断本次供应商调用是否满足计费条件。调用入口见 {@code logDatasourceCall}。
     *
     * @param billingCondition 计费条件
     * @param response 本次响应的字段和值
     * @return 根据响应判断本次供应商调用是否满足计费条件
     */
    boolean matchesBillingCondition(String billingCondition, Map<String, Object> response) {
        if (!hasText(billingCondition)) {
            return true;
        }
        Map<String, Object> condition = parseJsonMap(billingCondition);
        String mode = firstText(condition.get("mode"), condition.get("billingMode"));
        if ("QUERY".equalsIgnoreCase(mode)) {
            return true;
        }
        Object tree = condition.containsKey("condition") ? condition.get("condition") : condition;
        return responseConditionMatches(tree, response, response == null ? null : response.get("body"));
    }

    /**
     * 校验返回内容是否满足配置的响应条件。调用入口见 {@code doInvoke}。
     *
     * @param conditionConfig 条件配置
     * @param response 本次响应的字段和值
     * @return 返回内容是否满足配置的响应条件
     */
    boolean matchesResponseCondition(String conditionConfig, Map<String, Object> response) {
        if (!hasText(conditionConfig)) {
            return true;
        }
        Map<String, Object> condition = parseJsonMap(conditionConfig);
        Object tree = condition.containsKey("condition") ? condition.get("condition") : condition;
        return responseConditionMatches(tree, response, response == null ? null : response.get("body"));
    }

    /**
     * 判断成功请求是否应当计费。供 {@code invokeAndRecord} 使用。
     *
     * @param apiConfig 外数接口配置
     * @param result 用于保存计算结果的键值映射
     * @return 成功请求是否应当计费
     */
    private boolean shouldRecordSuccessBilling(RuleExternalApiConfig apiConfig, Map<String, Object> result) {
        JSONObject spec = ExternalApiRequestPlan.specification(apiConfig);
        JSONArray branches = spec == null ? null : spec.getJSONArray("billingBranches");
        if (branches != null && !branches.isEmpty()) {
            for (Object raw : branches) {
                JSONObject branch = JSON.parseObject(JSON.toJSONString(raw));
                if (matchesResponseCondition(JSON.toJSONString(branch.get("condition")), result)) return branch.getBooleanValue("bill");
            }
            return false;
        }
        return matchesBillingCondition(apiConfig.getBillingCondition(), result);
    }

    /**
     * 判断调用失败时是否仍需生成费用记录。供 {@code invokeSelected} 使用。
     *
     * @param apiConfig 外数接口配置
     * @param trace 当前追踪信息
     * @return 调用失败时是否仍需生成费用记录
     */
    private boolean shouldRecordFailedBilling(RuleExternalApiConfig apiConfig, InvokeTrace trace) {
        if (trace == null || !trace.requestIssued) {
            return false;
        }
        if (ExternalApiRequestPlan.specification(apiConfig) != null) {
            Map<String, Object> failed = new LinkedHashMap<>();
            failed.put("success", false);
            failed.put("body", trace.responseBody);
            failed.put("httpStatus", trace.responseStatus);
            failed.put("responseStatus", trace.responseStatus);
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("httpStatus", trace.responseStatus);
            response.put("body", trace.responseBody);
            failed.put("response", trace.responseDetails == null ? response : trace.responseDetails);
            failed.put("errorMessage", trace.responseBody == null ? "外数调用失败" : "供应商响应未满足成功条件");
            attachExternalCall(failed, trace);
            return shouldRecordSuccessBilling(apiConfig, failed);
        }
        Map<String, Object> condition = parseJsonMap(apiConfig.getBillingCondition());
        String mode = firstText(condition.get("mode"), condition.get("billingMode"));
        return !("HIT".equalsIgnoreCase(mode));
    }

    /**
     * 比较转换后的两个业务值。供 {@code containsValue} 使用。
     *
     * @param actual 实际值
     * @param expected 预期值
     * @return 满足条件时返回 true，否则返回 false
     */
    private boolean valuesEqual(Object actual, Object expected) {
        if (actual == null || expected == null) {
            return actual == expected;
        }
        java.math.BigDecimal actualNumber = toBigDecimal(actual);
        java.math.BigDecimal expectedNumber = toBigDecimal(expected);
        if (actualNumber != null && expectedNumber != null) {
            return actualNumber.compareTo(expectedNumber) == 0;
        }
        return String.valueOf(actual).equals(String.valueOf(expected));
    }

    /**
     * 按十进制数值比较要求转换字段。供 {@code valuesEqual} 使用。
     *
     * @param value 转换前的原始值
     * @return 精确小数，无可用值时返回 null
     */
    private java.math.BigDecimal toBigDecimal(Object value) {
        if (value instanceof Number || value instanceof String) {
            try {
                return new java.math.BigDecimal(String.valueOf(value));
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    /**
     * 将条件值转换为布尔值。供 {@code invokeAndRecord} 使用。
     *
     * @param value 待处理的原值
     * @return 本次操作是否成功
     */
    private boolean booleanValue(Object value) {
        if (value instanceof Boolean) {
            return (Boolean) value;
        }
        return value != null && "true".equalsIgnoreCase(String.valueOf(value));
    }

    /**
     * 解析请求映射所需的实际值。供 {@code applyAuth} 使用。
     *
     * @param value 待处理的原值
     * @param params 本次调用的业务参数，键为字段原名
     * @return 请求映射所需的实际值
     */
    private Object resolveValue(Object value, Map<String, Object> params) {
        return resolveValue(value, params, frozenExpressionPaths());
    }

    /**
     * 解析请求映射所需的实际值。供 {@code applyAuth} 使用。
     *
     * @param value 待处理的原值
     * @param params 本次调用的业务参数，键为字段原名
     * @param paths 待处理的路径集合
     * @return 请求映射所需的实际值
     */
    private Object resolveValue(Object value, Map<String, Object> params, Map<String, String> paths) {
        if (value instanceof String) {
            String text = (String) value;
            if (text.startsWith("$.")) {
                return readPath(params, text.substring(2));
            }
            if (text.contains("${")) {
                return resolveTemplate(text, params);
            }
        }
        if (value instanceof Map && ((Map<?, ?>) value).get("kind") instanceof String) {
            return ExternalApiRequestPlan.evaluate(value, params, paths == null ? Map.of() : paths);
        }
        if (value instanceof Map) {
            Map<String, Object> map = parseNestedMap(value);
            Map<String, Object> resolved = new LinkedHashMap<>();
            for (Map.Entry<String, Object> entry : map.entrySet()) {
                resolved.put(entry.getKey(), resolveValue(entry.getValue(), params, paths));
            }
            return resolved;
        }
        return value;
    }

    /**
     * 将输入字段替换到模板中。供 {@code buildBody} 使用。
     *
     * @param template 模板
     * @param params 本次调用的业务参数，键为字段原名
     * @return 模板
     */
    private String resolveTemplate(String template, Map<String, Object> params) {
        String result = template;
        int start = result.indexOf("${");
        while (start >= 0) {
            int end = result.indexOf("}", start);
            if (end < 0) {
                throw new IllegalArgumentException("请求模板占位符未闭合");
            }
            String path = result.substring(start + 2, end).trim();
            if (!containsPath(params, path)) {
                throw new IllegalArgumentException("请求模板占位变量未配置: " + path);
            }
            Object value = readPath(params, path);
            if (value == null) {
                throw new IllegalArgumentException("请求模板占位变量为 null，无法嵌入字符串: " + path);
            }
            result = result.substring(0, start) + String.valueOf(value) + result.substring(end + 1);
            start = result.indexOf("${", start + String.valueOf(value).length());
        }
        return result;
    }

    /**
     * 按路径从对象、数组或字段映射中读取目标值。供 {@code resolveValue} 使用。
     *
     * @param root 遍历的根节点
     * @param path 需要定位的路径
     * @return 路径，无可用值时返回 null
     */
    private Object readPath(Object root, String path) {
        if (root == null || path == null || path.trim().isEmpty()) {
            return root;
        }
        String normalized = normalizePath(path);
        Object current = root;
        for (String part : pathSegments(normalized)) {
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

    /**
     * 读取路径值，避免把显式空值当作字段缺失。供 {@code readMappedPathValue} 使用。
     *
     * @param root 遍历的根节点
     * @param path 需要定位的路径
     * @return 路径读取
     */
    private PathRead readPathValue(Object root, String path) {
        if (root == null) return new PathRead(false, null);
        if (path == null || path.trim().isEmpty()) return new PathRead(true, root);
        String normalized = normalizePath(path);
        PathRead value = readPathParts(root, normalized);
        return !value.present && normalized.startsWith("body.")
                ? readPathParts(root, normalized.substring("body.".length())) : value;
    }

    /**
     * 解析数组访问位置。供 {@code readPath} 使用。
     *
     * @param text 输入文本
     * @return 数组访问位置，无可用值时返回 null
     */
    private Integer parseIndex(String text) {
        try {
            return Integer.valueOf(text);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 按路径片段逐层读取返回数据。供 {@code readPathValue} 使用。
     *
     * @param root 遍历的根节点
     * @param path 需要定位的路径
     * @return 路径读取
     */
    private PathRead readPathParts(Object root, String path) {
        if (path == null || path.isEmpty()) return new PathRead(true, root);
        Object current = root;
        for (String part : pathSegments(path)) {
            if (current instanceof Map<?, ?> map) {
                if (!map.containsKey(part)) return new PathRead(false, null);
                current = map.get(part);
            } else if (current instanceof List<?> list) {
                Integer index = parseIndex(part);
                if (index == null || index < 0 || index >= list.size()) return new PathRead(false, null);
                current = list.get(index);
            } else if (current != null && current.getClass().isArray()) {
                Integer index = parseIndex(part);
                if (index == null || index < 0 || index >= Array.getLength(current)) return new PathRead(false, null);
                current = Array.get(current, index);
            } else {
                return new PathRead(false, null);
            }
        }
        return new PathRead(true, current);
    }

    /**
     * 整理字段路径的表示。供 {@code readPath} 使用。
     *
     * @param path 需要定位的路径
     * @return 字段路径的表示
     */
    private String normalizePath(String path) {
        String value = path == null ? "" : path.trim();
        if (value.startsWith("$.")) return value.substring(2);
        if (value.startsWith("$")) return value.substring(1);
        return value;
    }

    /**
     * 将字段路径拆成属性和数组下标。供 {@code readPath} 使用。
     *
     * @param path 需要定位的路径
     * @return 路径片段列表
     */
    private List<String> pathSegments(String path) {
        List<String> result = new ArrayList<>();
        StringBuilder token = new StringBuilder();
        for (int i = 0; i < path.length(); i++) {
            char current = path.charAt(i);
            if (current == '.') {
                if (token.length() > 0) { result.add(token.toString()); token.setLength(0); }
                continue;
            }
            if (current == '[') {
                if (token.length() > 0) { result.add(token.toString()); token.setLength(0); }
                int close = path.indexOf(']', i + 1);
                if (close < 0) { token.append(path.substring(i)); break; }
                String part = path.substring(i + 1, close).trim();
                if (part.length() >= 2 && ((part.startsWith("'") && part.endsWith("'"))
                        || (part.startsWith("\"") && part.endsWith("\"")))) {
                    part = part.substring(1, part.length() - 1);
                }
                if (!part.isEmpty()) result.add(part);
                i = close;
                continue;
            }
            token.append(current);
        }
        if (token.length() > 0) result.add(token.toString());
        return result;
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

    /**
     * 复制键值数据，供本次调用独立修改。供 {@code doInvoke} 使用。
     *
     * @param source 供读取或转换的源数据
     * @return 以字符串为键的字段表
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> copyMap(Map<?, ?> source) {
        if (source == null) return new LinkedHashMap<>();
        Object copy = JSON.parse(com.hengshucredit.rule.server.artifact.CanonicalJson.write(source));
        if (copy instanceof Map<?, ?> map) {
            Map<String, Object> result = new LinkedHashMap<>();
            map.forEach((key, value) -> result.put(String.valueOf(key), value));
            return result;
        }
        return new LinkedHashMap<>();
    }

    /**
     * 将输入转换为字符串。供 {@code applyAuth} 使用。
     *
     * @param value 转换前的原始值
     * @return 字符串值
     */
    private String stringValue(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    /**
     * 取得值的文本表示。
     *
     * @param value 待处理的原值
     * @return 值的文本表示
     */
    private String textValue(Object value) {
        String text = stringValue(value).trim();
        return text.isEmpty() ? null : text;
    }

    /**
     * 按调用方传入的顺序选择首个有效文本。
     *
     * @param values 同一上下文中的值集合
     * @return 按顺序找到的首个有效文本
     */
    private String firstText(Object... values) {
        if (values == null) {
            return "";
        }
        for (Object value : values) {
            if (value != null && !String.valueOf(value).trim().isEmpty()) {
                return String.valueOf(value).trim();
            }
        }
        return "";
    }

    /**
     * 记录令牌缓存的命中或刷新情况。供 {@code requestToken} 使用。
     *
     * @param datasource 供应商连接与鉴权配置
     * @param apiConfig 外数接口配置
     * @param actionType 动作类型
     * @param cacheKey 缓存读写使用的键
     * @param cacheStatus 缓存状态
     * @param success 本次处理是否成功
     */
    private void logTokenCacheEvent(RuleExternalDatasource datasource, RuleExternalApiConfig apiConfig,
                                    String actionType, String cacheKey, String cacheStatus,
                                    boolean success) {
        if (runtimeCallLogService == null || Integer.valueOf(0).equals(apiConfig.getTokenLogEnabled())) {
            return;
        }
        RuleRuntimeCallLog log = new RuleRuntimeCallLog();
        log.setModuleType("DATASOURCE");
        log.setActionType(actionType);
        log.setProjectId(resolveRuntimeProjectId(datasource));
        log.setDatasourceId(datasource.getId());
        log.setTargetRefId(ExternalApiTrialContext.resourceId(apiConfig.getId()));
        log.setRootTraceId(java.util.Objects.toString(invocationRootTraceId(), null));
        log.setTargetCode(apiConfig.getApiCode());
        log.setTargetName(apiConfig.getApiName());
        log.setSuccess(success ? 1 : 0);
        log.setRequestSuccess(success ? 1 : 0);
        log.setProviderRequest(0);
        log.setCacheKey(cacheKey);
        log.setTokenCacheStatus(cacheStatus);
        runtimeCallLogService.safeSave(log);
    }

    /**
     * 记录令牌服务的调用结果。供 {@code requestTokenFromProvider} 使用。
     *
     * @param datasource 供应商连接与鉴权配置
     * @param apiConfig 外数接口配置
     * @param params 本次调用的业务参数，键为字段原名
     * @param refresh 是否刷新
     * @param cacheKey 缓存读写使用的键
     * @param method 调用方法
     * @param tokenUrl 令牌地址
     * @param headers 请求或响应的头字段
     * @param body 请求内容
     * @param responseStatus 响应状态
     * @param success 本次处理是否成功
     * @param ttlSeconds 有效期，单位为秒
     * @param errorMessage 失败的具体说明
     * @param originalResponseBody 原始响应体
     * @param costTimeMs 本次调用耗时，单位为毫秒
     */
    private void logTokenCall(RuleExternalDatasource datasource, RuleExternalApiConfig apiConfig, Map<String, Object> params,
                              boolean refresh, String cacheKey, HttpMethod method, String tokenUrl,
                              HttpHeaders headers, Object body, Integer responseStatus,
                              boolean success, Integer ttlSeconds, String errorMessage,
                              String originalResponseBody, long costTimeMs) {
        if (runtimeCallLogService == null || Integer.valueOf(0).equals(apiConfig.getTokenLogEnabled())) {
            return;
        }
        RuleRuntimeCallLog log = new RuleRuntimeCallLog();
        log.setModuleType("DATASOURCE");
        log.setActionType(success ? (refresh ? "TOKEN_REFRESH" : "TOKEN_FETCH") : "TOKEN_FETCH_FAILED");
        log.setProjectId(resolveRuntimeProjectId(datasource));
        log.setDatasourceId(datasource.getId());
        log.setTargetRefId(ExternalApiTrialContext.resourceId(apiConfig.getId()));
        log.setRootTraceId(java.util.Objects.toString(invocationRootTraceId(), null));
        log.setTargetCode(apiConfig.getApiCode());
        log.setTargetName(apiConfig.getApiName());
        log.setSuccess(success ? 1 : 0);
        log.setRequestSuccess(success ? 1 : 0);
        log.setProviderRequest(1);
        log.setCacheStatus(refresh ? "REFRESH" : "MISS");
        log.setCacheKey(cacheKey);
        log.setTokenCacheStatus(success ? (refresh ? "REFRESH" : "FETCH")
                : (refresh ? "REFRESH_FAILED" : "FETCH_FAILED"));
        log.setRequestMethod(method == null ? null : method.name());
        log.setRequestUrl(maskUrlForLog(tokenUrl));
        log.setRequestHeaders(runtimeCallLogService.toJson(headersToLog(headers)));
        log.setRequestBody(runtimeCallLogService.toJson(maskSensitiveForLog(body)));
        String originalRequestBody = rawPayload(body);
        ExternalApiPayloadCapturePolicy.Capture requestCapture = capturePayload(
                apiConfig, "request", originalRequestBody, body, params);
        log.setRawRequestBody(requestCapture.capturedBody());
        log.setRawRequestMetadata(runtimeCallLogService.toJson(requestCapture.metadata()));
        log.setOriginalRequestBody(ExternalApiPayloadCapturePolicy.originalBody(
                apiConfig.getPayloadCaptureConfig(), "request", originalRequestBody, requestCapture));
        log.setResponseStatus(responseStatus);
        Map<String, Object> responseSummary = new LinkedHashMap<>();
        responseSummary.put("tokenReceived", success);
        if (ttlSeconds != null) responseSummary.put("ttlSeconds", ttlSeconds);
        log.setResponseBody(runtimeCallLogService.toJson(responseSummary));
        ExternalApiPayloadCapturePolicy.Capture responseCapture = capturePayload(
                apiConfig, "response", originalResponseBody, null, params);
        log.setRawResponseBody(responseCapture.capturedBody());
        log.setRawResponseMetadata(runtimeCallLogService.toJson(responseCapture.metadata()));
        log.setOriginalResponseBody(ExternalApiPayloadCapturePolicy.originalBody(
                apiConfig.getPayloadCaptureConfig(), "response", originalResponseBody, responseCapture));
        log.setErrorType(success ? null : "TOKEN_FETCH_FAILED");
        log.setErrorMessage(errorMessage);
        log.setCostTimeMs(costTimeMs);
        applyPayloadStorage(apiConfig, log);
        runtimeCallLogService.safeSave(log);
    }

    /**
     * 记录一次供应商请求尝试及耗时。供 {@code exchangeHttp} 使用。
     *
     * @param apiConfig 外数接口配置
     * @param datasource 供应商连接与鉴权配置
     * @param prepared 本次准备阶段得到的配置或数据
     * @param trace 当前追踪信息
     * @param attemptNo 同一订单的执行尝试序号
     * @param responseStatus 响应状态
     * @param responseBody 响应体
     * @param rawResponseBody 原始响应体
     * @param error 捕获的{@code RuntimeException}，用于保留原始失败原因
     * @param costTimeMs 本次调用耗时，单位为毫秒
     */
    private void logApiAttempt(RuleExternalApiConfig apiConfig, RuleExternalDatasource datasource,
                               PreparedHttpRequest prepared, InvokeTrace trace, int attemptNo,
                               Integer responseStatus, Object responseBody, String rawResponseBody,
                               RuntimeException error,
                               long costTimeMs) {
        if (runtimeCallLogService == null) return;
        RuleRuntimeCallLog log = new RuleRuntimeCallLog();
        if (trace.runtimeTrace != null) {
            log.setTraceId(trace.runtimeTrace.getTraceId());
            log.setRuleTraceId(trace.runtimeTrace.getRuleTraceId());
        }
        log.setModuleType("DATASOURCE");
        log.setActionType(ExternalApiTrialContext.current() == null ? "API_ATTEMPT" : "API_DRAFT_ATTEMPT");
        Object rootId = com.hengshucredit.rule.core.engine.RuntimeContextBridge.currentContext().rootRule().get("traceId");
        if (rootId != null) log.setRootTraceId(String.valueOf(rootId));
        log.setProjectId(resolveRuntimeProjectId(datasource));
        log.setDatasourceId(datasource.getId());
        log.setRequestId(prepared.headers.getFirst("X-Request-Id"));
        log.setCallId(trace.callId);
        log.setTargetRefId(ExternalApiTrialContext.resourceId(apiConfig.getId()));
        if (ExternalApiTrialContext.current() != null) log.setRootTraceId(ExternalApiTrialContext.current().trialId);
        log.setTargetCode(apiConfig.getApiCode());
        log.setTargetName(apiConfig.getApiName());
        log.setSuccess(error == null ? 1 : 0);
        log.setRequestSuccess(error == null ? 1 : 0);
        log.setProviderRequest(1);
        log.setCacheStatus(trace.cacheStatus);
        log.setCacheKey(trace.cacheKey);
        log.setAttemptNo(attemptNo);
        log.setCircuitState(trace.circuitState);
        log.setTokenCacheStatus(prepared.tokenCacheStatus);
        log.setRequestMethod(prepared.method.name());
        log.setRequestUrl(requestUrlForLog(prepared));
        log.setRequestHeaders(runtimeCallLogService.toJson(headersToLog(prepared.headers)));
        log.setRequestParams(runtimeCallLogService.toJson(maskSensitiveForLog(trace.requestParams)));
        ExternalApiPayloadCapturePolicy.Capture requestCapture = capturePayload(
                apiConfig, "request", rawRequestPayload(prepared.requestBody, prepared.headers.getContentType()),
                trace.processedRequestBody, prepared.sourceParams);
        if (!compactPayload(apiConfig, "request")) log.setRequestBody(runtimeCallLogService.toJson(maskSensitiveForLog(
                payloadForLog(prepared.requestBody, requestCapture.capturedBody(), requestCapture.metadata()))));
        log.setRawRequestBody(requestCapture.capturedBody());
        log.setRawRequestMetadata(runtimeCallLogService.toJson(requestCapture.metadata()));
        log.setOriginalRequestBody(ExternalApiPayloadCapturePolicy.originalBody(
                apiConfig.getPayloadCaptureConfig(), "request",
                rawRequestPayload(prepared.requestBody, prepared.headers.getContentType()), requestCapture));
        log.setResponseStatus(responseStatus);
        ExternalApiPayloadCapturePolicy.Capture responseCapture = capturePayload(
                apiConfig, "response", rawResponseBody, trace.processedResponseBody, prepared.sourceParams);
        if (!compactPayload(apiConfig, "response")) log.setResponseBody(runtimeCallLogService.toJson(maskSensitiveForLog(
                payloadForLog(responseBody, responseCapture.capturedBody(), responseCapture.metadata()))));
        log.setRawResponseBody(responseCapture.capturedBody());
        log.setRawResponseMetadata(runtimeCallLogService.toJson(responseCapture.metadata()));
        log.setOriginalResponseBody(ExternalApiPayloadCapturePolicy.originalBody(
                apiConfig.getPayloadCaptureConfig(), "response", rawResponseBody, responseCapture));
        log.setTraceSteps(runtimeCallLogService.toJson(trace.traceSteps));
        log.setErrorType(errorType(error));
        log.setErrorMessage(error == null ? null : error.getMessage());
        log.setCostTimeMs(costTimeMs);
        applyPayloadStorage(apiConfig, log);
        runtimeCallLogService.safeSave(log);
    }

    /**
     * 按异常类型标识失败原因。供 {@code logApiAttempt} 使用。
     *
     * @param error 捕获的{@code Throwable}，用于保留原始失败原因
     * @return 错误类型，无可用值时返回 null
     */
    private String errorType(Throwable error) {
        if (error == null) return null;
        Throwable current = error;
        while (current != null) {
            if (current instanceof ApiHttpClientRegistry.PoolBusyException) {
                return ((ApiHttpClientRegistry.PoolBusyException) current).getErrorType();
            }
            if (current.getCause() == null) break;
            current = current.getCause();
        }
        return current.getClass().getSimpleName();
    }

    /**
     * 提取未经展示处理的原始报文。供 {@code doInvoke} 使用。
     *
     * @param value 待处理的原值
     * @return 实际接收到的原始报文
     */
    private String rawPayload(Object value) {
        if (value == null) return null;
        if (value instanceof String) return (String) value;
        try {
            return JSON.toJSONString(value);
        } catch (RuntimeException ignored) {
            return String.valueOf(value);
        }
    }

    /**
     * 将可用值转换为字符串，缺失时返回空引用。供 {@code restoreTraceMetadata} 使用。
     *
     * @param value 待处理的原值
     * @return 字符串或空值
     */
    private String stringOrNull(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    /**
     * 取得用于诊断的原始请求内容。供 {@code logApiAttempt} 使用。
     *
     * @param value 待处理的原值
     * @param contentType 媒体类型
     * @return 原始请求载荷
     */
    private String rawRequestPayload(Object value, MediaType contentType) {
        if (value instanceof MultiValueMap && contentType != null
                && MediaType.APPLICATION_FORM_URLENCODED.includes(contentType)) {
            StringBuilder body = new StringBuilder();
            for (Map.Entry<?, ?> entry : ((MultiValueMap<?, ?>) value).entrySet()) {
                Object key = entry.getKey();
                Object values = entry.getValue();
                if (!(values instanceof Iterable)) continue;
                for (Object item : (Iterable<?>) values) {
                    if (body.length() > 0) body.append('&');
                    body.append(urlEncode(String.valueOf(key))).append('=').append(urlEncode(String.valueOf(item)));
                }
            }
            return body.toString();
        }
        return rawPayload(value);
    }

    /**
     * 生成精简报文供日志使用。供 {@code logApiAttempt} 使用。
     *
     * @param api 当前接口配置
     * @param side 需要比较的一侧
     * @return 本次操作是否成功
     */
    private boolean compactPayload(RuleExternalApiConfig api, String side) {
        return api.getPayloadCaptureConfig() != null && ExternalApiPayloadCapturePolicy.storageMode(api.getPayloadCaptureConfig(), side)
                != ExternalApiPayloadCapturePolicy.StorageMode.LEGACY;
    }

    /**
     * 按报文策略处理需要单独留存的内容。供 {@code logTokenCall} 使用。
     *
     * @param api 当前接口配置
     * @param log 模块调用日志
     */
    private void applyPayloadStorage(RuleExternalApiConfig api, RuleRuntimeCallLog log) {
        if (api == null || !hasText(api.getPayloadCaptureConfig())) return;
        for (String side : List.of("request", "response")) {
            var mode = ExternalApiPayloadCapturePolicy.storageMode(api.getPayloadCaptureConfig(), side);
            if (mode == ExternalApiPayloadCapturePolicy.StorageMode.LEGACY) continue;
            boolean request = "request".equals(side);
            String rawMetadata = request ? log.getRawRequestMetadata() : log.getRawResponseMetadata();
            var metadata = rawMetadata == null ? new JSONObject() : JSON.parseObject(rawMetadata);
            metadata.put("storageMode", mode.name());
            boolean originalOnly = mode == ExternalApiPayloadCapturePolicy.StorageMode.ORIGINAL_ONLY;
            boolean processedOnly = mode == ExternalApiPayloadCapturePolicy.StorageMode.PROCESSED_ONLY;
            if (request) {
                log.setRequestBody(null);
                log.setRequestParams(null);
                if (originalOnly) log.setRawRequestBody(null);
                if (processedOnly) log.setOriginalRequestBody(null);
                log.setRawRequestMetadata(metadata.toJSONString());
            } else {
                log.setResponseBody(null);
                if (originalOnly) log.setRawResponseBody(null);
                if (processedOnly) log.setOriginalResponseBody(null);
                log.setRawResponseMetadata(metadata.toJSONString());
            }
        }
    }

    /**
     * 生成日志可记录的请求或响应副本。供 {@code logApiAttempt} 使用。
     *
     * @param original 修改前的原始数据
     * @param capturedBody 采集结果请求体
     * @param metadata 关联元数据
     * @return 日志可记录的请求或响应副本
     */
    private Object payloadForLog(Object original, String capturedBody, Map<String, Object> metadata) {
        if (metadata != null && "FAILED".equals(String.valueOf(metadata.get("status")))) {
            return java.util.Collections.singletonMap("omitted", true);
        }
        if (metadata != null && "UNAVAILABLE".equals(String.valueOf(metadata.get("status")))
                && "PROCESSED".equals(String.valueOf(metadata.get("source")))) {
            return java.util.Collections.singletonMap("omitted", true);
        }
        if (capturedBody == null || metadata == null) return original;
        String status = String.valueOf(metadata.get("status"));
        String source = String.valueOf(metadata.get("source"));
        if ("FILTERED".equals(status) || source.contains("DECRYPTED")) {
            Object parsed = parseJsonOrRaw(capturedBody);
            return parsed == null ? capturedBody : parsed;
        }
        return original;
    }

    /**
     * 准备接口脚本可访问的变量。供 {@code capturePayload} 使用。
     *
     * @param config 当前使用的接口或鉴权配置
     * @param params 本次调用的业务参数，键为字段原名
     * @return 接口脚本可访问的变量
     */
    private Map<String, Object> scriptVariables(RuleExternalApiConfig config, Map<String, Object> params) {
        if (ExternalApiAuthConfig.inputs(config.getAuthApiConfig()).get("scriptVariables") == null) return Map.of();
        RuleExternalDatasource owner = invocationDatasource(config);
        return ExternalApiAuthConfig.resolveVariables(config.getAuthApiConfig(), params == null ? Map.of() : params,
                invocationPaths(owner == null ? null : owner.getProjectId()));
    }

    /**
     * 按阶段采集供应商请求及响应副本。供 {@code doInvoke} 使用。
     *
     * @param config 当前使用的接口或鉴权配置
     * @param phase 阶段
     * @param originalBody 原始请求体
     * @param processedBody 已处理的请求体
     * @param params 本次调用的业务参数，键为字段原名
     * @return 采集结果
     */
    private ExternalApiPayloadCapturePolicy.Capture capturePayload(RuleExternalApiConfig config,
                                                                    String phase,
                                                                    String originalBody,
                                                                    Object processedBody, Map<String, Object> params) {
        String captureConfig = config == null ? null : config.getPayloadCaptureConfig();
        Map<String, Object> variables = config == null
                ? java.util.Collections.emptyMap()
                : scriptVariables(config, params);
        return ExternalApiPayloadCapturePolicy.capture(captureConfig, phase, originalBody, processedBody, variables);
    }

    /**
     * 对地址参数进行URL编码。供 {@code rawRequestPayload} 使用。
     *
     * @param value 待处理的原值
     * @return 编码后的地址参数
     */
    private String urlEncode(String value) {
        try {
            return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8);
        } catch (Exception ignored) {
            return value == null ? "" : value;
        }
    }

    /**
     * 隐去日志地址中可能含凭据的字段。供 {@code logTokenCall} 使用。
     *
     * @param url 地址
     * @return 可以写入日志的请求地址
     */
    private String maskUrlForLog(String url) {
        if (!hasText(url) || url.indexOf('?') < 0) return url;
        try {
            int queryIndex = url.indexOf('?');
            String baseUrl = url.substring(0, queryIndex);
            MultiValueMap<String, String> query = UriComponentsBuilder.fromUriString(url)
                    .build(false).getQueryParams();
            UriComponentsBuilder builder = UriComponentsBuilder.fromUriString(baseUrl);
            for (Map.Entry<String, List<String>> entry : query.entrySet()) {
                for (String value : entry.getValue()) {
                    builder.queryParam(entry.getKey(), isSensitiveKey(entry.getKey()) ? "******" : value);
                }
            }
            return builder.build(false).encode(StandardCharsets.UTF_8).toUriString();
        } catch (RuntimeException ignored) {
            return url.substring(0, url.indexOf('?')) + "?******";
        }
    }

    /**
     * 记录数据源调用的状态及耗时。供 {@code billingFailure} 使用。
     *
     * @param apiConfig 外数接口配置
     * @param datasource 供应商连接与鉴权配置
     * @param trace 当前追踪信息
     * @param success 本次处理是否成功
     * @param response 本次响应的字段和值
     * @param errorMessage 失败的具体说明
     * @param costTimeMs 本次调用耗时，单位为毫秒
     */
    private void logDatasourceCall(RuleExternalApiConfig apiConfig, RuleExternalDatasource datasource, InvokeTrace trace,
                                   boolean success, Map<String, Object> response, String errorMessage, long costTimeMs) {
        if (runtimeTraceService != null && trace != null) {
            runtimeTraceService.completeModule(trace.runtimeTrace, success, errorMessage, costTimeMs);
        }
        if (runtimeCallLogService == null) {
            return;
        }
        RuleRuntimeCallLog log = new RuleRuntimeCallLog();
        if (trace != null && trace.runtimeTrace != null) {
            log.setTraceId(trace.runtimeTrace.getTraceId());
            log.setRuleTraceId(trace.runtimeTrace.getRuleTraceId());
        }
        if (trace != null) log.setCallId(trace.callId);
        log.setModuleType("DATASOURCE");
        log.setActionType(ExternalApiTrialContext.current() != null ? "API_DRAFT_INVOKE"
                : apiConfig.isBillingSuppressed() ? "API_WORKFLOW_STEP" : "API_INVOKE");
        var context = com.hengshucredit.rule.core.engine.RuntimeContextBridge.currentContext();
        Object rootTraceId = context.rootRule().get("traceId");
        if (rootTraceId != null) {
            log.setRootTraceId(String.valueOf(rootTraceId));
        }
        if (rootTraceId != null && !apiConfig.isBillingSuppressed()) {
            Map<String, Object> fields = new LinkedHashMap<>();
            context.externalFieldPaths(apiConfig.getId()).forEach((key, path) ->
                    fields.put(key, response == null ? null : VariableSourceResolver.readPath(response, path)));
            log.setHistoryFields(JSON.toJSONString(fields, com.alibaba.fastjson.serializer.SerializerFeature.WriteMapNullValue));
        }
        log.setProjectId(resolveRuntimeProjectId(datasource));
        log.setDatasourceId(datasource.getId());
        log.setTargetRefId(ExternalApiTrialContext.resourceId(apiConfig.getId()));
        if (ExternalApiTrialContext.current() != null) log.setRootTraceId(ExternalApiTrialContext.current().trialId);
        log.setTargetCode(apiConfig.getApiCode());
        log.setTargetName(apiConfig.getApiName());
        log.setSuccess(success ? 1 : 0);
        Map<String, Object> conditionResponse = conditionResponse(response, trace);
        boolean requestSuccess = hasText(apiConfig.getSuccessCondition())
                ? hasProviderResponse(response, trace)
                    && matchesResponseCondition(apiConfig.getSuccessCondition(), conditionResponse)
                : defaultRequestSuccess(success, conditionResponse);
        log.setRequestSuccess(requestSuccess ? 1 : 0);
        if (trace == null || trace.stepBilling == null)
            log.setFound(requestSuccess && matchesBillingCondition(apiConfig.getBillingCondition(), conditionResponse) ? 1 : 0);
        if (trace != null) {
            log.setRequestMethod(trace.requestMethod);
            log.setRequestUrl(trace.requestUrl);
            Object requestId = trace.requestHeaders == null ? null : trace.requestHeaders.get("X-Request-Id");
            log.setRequestId(requestId == null ? null : String.valueOf(requestId));
            log.setAttemptNo(trace.providerAttemptNo);
            log.setCircuitState(trace.circuitState);
            log.setTokenCacheStatus(trace.tokenCacheStatus);
            log.setRequestHeaders(runtimeCallLogService.toJson(trace.requestHeaders));
            log.setRequestParams(runtimeCallLogService.toJson(maskSensitiveForLog(trace.requestParams)));
            if (!compactPayload(apiConfig, "request")) log.setRequestBody(runtimeCallLogService.toJson(maskSensitiveForLog(
                    payloadForLog(trace.requestBody, trace.rawRequestBody, trace.rawRequestMetadata))));
            log.setRawRequestBody(trace.rawRequestBody);
            log.setRawRequestMetadata(runtimeCallLogService.toJson(trace.rawRequestMetadata));
            log.setOriginalRequestBody(trace.originalRequestBody);
            log.setTraceSteps(runtimeCallLogService.toJson(trace.traceSteps));
            Object responseStatus = trace.responseStatus == null ? conditionResponse.get("httpStatus") : trace.responseStatus;
            log.setResponseStatus(responseStatus instanceof Number ? ((Number) responseStatus).intValue() : null);
            log.setProviderRequest(trace.requestIssued ? 1 : 0);
            log.setCacheStatus(trace.cacheStatus);
            log.setCacheKey(trace.cacheKey);
        }
        Object responseForLog = response != null ? response : (trace == null ? null : trace.responseBody);
        if (trace != null && !compactPayload(apiConfig, "response")) responseForLog = payloadForLog(responseForLog, trace.rawResponseBody, trace.rawResponseMetadata);
        if (!compactPayload(apiConfig, "response")) log.setResponseBody(runtimeCallLogService.toJson(maskSensitiveForLog(responseForLog)));
        log.setRawResponseBody(trace == null ? null : trace.rawResponseBody);
        log.setRawResponseMetadata(runtimeCallLogService.toJson(trace == null ? null : trace.rawResponseMetadata));
        log.setOriginalResponseBody(trace == null ? null : trace.originalResponseBody);
        log.setErrorType(errorMessage == null ? null : "API_INVOKE_FAILED");
        log.setErrorMessage(errorMessage);
        log.setCostTimeMs(costTimeMs);
        applyPayloadStorage(apiConfig, log);
        runtimeCallLogService.safeSave(log);
    }

    /**
     * 全局数据源被项目规则调用时，日志必须归属实际执行项目，便于业务令牌按项目取回。
     *
     * @param datasource 供应商连接与鉴权配置
     * @return 运行时项目主键
     */
    private Long resolveRuntimeProjectId(RuleExternalDatasource datasource) {
        Object rootProject = com.hengshucredit.rule.core.engine.RuntimeContextBridge.currentContext()
                .rootRule().get("projectId");
        if (rootProject instanceof Number number && number.longValue() > 0) return number.longValue();
        if (rootProject != null) {
            try {
                long value = Long.parseLong(String.valueOf(rootProject));
                if (value > 0) return value;
            } catch (NumberFormatException ignored) {
                // 管理端直接测试没有根项目上下文，回退到数据源归属。
            }
        }
        return datasource == null ? null : datasource.getProjectId();
    }

    /**
     * 整理用于判断响应条件的字段。供 {@code logDatasourceCall} 使用。
     *
     * @param response 本次响应的字段和值
     * @param trace 当前追踪信息
     * @return 包含{@code body}字段的映射
     */
    private Map<String, Object> conditionResponse(Map<String, Object> response, InvokeTrace trace) {
        Map<String, Object> result = response == null ? new LinkedHashMap<>() : new LinkedHashMap<>(response);
        if (trace != null && trace.responseStatus != null) {
            result.putIfAbsent("httpStatus", trace.responseStatus);
            result.putIfAbsent("responseStatus", trace.responseStatus);
        }
        if (!result.containsKey("body") && trace != null && trace.responseBody != null) {
            result.put("body", trace.responseBody);
        }
        return result;
    }

    /**
     * 读取本次调用所属的根追踪号。供 {@code logTokenCall} 使用。
     *
     * @return 所属请求的根追踪号
     */
    private Object invocationRootTraceId() {
        ExternalApiTrialContext trial = ExternalApiTrialContext.current();
        return trial == null ? com.hengshucredit.rule.core.engine.RuntimeContextBridge.currentContext()
                .rootRule().get("traceId") : trial.trialId;
    }

    /**
     * 将一次逻辑外数调用的原始报文和关联键放入统一返回槽位，避免下游判断映射配置。
     *
     * @param result 收集结果的映射，会在原对象中写入，读取 {@code success}、{@code httpStatus}等字段
     * @param trace 当前追踪信息
     * @return 包含{@code status}、{@code externalCall}、{@code callId}、{@code rootTraceId}等字段的映射
     */
    private Map<String, Object> attachExternalCall(Map<String, Object> result, InvokeTrace trace) {
        if (result == null) result = new LinkedHashMap<>();
        if (trace == null) return result;
        result.putIfAbsent("request", trace.requestDetails == null ? new LinkedHashMap<>() : trace.requestDetails);
        result.putIfAbsent("response", trace.responseDetails == null ? new LinkedHashMap<>() : trace.responseDetails);
        result.putIfAbsent("authentication", authenticationCalls.get() == null ? List.of() : new ArrayList<>(authenticationCalls.get()));
        result.putIfAbsent("steps", trace.workflowResults);
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("outcome", result.getOrDefault("sourceOutcome", Boolean.FALSE.equals(result.get("success")) ? "ERROR" : "SUCCESS"));
        status.put("httpStatus", trace.responseStatus == null ? result.get("httpStatus") : trace.responseStatus);
        status.put("billed", trace.billed);
        status.put("requestIssued", trace.requestIssued);
        status.put("attemptCount", trace.providerAttemptNo);
        status.put("retryCount", trace.workflow ? trace.workflowRetryCount : Math.max(0, trace.providerAttemptNo - 1));
        status.put("circuitOpen", "OPEN".equals(trace.circuitState));
        status.put("exception", Boolean.FALSE.equals(result.get("success")));
        result.put("status", status);
        Map<String, Object> externalCall = new LinkedHashMap<>();
        externalCall.put("callId", trace.callId);
        externalCall.put("traceId", trace.runtimeTrace == null ? null : trace.runtimeTrace.getTraceId());
        externalCall.put("rootTraceId", invocationRootTraceId());
        externalCall.put("requestId", trace.requestHeaders == null ? null : trace.requestHeaders.get("X-Request-Id"));
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("method", trace.requestMethod);
        request.put("url", trace.requestUrl);
        request.put("headers", trace.requestHeaders);
        request.put("params", trace.requestParams);
        request.put("body", trace.requestBody);
        request.put("rawBody", trace.rawRequestBody);
        request.put("captureMetadata", trace.rawRequestMetadata);
        request.put("originalBody", trace.originalRequestBody);
        externalCall.put("request", request);
        externalCall.put("rawRequestAvailable", trace.rawRequestBody != null);
        externalCall.put("originalRequestAvailable", trace.originalRequestBody != null);
        externalCall.put("responseStatus", trace.responseStatus);
        externalCall.put("rawResponseBody", trace.rawResponseBody);
        externalCall.put("rawResponse", parseJsonOrRaw(trace.rawResponseBody));
        externalCall.put("rawResponseMetadata", trace.rawResponseMetadata);
        externalCall.put("originalResponseBody", trace.originalResponseBody);
        externalCall.put("traceSteps", trace.traceSteps);
        externalCall.put("rawResponseAvailable", trace.rawResponseBody != null);
        externalCall.put("originalResponseAvailable", trace.originalResponseBody != null);
        result.put("externalCall", externalCall);
        result.put("callId", trace.callId);
        result.put("rootTraceId", invocationRootTraceId());
        result.put("rawRequestAvailable", trace.rawRequestBody != null);
        result.put("originalRequestAvailable", trace.originalRequestBody != null);
        result.put("rawRequestBody", trace.rawRequestBody);
        result.put("rawRequest", parseJsonOrRaw(trace.rawRequestBody));
        result.put("rawRequestMetadata", trace.rawRequestMetadata);
        result.put("originalRequestBody", trace.originalRequestBody);
        result.put("rawResponseAvailable", trace.rawResponseBody != null);
        result.put("originalResponseAvailable", trace.originalResponseBody != null);
        result.put("rawResponseBody", trace.rawResponseBody);
        result.put("rawResponse", parseJsonOrRaw(trace.rawResponseBody));
        result.put("rawResponseMetadata", trace.rawResponseMetadata);
        result.put("originalResponseBody", trace.originalResponseBody);
        result.put("traceSteps", trace.traceSteps);
        return result;
    }

    /**
     * 判断本次调用是否已收到供应商响应。供 {@code logDatasourceCall} 使用。
     *
     * @param response 本次响应的字段和值
     * @param trace 当前追踪信息
     * @return 本次调用是否已收到供应商响应
     */
    private boolean hasProviderResponse(Map<String, Object> response, InvokeTrace trace) {
        return response != null || (trace != null && trace.responseStatus != null);
    }

    /**
     * 按默认规则判断请求是否成功。供 {@code logDatasourceCall} 使用。
     *
     * @param success 本次处理是否成功
     * @param response 本次响应的字段和值
     * @return 按默认规则判断请求是否成功
     */
    private boolean defaultRequestSuccess(boolean success, Map<String, Object> response) {
        Object status = response == null ? null : response.get("httpStatus");
        if (status == null && response != null) {
            status = response.get("responseStatus");
        }
        if (status instanceof Number number) return number.intValue() >= 200 && number.intValue() < 300;
        Integer httpStatus = parseIndex(stringValue(status));
        return httpStatus == null ? success : httpStatus >= 200 && httpStatus < 300;
    }

    /**
     * 记录本次数据源鉴权测试。供 {@code testDatasourceAuth} 使用。
     *
     * @param datasource 供应商连接与鉴权配置
     * @param trace 当前追踪信息
     * @param success 本次处理是否成功
     * @param response 本次响应的字段和值
     * @param errorMessage 失败的具体说明
     * @param costTimeMs 本次调用耗时，单位为毫秒
     */
    private void logDatasourceAuthTest(RuleExternalDatasource datasource, InvokeTrace trace,
                                       boolean success, Map<String, Object> response,
                                       String errorMessage, long costTimeMs) {
        if (runtimeCallLogService == null) {
            return;
        }
        RuleRuntimeCallLog log = new RuleRuntimeCallLog();
        log.setModuleType("DATASOURCE");
        log.setActionType("AUTH_TEST");
        log.setProjectId(resolveRuntimeProjectId(datasource));
        log.setTargetRefId(datasource.getId());
        log.setTargetCode(datasource.getDatasourceCode());
        log.setTargetName(datasource.getDatasourceName());
        log.setSuccess(success ? 1 : 0);
        if (trace != null) {
            log.setRequestMethod(trace.requestMethod);
            log.setRequestUrl(trace.requestUrl);
            log.setRequestHeaders(runtimeCallLogService.toJson(trace.requestHeaders));
            log.setRequestParams(runtimeCallLogService.toJson(maskSensitiveForLog(trace.requestParams)));
            log.setRequestBody(runtimeCallLogService.toJson(maskSensitiveForLog(trace.requestBody)));
            log.setOriginalRequestBody(trace.originalRequestBody);
            log.setResponseStatus(trace.responseStatus);
        }
        log.setResponseBody(runtimeCallLogService.toJson(maskSensitiveForLog(response)));
        log.setOriginalResponseBody(trace == null ? null : trace.originalResponseBody);
        log.setErrorMessage(errorMessage);
        log.setCostTimeMs(costTimeMs);
        runtimeCallLogService.safeSave(log);
    }

    /**
     * 预览静态鉴权配置的可展示内容。供 {@code testDatasourceAuth} 使用。
     *
     * @param authType 调用方使用的鉴权方式，分支判断包括{@code BASIC}、{@code BEARER}、{@code API_KEY}
     * @param config 当前使用的接口或鉴权配置
     * @param params 本次调用的业务参数，键为字段原名
     * @param paths 待处理的路径集合
     * @return 包含{@code header}、{@code value}、{@code location}、{@code name}等字段的映射
     */
    private Map<String, Object> previewStaticAuthConfig(String authType, Map<String, Object> config, Map<String, Object> params, Map<String, String> paths) {
        authType = firstText(authType, "NONE").toUpperCase(Locale.ROOT);
        Map<String, Object> preview = new LinkedHashMap<>();
        if ("BASIC".equals(authType)) {
            NonJsonAction policy = NonJsonAction.parse(config.get("nullPolicy"), NonJsonAction.FAIL);
            authValue(resolveValue(config.get("username"), params, paths), "Basic username", policy);
            authValue(resolveValue(config.get("password"), params, paths), "Basic password", policy);
            preview.put("header", HttpHeaders.AUTHORIZATION);
            preview.put("value", "Basic ******");
        } else if ("BEARER".equals(authType)) {
            preview.put("header", HttpHeaders.AUTHORIZATION);
            preview.put("value", "Bearer " + maskToken(stringValue(resolveValue(config.get("token"), params, paths))));
        } else if ("API_KEY".equals(authType)) {
            preview.put("location", firstText(config.get("location"), "HEADER"));
            preview.put("name", stringValue(config.get("name")));
            preview.put("value", maskToken(stringValue(resolveValue(config.get("value"), params, paths))));
        } else {
            preview.put("message", "未配置鉴权或使用自定义鉴权");
        }
        return preview;
    }

    /**
     * 提取请求详情供控制台诊断。供 {@code requestTokenForTest} 使用。
     *
     * @param trace 当前追踪信息
     * @return 包含{@code method}、{@code url}、{@code headers}、{@code params}等字段的映射
     */
    private Map<String, Object> requestDetail(InvokeTrace trace) {
        Map<String, Object> request = new LinkedHashMap<>();
        if (trace == null) {
            return request;
        }
        request.put("method", trace.requestMethod);
        request.put("url", trace.requestUrl);
        request.put("headers", trace.requestHeaders);
        request.put("params", maskSensitiveForLog(trace.requestParams));
        request.put("body", maskSensitiveForLog(trace.requestBody));
        return request;
    }

    /**
     * 对写入调用日志的敏感字段做脱敏处理。调用入口见 {@code logTokenCall}。
     *
     * @param value 待处理的原值
     * @return 遮蔽敏感内容后的展示数据
     */
    Object maskSensitiveForLog(Object value) {
        if (value instanceof Map) {
            Map<?, ?> source = (Map<?, ?>) value;
            Map<String, Object> masked = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : source.entrySet()) {
                String key = entry.getKey() == null ? "" : String.valueOf(entry.getKey());
                Object item = entry.getValue();
                masked.put(key, isSensitiveKey(key) ? maskToken(String.valueOf(item)) : maskSensitiveForLog(item));
            }
            return masked;
        }
        if (value instanceof List) {
            List<?> source = (List<?>) value;
            List<Object> masked = new ArrayList<>(source.size());
            for (Object item : source) {
                masked.add(maskSensitiveForLog(item));
            }
            return masked;
        }
        return value;
    }

    /**
     * 隐去预览数据中的敏感值。供 {@code previewRequest} 使用。
     *
     * @param value 待处理的原值
     * @return 遮蔽敏感内容后的展示数据
     */
    private Object maskSensitiveForPreview(Object value) {
        if (value instanceof Map) {
            Map<String, Object> masked = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
                String key = entry.getKey() == null ? "" : String.valueOf(entry.getKey());
                masked.put(key, isSensitiveKey(key) ? "******" : maskSensitiveForPreview(entry.getValue()));
            }
            return masked;
        }
        if (value instanceof Iterable) {
            List<Object> masked = new ArrayList<>();
            for (Object item : (Iterable<?>) value) masked.add(maskSensitiveForPreview(item));
            return masked;
        }
        return value;
    }

    /**
     * 判断字段名是否需要脱敏。供 {@code maskUrlForLog} 使用。
     *
     * @param name 配置名称
     * @return 字段名是否需要脱敏
     */
    private boolean isSensitiveKey(String name) {
        String lower = name == null ? "" : name.toLowerCase();
        return lower.contains("password") || lower.contains("token")
                || lower.contains("secret") || lower.contains("key")
                || lower.contains("authorization") || lower.contains("signature")
                || lower.equals("sign") || lower.contains("private");
    }

    /**
     * 复制可用于日志的请求头字段。供 {@code logTokenCall} 使用。
     *
     * @param headers 请求或响应的头字段
     * @return 脱敏后可写入日志的头字段
     */
    private Map<String, Object> headersToLog(HttpHeaders headers) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (headers == null) {
            return result;
        }
        for (Map.Entry<String, java.util.List<String>> entry : headers.entrySet()) {
            String value = entry.getValue() == null || entry.getValue().isEmpty() ? "" : entry.getValue().get(0);
            result.put(entry.getKey(), maskHeaderValue(entry.getKey(), value));
        }
        return result;
    }

    /**
     * 屏蔽请求头中的敏感部分。供 {@code headersToLog} 使用。
     *
     * @param name 配置名称
     * @param value 待处理的原值
     * @return 脱敏请求头值，无可用值时返回 null
     */
    private String maskHeaderValue(String name, String value) {
        if (value == null) {
            return null;
        }
        String lower = name == null ? "" : name.toLowerCase();
        if (isSensitiveKey(lower)) {
            return maskToken(value);
        }
        return value;
    }

    /**
     * 只保留令牌允许显示的片段。供 {@code maskHeaderValue} 使用。
     *
     * @param value 待处理的原值
     * @return 脱敏令牌
     */
    private String maskToken(String value) {
        if (!hasText(value)) {
            return "";
        }
        String text = value.trim();
        String prefix = "";
        if (text.toLowerCase().startsWith("bearer ")) {
            prefix = text.substring(0, 7);
            text = text.substring(7);
        }
        if (text.length() <= 8) {
            return prefix + "******";
        }
        return prefix + text.substring(0, 4) + "******" + text.substring(text.length() - 4);
    }

    /**
     * 移除令牌前的Bearer认证前缀。供 {@code requestTokenFromProvider} 使用。
     *
     * @param value 待处理的原值
     * @return 去除认证方案前缀后的令牌
     */
    private String stripBearerPrefix(String value) {
        if (value == null) {
            return "";
        }
        String text = value.trim();
        return text.toLowerCase().startsWith("bearer ") ? text.substring(7).trim() : text;
    }

    /** 外数接口使用的调用追踪。 */
    private static class InvokeTrace {
        private String providerKey;
        private boolean checkProviderEndpoint;
        private Map<String, Object> requestDetails;
        private Map<String, Object> responseDetails;
        private boolean billed;
        private ExternalApiStepBilling stepBilling;
        private boolean stepBillingProcessed;
        private String callId;
        private boolean tokenRefreshAttempted;
        private RuntimeTraceService.ModuleTrace runtimeTrace;
        private String requestMethod;
        private String requestUrl;
        private Map<String, Object> requestHeaders;
        private Object requestParams;
        private Object rootInput;
        private Object requestBody;
        private Object processedRequestBody;
        private String rawRequestBody;
        private String originalRequestBody;
        private Integer responseStatus;
        private Object responseBody;
        private Object processedResponseBody;
        private String rawResponseBody;
        private String originalResponseBody;
        private Map<String, Object> rawRequestMetadata;
        private Map<String, Object> rawResponseMetadata;
        private boolean requestIssued;
        private String cacheStatus;
        private String cacheKey;
        private int providerAttemptNo;
        private boolean workflow;
        private int workflowRetryCount;
        private final Map<String, Object> workflowResults = new LinkedHashMap<>();
        private String circuitState;
        private String tokenCacheStatus;
        private String authMode;
        private Long apiConfigId;
        private Map<String, Object> pendingAsync;
        private Map<String, Object> workflowResume;
        private Map<String, Object> workflowPending;
        private java.util.function.Consumer<Map<String, Object>> progress;
        private boolean resumed;
        private final List<Map<String, Object>> traceSteps = new ArrayList<>();

        /**
         * 保存在途异步请求的恢复信息。
         *
         * @return 包含{@code callId}、{@code apiConfigId}、{@code stepBilled}、{@code completedStepIds}字段的映射，无可用值时返回 null
         */
        private Map<String, Object> pendingAsyncSnapshot() {
            if (workflowPending != null && !workflowPending.isEmpty()) {
                Map<String, Object> result = new LinkedHashMap<>(workflowPending);
                result.put("callId", callId);
                result.put("apiConfigId", apiConfigId);
                if (stepBillingProcessed) result.put("stepBilled", billed);
                if (workflowPending.get("results") instanceof Map<?, ?> results) {
                    result.put("completedStepIds", new ArrayList<>(results.keySet()));
                }
                return result;
            }
            return null;
        }
    }

    /** 在外数接口过程中报告计费持久化问题，供调用方识别失败原因。 */
    public static final class BillingPersistenceException extends ApiInvokeException {
        private final Map<String, Object> observedResponse;
        /**
         * 保留失败原因和相关上下文，供调用方识别异常并决定后续处理方式。
         *
         * @param message 返回或记录的提示信息
         * @param cause 捕获的{@code Throwable}，用于保留原始失败原因
         * @param observedResponse 观测到的响应
         */
        public BillingPersistenceException(String message, Throwable cause, Map<String, Object> observedResponse) {
            super(message, cause, false, "UNAVAILABLE", true, null, "FAIL_FAST");
            this.observedResponse = new LinkedHashMap<>(observedResponse);
        }
        /**
         * 读取观测到的响应。
         *
         * @return 观测到的响应
         */
        public Map<String, Object> getObservedResponse() { return new LinkedHashMap<>(observedResponse); }
    }

    /** 在外数接口过程中报告接口调用问题，供调用方识别失败原因。 */
    static class ApiInvokeException extends IllegalStateException {
        private final boolean cacheConfigured;
        private final String cacheStatus;
        private final boolean unknown;
        private final Boolean requestIssued;
        private final Map<String, Object> pendingAsync;
        private final String exceptionStrategy;

        /**
         * 保留失败原因和相关上下文，供调用方识别异常并决定后续处理方式。
         *
         * @param message 返回或记录的提示信息
         * @param cause 捕获的{@code Throwable}，用于保留原始失败原因
         * @param cacheConfigured 是否缓存已配置
         * @param cacheStatus 缓存状态
         * @param unknown 是否未知
         * @param pendingAsync 待处理异步
         * @param exceptionStrategy 异常策略
         */
        ApiInvokeException(String message, Throwable cause, boolean cacheConfigured, String cacheStatus,
                           boolean unknown, Map<String, Object> pendingAsync, String exceptionStrategy) {
            this(message, cause, cacheConfigured, cacheStatus, unknown, pendingAsync, exceptionStrategy, null);
        }

        /**
         * 保留失败原因和相关上下文，供调用方识别异常并决定后续处理方式。
         *
         * @param message 返回或记录的提示信息
         * @param cause 捕获的{@code Throwable}，用于保留原始失败原因
         * @param cacheConfigured 是否缓存已配置
         * @param cacheStatus 缓存状态
         * @param unknown 是否未知
         * @param pendingAsync 待处理异步
         * @param exceptionStrategy 异常策略
         * @param requestIssued 请求是否已经发出
         */
        ApiInvokeException(String message, Throwable cause, boolean cacheConfigured, String cacheStatus,
                           boolean unknown, Map<String, Object> pendingAsync, String exceptionStrategy, Boolean requestIssued) {
            super(message, cause);
            this.cacheConfigured = cacheConfigured;
            this.cacheStatus = cacheStatus;
            boolean mergedUnknown = unknown;
            Boolean mergedIssued = requestIssued;
            for (Throwable current = cause; current != null; current = current.getCause()) {
                if (current instanceof ApiInvokeException nested) {
                    mergedUnknown |= nested.isUnknown();
                    if (Boolean.TRUE.equals(mergedIssued) || Boolean.TRUE.equals(nested.getRequestIssued())) {
                        mergedIssued = Boolean.TRUE;
                    } else if (mergedIssued == null || nested.getRequestIssued() == null) {
                        mergedIssued = null;
                    }
                }
                if (current == current.getCause()) break;
            }
            this.unknown = mergedUnknown;
            this.requestIssued = mergedIssued;
            this.pendingAsync = pendingAsync == null ? null : new LinkedHashMap<>(pendingAsync);
            this.exceptionStrategy = exceptionStrategy;
        }

        /**
         * 检查缓存是否已配置。
         *
         * @return 缓存是否已配置
         */
        boolean isCacheConfigured() {
            return cacheConfigured;
        }

        /**
         * 读取缓存状态。
         *
         * @return 缓存状态
         */
        String getCacheStatus() {
            return cacheStatus;
        }

        /**
         * 判断是否为未知。
         *
         * @return 是否为未知
         */
        boolean isUnknown() {
            return unknown;
        }

        /**
         * 检查本次请求是否已发送给供应商。
         *
         * @return 是否已经向外部发送请求
         */
        Boolean getRequestIssued() { return requestIssued; }

        /**
         * 读取仍待确认的异步调用。
         *
         * @return 尚待核实的异步请求信息
         */
        Map<String, Object> getPendingAsync() {
            return pendingAsync == null ? null : new LinkedHashMap<>(pendingAsync);
        }

        /**
         * 读取异常策略。
         *
         * @return 异常策略
         */
        String getExceptionStrategy() {
            return exceptionStrategy;
        }
    }

    /** 在外数接口过程中报告业务响应问题，供调用方识别失败原因。 */
    private static class BusinessResponseException extends IllegalStateException {
        private final boolean retryable;

        /**
         * 保留失败原因和相关上下文，供调用方识别异常并决定后续处理方式。
         *
         * @param message 返回或记录的提示信息
         * @param retryable 当前失败是否允许重试
         */
        private BusinessResponseException(String message, boolean retryable) {
            super(message);
            this.retryable = retryable;
        }

        /**
         * 判断当前失败是否允许重试。
         *
         * @return 是否允许按当前策略再次尝试
         */
        private boolean isRetryable() {
            return retryable;
        }
    }

    /** 保存完成字段绑定的HTTP请求，供发送和重试使用。 */
    private static class PreparedHttpRequest {
        private Map<String, Object> sourceParams;
        private String baseUrl;
        private String finalUrl;
        private HttpMethod method;
        private HttpHeaders headers;
        private Map<String, Object> query;
        private Map<String, Object> state;
        private Object scriptBody;
        private Object requestBody;
        private String tokenCacheKey;
        private String tokenCacheStatus;
        private String authMode;
        private int attemptNo;
    }

    /** 外数接口使用的已生效鉴权。 */
    private static class AppliedAuth {
        private final String token;
        private final String tokenCacheKey;
        private final String tokenCacheStatus;

        /**
         * 构造已生效鉴权，供外数接口使用。
         *
         * @param token 用于核验访问身份的令牌
         * @param tokenCacheKey 令牌缓存键
         * @param tokenCacheStatus 令牌缓存状态
         */
        private AppliedAuth(String token, String tokenCacheKey, String tokenCacheStatus) {
            this.token = token;
            this.tokenCacheKey = tokenCacheKey;
            this.tokenCacheStatus = tokenCacheStatus;
        }
    }

    /** 表示本次令牌刷新未获准继续。 */
    private static class TokenRefreshRejectedException extends IllegalStateException {
        /**
         * 保留失败原因和相关上下文，供调用方识别异常并决定后续处理方式。
         *
         * @param cause 捕获的{@code HttpStatusCodeException}，用于保留原始失败原因
         */
        private TokenRefreshRejectedException(HttpStatusCodeException cause) {
            super("Provider rejected the refreshed token", cause);
        }
    }

}
