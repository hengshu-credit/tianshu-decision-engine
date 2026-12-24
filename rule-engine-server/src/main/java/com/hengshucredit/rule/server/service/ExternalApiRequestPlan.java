package com.hengshucredit.rule.server.service;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.alibaba.fastjson.JSONPath;
import com.hengshucredit.rule.model.entity.RuleExternalApiConfig;
import com.hengshucredit.rule.model.entity.RuleExternalDatasource;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.artifact.Sha256Digests;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 无网络、无鉴权副作用的请求绑定。调用身份只取决于配置和生效的请求字段。
 *
 * @param config 外数接口的请求与响应配置
 * @param values 按字段名或资源键组织的取值
 * @param params 本次调用的业务参数，键为字段原名
 * @param identity 身份
 * @param legacyIdentity 旧版身份
 * @param responseCacheIdentity 响应缓存身份
 */
public record ExternalApiRequestPlan(RuleExternalApiConfig config, Map<String, Object> values,
                                     Map<String, Object> params, String identity, String legacyIdentity,
                                     String responseCacheIdentity) {
    /**
     * 使用默认配置完成外数接口请求方案的初始化。
     *
     * @param config 外数接口的请求与响应配置
     * @param values 按字段名或资源键组织的取值
     * @param params 本次调用的业务参数，键为字段原名
     * @param identity 身份
     * @param legacyIdentity 旧版身份
     */
    public ExternalApiRequestPlan(RuleExternalApiConfig config, Map<String, Object> values,
                                  Map<String, Object> params, String identity, String legacyIdentity) {
        this(config, values, params, identity, legacyIdentity, identity);
    }

    /**
     * 使用默认配置完成外数接口请求方案的初始化。
     *
     * @param config 外数接口的请求与响应配置
     * @param values 按字段名或资源键组织的取值
     * @param params 本次调用的业务参数，键为字段原名
     * @param identity 身份
     */
    public ExternalApiRequestPlan(RuleExternalApiConfig config, Map<String, Object> values,
                                  Map<String, Object> params, String identity) {
        this(config, values, params, identity, identity);
    }

    /**
     * 在发出真实请求前绑定来源和参数。调用入口见 {@code ExternalApiInvokeService.invokeTrial}。
     *
     * @param source 外数接口的请求与响应配置
     * @param input 供本次处理读取的输入字段
     * @param overrides 覆盖配置
     * @param paths 待处理的路径集合
     * @return 外数接口请求方案
     */
    public static ExternalApiRequestPlan prepare(RuleExternalApiConfig source, Map<String, Object> input,
                                                 Map<String, Object> overrides, Map<String, String> paths) {
        return prepare(source, input, overrides, paths, null);
    }

    /**
     * 在发出真实请求前绑定来源和参数。调用入口见 {@code ExternalApiInvokeService.invokeTrial}。
     *
     * @param source 外数接口的请求与响应配置
     * @param input 供本次处理读取的输入字段
     * @param overrides 覆盖配置
     * @param paths 待处理的路径集合
     * @param inheritedAuth 继承的鉴权
     * @return 外数接口请求方案
     */
    public static ExternalApiRequestPlan prepare(RuleExternalApiConfig source, Map<String, Object> input,
                                                 Map<String, Object> overrides, Map<String, String> paths, String inheritedAuth) {
        return prepare(source, input, overrides, paths, inheritedAuth, Map.of());
    }

    /**
     * 在发出真实请求前绑定来源和参数。调用入口见 {@code ExternalApiInvokeService.invokeTrial}。
     *
     * @param source 外数接口的请求与响应配置
     * @param input 供本次处理读取的输入字段
     * @param overrides 覆盖配置
     * @param paths 待处理的路径集合
     * @param inheritedAuth 继承的鉴权
     * @param linkedInputs 关联的输入
     * @return 外数接口请求方案
     */
    public static ExternalApiRequestPlan prepare(RuleExternalApiConfig source, Map<String, Object> input,
                                                 Map<String, Object> overrides, Map<String, String> paths, String inheritedAuth,
                                                 Map<String, Object> linkedInputs) {
        RuleExternalApiConfig api = JSON.parseObject(JSON.toJSONString(source), RuleExternalApiConfig.class);
        JSONObject specification = specification(api);
        if (specification == null) throw new IllegalArgumentException("外数 API 必须使用 V2 executionConfig");
        List<JSONObject> fields = fields(specification);
        Map<String, Object> effective = new LinkedHashMap<>();
        Map<String, Object> headers = new LinkedHashMap<>();
        Map<String, Object> query = new LinkedHashMap<>();
        Map<String, Object> cookies = new LinkedHashMap<>();
        Map<String, Object> body = new LinkedHashMap<>();
        Map<String, Object> context = new LinkedHashMap<>(input == null ? Map.of() : input);
        context.putIfAbsent("input", input == null ? Map.of() : input);
        Set<String> accepted = new LinkedHashSet<>();
        Set<String> bodyFormats = new LinkedHashSet<>();
        Map<String, Object> supplied = overrides == null ? Map.of() : overrides;
        for (JSONObject field : fields) {
            String id = required(field.getString("id"), "请求字段 ID");
            if (!accepted.add(id)) throw new IllegalArgumentException("重复的请求字段 ID: " + id);
            if (supplied.containsKey(id) && !field.getBooleanValue("overridable")) {
                throw new IllegalArgumentException("请求字段不允许覆盖: " + id);
            }
            Object expression = supplied.containsKey(id) ? supplied.get(id) : field.get("value");
            Object value = evaluate(expression, context, paths);
            if (value == null && !supplied.containsKey(id) && field.containsKey("defaultValue")) value = evaluate(field.get("defaultValue"), context, paths);
            if (field.getBooleanValue("required") && (value == null || value instanceof String text && text.isBlank())) {
                throw new IllegalArgumentException("API 必填请求参数缺失: " + field.getString("path"));
            }
            String nullPolicy = field.getString("nullPolicy");
            if (nullPolicy == null || "DEFAULT".equals(nullPolicy)) nullPolicy = specification.getString("nullPolicy");
            if (value == null && !"NULL".equals(nullPolicy) && !"EMPTY".equals(nullPolicy)) continue;
            if (value == null && "EMPTY".equals(nullPolicy)) value = "";
            String path = required(field.getString("path"), "请求字段路径");
            String location = required(field.getString("location"), "请求字段位置");
            if (value == null && !"JSON".equals(location)) value = "";
            effective.put(id, value);
            if (Set.of("JSON", "FORM", "FORM_DATA").contains(location)) bodyFormats.add(location);
            String reference = "$.__apiFields." + id;
            switch (location) {
                case "HEADER" -> headers.put(path, reference);
                case "QUERY" -> query.put(path, reference);
                case "COOKIE" -> cookies.put(path, reference);
                case "JSON" -> write(body, path, reference);
                case "FORM", "FORM_DATA" -> body.put(path, reference);
                default -> throw new IllegalArgumentException("不支持的请求字段位置: " + location);
            }
        }
        for (String id : supplied.keySet()) {
            if (!accepted.contains(id)) throw new IllegalArgumentException("请求覆盖引用了不存在的字段 ID: " + id);
        }
        if (specification.containsKey("requestFields")) {
            if (bodyFormats.size() > 1) throw new IllegalArgumentException("同一次请求体不能混合 JSON、FORM 和 FORM_DATA 字段");
            if (bodyFormats.contains("FORM")) api.setContentType("application/x-www-form-urlencoded");
            if (bodyFormats.contains("FORM_DATA")) api.setContentType("multipart/form-data");
            // 已逐字段执行传空策略，禁止后续默认策略重新删除显式 null。
            body.put("_nullPolicy", "SEND_ALL");
            api.setHeaderConfig(JSON.toJSONString(headers));
            api.setQueryConfig(JSON.toJSONString(query));
            if (!cookies.isEmpty()) body.put("_cookies", cookies);
            api.setRequestMapping(JSON.toJSONString(body));
            api.setBodyTemplate("{}");
            Map<String, Object> params = new LinkedHashMap<>(context);
            params.put("__apiFields", effective);
            Map<String, Object> identityValues = new LinkedHashMap<>(effective);
            collectStepInputs(specification.get("steps"), context, paths, identityValues, effective);
            Map<String, Object> authInputs = new LinkedHashMap<>();
            Map<String, Object> stepAuth = new LinkedHashMap<>();
            if (specification.get("steps") instanceof Iterable<?> steps) for (Object raw : steps) {
                if (!(raw instanceof Map<?, ?> step)) continue;
                Map<String, Object> definition = new LinkedHashMap<>();
                for (String key : List.of("authMode", "authApiConfig", "authApiConfigId")) definition.put(key, step.get(key));
                stepAuth.put(String.valueOf(step.get("id")), definition);
            }
            authInputs.put("stepDefinitions", stepAuth);
            collectStepInputs(stepAuth, context, paths, authInputs, effective);
            authInputs.put("linkedDefinitions", linkedInputs);
            collectStepInputs(linkedInputs, context, paths, authInputs, effective);
            authInputs.put("apiDefinition", source.getAuthApiConfig());
            collectStepInputs(ExternalApiAuthConfig.inputs(source.getAuthApiConfig()), context, paths, authInputs, effective);
            if (source.getAuthMode() == null || "INHERIT".equalsIgnoreCase(source.getAuthMode())) {
                authInputs.put("definition", inheritedAuth);
                collectStepInputs(ExternalApiAuthConfig.inputs(inheritedAuth), context, paths, authInputs, effective);
            }
            identityValues.put("authentication", authInputs);
            params.put("__apiAuthIdentity", Sha256Digests.text(CanonicalJson.write(authInputs)));
            Map<String, Object> rawConfig = identityConfig(source);
            String fieldsDigest = Sha256Digests.text(CanonicalJson.write(identityValues));
            String oldKey = identity(source.getId(), rawConfig, fieldsDigest);
            // MySQL returns JSON as text and DECIMAL at the column scale. Approved snapshots
            // store the same V2 document as an object and may omit insignificant decimal zeros.
            rawConfig.put("executionConfig", specification);
            for (String key : List.of("unitPrice", "retryBackoffMultiplier", "qpsLimit")) {
                if (rawConfig.get(key) instanceof java.math.BigDecimal decimal) {
                    rawConfig.put(key, decimal.stripTrailingZeros());
                }
            }
            return new ExternalApiRequestPlan(api, effective, params, identity(source.getId(), rawConfig, fieldsDigest), oldKey);
        }
        throw new IllegalArgumentException("V2 executionConfig 缺少 requestFields");
    }

    /**
     * 校验选中资源与请求配置的绑定关系。调用入口见 {@code DataObjectSourceResolver.load}。
     *
     * @param binding 资源与目标的绑定关系
     * @throws IllegalArgumentException 外数取值仅支持按请求字段 ID 配置 requestOverrides
     */
    public static void validateBinding(Map<?, ?> binding) {
        if (binding.containsKey("inputOverrides") || binding.containsKey("paramMapping")) {
            throw new IllegalArgumentException("外数取值仅支持按请求字段 ID 配置 requestOverrides");
        }
    }

    /**
     * 同一笔请求的正式/模型取数只在路由、鉴权和受管映射都等价时共享。旧断点仍使用原键恢复。
     *
     * @param source 供应商连接与鉴权配置
     * @param paths 待处理的路径集合
     * @param signer 签名器
     * @return 外数接口请求方案
     */
    ExternalApiRequestPlan withTransport(RuleExternalDatasource source, Map<String, String> paths,
                                         LocalModelBindingSignature signer) {
        if (source == null || signer == null) return this;
        var transport = new LinkedHashMap<String, Object>();
        transport.put("plan", identity);
        transport.put("datasource", source.getId());
        transport.put("project", source.getProjectId());
        transport.put("scope", source.getScope());
        transport.put("protocol", source.getProtocol());
        transport.put("url", source.getBaseUrl());
        transport.put("authType", source.getAuthType());
        transport.put("tokenTtl", source.getTokenCacheSeconds());
        JSONObject spec = specification(config);
        Map<String, Object> responseReferences = new LinkedHashMap<>();
        for (String branch : List.of("responseBranches", "exceptionBranches", "billingBranches", "retryBranches")) {
            collectBoundReferences(spec.get(branch), paths, params, responseReferences);
        }
        for (String definition : java.util.Arrays.asList(config.getSuccessCondition(), config.getExceptionCondition(),
                config.getBillingCondition(), config.getRetryCondition(), config.getTokenFailureCondition())) {
            if (definition != null && definition.contains("\"refId\"") && definition.trim().startsWith("{")) {
                collectBoundReferences(JSON.parseObject(definition), paths, params, responseReferences);
            }
        }
        // 响应侧受管引用在模型中用冻结路径求值，普通 API 按其既有协议上下文处理。
        if (!responseReferences.isEmpty() && FrozenExternalApiScope.invocation() != null)
            transport.put("frozenResponseReferences", responseReferences);
        // prepare() signed the final fields. An unused default or overridden field cannot change a response.
        String cacheIdentity = null;
        if (config.getResponseCacheSeconds() != null && config.getResponseCacheSeconds() > 0) {
            var responseSpec = new LinkedHashMap<String, Object>(spec);
            responseSpec.remove("requestFields");
            transport.put("references", transportReferences(responseSpec, source, paths));
            cacheIdentity = transportIdentity(transport, signer);
        }
        // Preserve the exact checkpoint calculation for orders accepted before this optimization.
        transport.put("references", transportReferences(spec, source, paths));
        String key = transportIdentity(transport, signer);
        transport.put("plan", legacyIdentity);
        String oldKey = identity.equals(legacyIdentity) ? key : transportIdentity(transport, signer);
        var signedParams = new LinkedHashMap<>(params);
        if (signedParams.get("__apiAuthIdentity") instanceof String auth) {
            signedParams.put("__apiAuthIdentity", signer.sign("external-api-auth-identity", auth));
        }
        return new ExternalApiRequestPlan(config, values, signedParams, key, oldKey, cacheIdentity != null ? cacheIdentity : key);
    }

    /**
     * 收集传输阶段使用的引用。供 {@code withTransport} 使用。
     *
     * @param spec 规格
     * @param source 供应商连接与鉴权配置
     * @param paths 待处理的路径集合
     * @return 传输阶段使用的引用
     */
    private Map<String, Object> transportReferences(Map<String, Object> spec, RuleExternalDatasource source,
                                                    Map<String, String> paths) {
        Map<String, Object> references = new LinkedHashMap<>();
        collectBoundReferences(spec, paths, params, references);
        for (String auth : java.util.Arrays.asList(config.getAuthApiConfig(), source.getAuthConfig())) {
            if (auth != null && auth.contains("\"refId\"") && auth.trim().startsWith("{"))
                collectBoundReferences(JSON.parseObject(auth), paths, params, references);
        }
        return references;
    }

    /**
     * 计算实际发出请求时的身份信息。供 {@code withTransport} 使用。
     *
     * @param transport 传输
     * @param signer 签名器
     * @return 实际发出请求时的身份信息
     */
    private String transportIdentity(Map<String, Object> transport, LocalModelBindingSignature signer) {
        return "API_CHAIN:" + config.getId() + ":" + signer.sign("api-request-transport", CanonicalJson.write(transport));
    }

    /**
     * 收集已经绑定的字段引用。供 {@code withTransport} 使用。
     *
     * @param node 当前处理的节点
     * @param paths 待处理的路径集合
     * @param params 本次调用的业务参数，键为字段原名
     * @param references 本次解析的引用集合
     */
    private static void collectBoundReferences(Object node, Map<String, String> paths, Map<String, Object> params,
                                                Map<String, Object> references) {
        if (node instanceof Map<?, ?> map) {
            if ("LITERAL".equals(map.get("kind"))) return;
            if (map.containsKey("refId") && map.containsKey("refType")) {
                String ref = map.get("refType") + ":" + map.get("refId");
                String path = paths == null ? null : paths.get(ref);
                references.put(ref, java.util.Arrays.asList(path, path == null ? null : read(params, path)));
            } else {
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    if (!Set.of("samples", "requestSample", "responseSample", "sample").contains(String.valueOf(entry.getKey())))
                        collectBoundReferences(entry.getValue(), paths, params, references);
                }
            }
        } else if (node instanceof Iterable<?> items) {
            for (Object item : items) collectBoundReferences(item, paths, params, references);
        }
    }

    /**
     * 提取各步骤所依赖的上游输入。供 {@code prepare} 使用。
     *
     * @param node 当前处理的节点
     * @param context 本次调用的上下文
     * @param paths 待处理的路径集合
     * @param values 本次处理的键值表，原地更新
     * @param boundFields 绑定的字段
     */
    private static void collectStepInputs(Object node, Map<String, Object> context, Map<String, String> paths,
                                         Map<String, Object> values, Map<String, Object> boundFields) {
        if (node instanceof Map<?, ?> map) {
            if ("LITERAL".equals(map.get("kind"))) return;
            if (map.get("refId") != null && map.get("refType") != null) {
                // 同一资源可以引用不同子路径或版本，不能仅按资源 ID 覆盖前一个取值。
                values.put("reference:" + CanonicalJson.write(map), evaluate(node, context, paths));
                return;
            }
            if ("PATH".equals(map.get("kind")) && map.get("value") instanceof String path
                    && path.startsWith("input.__apiFields.")) {
                values.put("boundInput:" + path, read(boundFields, path.substring("input.__apiFields.".length())));
                return;
            }
            map.forEach((key, value) -> {
                if ("authApiConfig".equals(key) && value instanceof String text) collectStepInputs(ExternalApiAuthConfig.inputs(text), context, paths, values, boundFields);
                else if (!Set.of("sample", "samples", "requestSample", "responseSample", "responseBranches").contains(String.valueOf(key))) collectStepInputs(value, context, paths, values, boundFields);
            });
        } else if (node instanceof Iterable<?> list) list.forEach(child -> collectStepInputs(child, context, paths, values, boundFields));
    }

    /**
     * 构造本次请求的配置描述。调用入口见 {@code prepare}。
     *
     * @param api 当前接口配置
     * @return 本次请求的配置描述
     */
    public static JSONObject specification(RuleExternalApiConfig api) {
        return api.getExecutionConfig() == null || api.getExecutionConfig().isBlank()
                ? null : JSON.parseObject(api.getExecutionConfig());
    }

    /**
     * 读取外数接口请求方案字段定义。调用入口见 {@code prepare}。
     *
     * @param specification 规范
     * @return 字段列表
     */
    public static List<JSONObject> fields(JSONObject specification) {
        List<JSONObject> result = new ArrayList<>();
        if (specification != null && specification.getJSONArray("requestFields") != null) {
            for (Object raw : specification.getJSONArray("requestFields")) result.add(JSON.parseObject(JSON.toJSONString(raw)));
        }
        return result;
    }

    /**
     * 管理资源必须按 ID 解析；协议内路径由已声明的步骤/响应上下文提供。
     *
     * @param expression 表达式
     * @param context 本次调用的上下文
     * @param paths 待处理的路径集合
     * @return 操作数的实际取值
     */
    public static Object evaluate(Object expression, Map<String, Object> context, Map<String, String> paths) {
        if (expression == null) return null;
        if (!(expression instanceof Map<?, ?>)) return expression;
        JSONObject operand = JSON.parseObject(JSON.toJSONString(expression));
        if (!(operand.get("kind") instanceof String)) {
            Map<String, Object> result = new LinkedHashMap<>();
            operand.forEach((key, value) -> result.put(key, evaluate(value, context, paths)));
            return result;
        }
        validateReferences(operand, context, paths == null ? Map.of() : paths);
        Map<String, Object> references = OperandValueResolver.buildReferenceValues(paths, context, Map.of());
        if (paths != null) paths.forEach((key, path) -> references.put(key, read(context, path)));
        Map<String, Object> values = new LinkedHashMap<>(context);
        materializePaths(operand, context, values);
        return OperandValueResolver.resolve(operand, values, references);
    }

    /**
     * 将引用路径转换成实际参数。供 {@code evaluate} 使用。
     *
     * @param node 当前处理的节点
     * @param context 本次调用的上下文
     * @param values 本次处理的键值表，原地更新
     */
    private static void materializePaths(Object node, Map<String, Object> context, Map<String, Object> values) {
        if (node instanceof Map<?, ?> map) {
            if ("PATH".equals(map.get("kind")) && map.get("refId") == null) {
                String path = String.valueOf(map.get("value"));
                values.put(path, read(context, path));
            }
            map.values().forEach(child -> materializePaths(child, context, values));
        } else if (node instanceof Iterable<?> list) list.forEach(child -> materializePaths(child, context, values));
    }

    /**
     * 检查请求涉及的资源引用。供 {@code evaluate} 使用。
     *
     * @param value 待处理的原值
     * @param context 本次调用的上下文
     * @param paths 待处理的路径集合
     */
    private static void validateReferences(Object value, Map<String, Object> context, Map<String, String> paths) {
        if (value instanceof Map<?, ?> raw) {
            JSONObject node = JSON.parseObject(JSON.toJSONString(raw));
            ExternalApiExecutionConfig.validateFunction(node);
            String kind = node.getString("kind");
            if ("LITERAL".equals(kind)) return;
            if (com.hengshucredit.rule.core.compiler.OperandVersion.fixedVersionId(node) != null) {
                if ("FUNCTION".equals(kind)) validateReferences(node.get("args"), context, paths);
                return;
            }
            if ("REFERENCE".equals(kind) || "PATH".equals(kind) && node.get("refId") != null) {
                String key = node.getString("refType") + ":" + node.getString("refId");
                if (!paths.containsKey(key)) throw new IllegalArgumentException("API 引用字段无法按 ID 解析: " + key);
            } else if ("PATH".equals(kind)) {
                String path = required(node.getString("value"), "字段路径");
                boolean protocol = "$".equals(path) || path.matches("(?:request|response|authentication|steps|callbacks|status|body|headers|rawBody)(?:[.\\[].+)?|input\\.__apiFields\\..+|httpStatus|callId|costTimeMs|errorMessage|success");
                if (!protocol) throw new IllegalArgumentException("引擎字段必须通过稳定 ID 引用: " + path);
            }
            raw.forEach((key, item) -> {
                if (!"sourceVersions".equals(key) && !"validationRuleIds".equals(key))
                    validateReferences(item, context, paths);
            });
        } else if (value instanceof Iterable<?> list) {
            list.forEach(item -> validateReferences(item, context, paths));
        }
    }

    /**
     * 按路径读取输入字段。调用入口见 {@code evaluate}。
     *
     * @param root 遍历的根节点
     * @param path 需要定位的路径
     * @return 输入字段
     */
    public static Object read(Object root, String path) {
        if (path == null || path.isBlank() || "$".equals(path)) return root;
        if (root instanceof Map<?, ?> map && map.containsKey(path)) return map.get(path);
        String jsonPath = protocolJsonPath(path);
        Object value = JSONPath.eval(root, jsonPath);
        return value != null ? value : JSONPath.eval(root, jsonPath.replaceAll("\\.(\\d+)(?=\\.|\\[|$)", "[$1]"));
    }

    /**
     * 检查是否提供了外数接口请求方案。调用入口见 {@code DataObjectSourceResolver.containsPath}。
     *
     * @param root 遍历的根节点
     * @param path 需要定位的路径
     * @return 是否提供了外数接口请求方案
     */
    public static boolean present(Object root, String path) {
        if (path == null || path.isBlank()) return false;
        if (root instanceof Map<?, ?> map && map.containsKey(path)) return true;
        String jsonPath = protocolJsonPath(path);
        return JSONPath.contains(root, jsonPath) || JSONPath.contains(root, jsonPath.replaceAll("\\.(\\d+)(?=\\.|\\[|$)", "[$1]"));
    }

    /**
     * 生成定位协议内字段的JSON路径。供 {@code read} 使用。
     *
     * @param path 需要定位的路径
     * @return 定位协议内字段的JSON路径
     */
    private static String protocolJsonPath(String path) {
        String normalized = path.startsWith("$") ? path : "$." + path;
        if (!normalized.startsWith("$.steps.")) return normalized;
        // 步骤 ID 是对象键。旧配置的 UUID 含连字符或数字前缀，不能作为 JSONPath 标识符。
        int start = "$.steps.".length();
        int end = start;
        while (end < normalized.length() && (Character.isLetterOrDigit(normalized.charAt(end))
                || normalized.charAt(end) == '_' || normalized.charAt(end) == '-')) end++;
        if (end == start || (end < normalized.length() && ".[".indexOf(normalized.charAt(end)) < 0)) return normalized;
        return "$.steps['" + normalized.substring(start, end) + "']" + normalized.substring(end);
    }

    /**
     * 将已绑定的值写入请求路径。调用入口见 {@code prepare}。
     *
     * @param root 遍历的根节点
     * @param path 需要定位的路径
     * @param value 待处理的原值
     * @throws IllegalArgumentException 字段路径无法写入
     */
    @SuppressWarnings("unchecked")
    public static void write(Map<String, Object> root, String path, Object value) {
        String target = path.startsWith("$") ? path : path.startsWith("[") ? "$" + path : "$." + path;
        if (!JSONPath.set(root, target, value)) throw new IllegalArgumentException("字段路径无法写入: " + path);
    }

    /**
     * 提取影响调用身份的配置。供 {@code prepare} 使用。
     *
     * @param api 当前接口配置
     * @return 影响调用身份的配置
     */
    private static Map<String, Object> identityConfig(RuleExternalApiConfig api) {
        Map<String, Object> source = JSON.parseObject(JSON.toJSONString(api));
        source.remove("createTime"); source.remove("updateTime"); source.remove("testSampleParams");
        source.remove("executionCallId");
        return source;
    }

    /**
     * 生成请求复用的身份标识。供 {@code prepare} 使用。
     *
     * @param id 目标记录主键
     * @param config 当前业务配置的字段和值
     * @param fieldsDigest 字段摘要
     * @return 请求复用的身份标识
     */
    private static String identity(Long id, Map<String, Object> config, String fieldsDigest) {
        return checkpointIdentity("API_CHAIN:" + id + ":" + Sha256Digests.text(CanonicalJson.write(config)) + ":" + fieldsDigest);
    }

    // 兼容旧断点的双摘要键；库中 step_id 最多 128 字符。
    /**
     * 生成检查点匹配本次调用的标识。调用入口见 {@code identity}。
     *
     * @param key 查找或写入时使用的键
     * @return 检查点身份
     */
    static String checkpointIdentity(String key) {
        if (key == null || !key.startsWith("API_CHAIN:") || key.length() <= 128) return key;
        int idEnd = key.indexOf(':', "API_CHAIN:".length());
        return idEnd < 0 ? key : key.substring(0, idEnd + 1) + Sha256Digests.text(key.substring(idEnd + 1));
    }

    /**
     * 校验不可缺省的请求配置。供 {@code prepare} 使用。
     *
     * @param value 待处理的原值
     * @param label 对外展示的标签
     * @return 不可缺省的请求配置
     */
    private static String required(String value, String label) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(label + "不能为空");
        return value;
    }
}
