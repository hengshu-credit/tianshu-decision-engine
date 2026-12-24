package com.hengshucredit.rule.server.service;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.hengshucredit.rule.core.compiler.OperandVersion;
import com.hengshucredit.rule.model.entity.GovernedResource;
import com.hengshucredit.rule.model.entity.GovernedResourceVersion;
import com.hengshucredit.rule.model.entity.RuleExternalApiConfig;
import com.hengshucredit.rule.model.entity.RuleExternalDatasource;
import com.hengshucredit.rule.model.entity.RuleModel;
import com.hengshucredit.rule.model.entity.RuleVariable;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.artifact.Sha256Digests;
import com.hengshucredit.rule.server.auth.CredentialCipher;
import com.hengshucredit.rule.server.governance.GovernanceSecretCodec;
import com.hengshucredit.rule.server.governance.ResourceSnapshot;
import com.hengshucredit.rule.server.mapper.GovernanceApprovalRequestMapper;
import com.hengshucredit.rule.server.mapper.GovernedResourceMapper;
import com.hengshucredit.rule.server.mapper.GovernedResourceVersionMapper;
import com.hengshucredit.rule.server.mapper.RuleExternalApiConfigMapper;
import com.hengshucredit.rule.server.mapper.RuleExternalDatasourceMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 本机模型版本的外数绑定。制品仅携带经过认证的版本指针，凭据只从本库的不可变审批快照恢复。 */
@Service
public class ModelExternalBindings {
    private static final String FORMAT = "tianshu.model-external.v1";
    private static final String API = "EXTERNAL_API";
    private static final String SOURCE = "EXTERNAL_DATASOURCE";
    private static final Set<String> SAMPLE_KEYS = Set.of("sample", "samples", "requestSample", "responseSample");

    private final RuleExternalApiConfigMapper apis;
    private final RuleExternalDatasourceMapper sources;
    private final GovernedResourceMapper resources;
    private final GovernedResourceVersionMapper versions;
    private final GovernanceApprovalRequestMapper approvals;
    private final GovernanceSecretCodec secrets;
    private final CredentialCipher cipher;
    private final LocalModelBindingSignature signatures;
    private final RuleVariableService variables;
    @jakarta.annotation.Resource @Lazy private ResourceVersionService resourceVersions;
    @jakarta.annotation.Resource @Lazy private EngineFieldValidationService fieldValidation;

    /**
     * 初始化模型外部绑定关系所需的协作组件。
     *
     * @param apis 外数接口配置数据访问接口
     * @param sources 外数数据源数据访问接口
     * @param resources 受管资源数据访问接口
     * @param versions 受管资源版本数据访问接口
     * @param approvals 资源审批请求数据访问接口
     * @param secrets 密钥
     * @param cipher 加密器
     * @param signatures 签名
     * @param variables 可用变量集合
     */
    public ModelExternalBindings(RuleExternalApiConfigMapper apis, RuleExternalDatasourceMapper sources,
            GovernedResourceMapper resources, GovernedResourceVersionMapper versions,
            GovernanceApprovalRequestMapper approvals, GovernanceSecretCodec secrets, CredentialCipher cipher,
            LocalModelBindingSignature signatures, @Lazy RuleVariableService variables) {
        this.apis = apis;
        this.sources = sources;
        this.resources = resources;
        this.versions = versions;
        this.approvals = approvals;
        this.secrets = secrets;
        this.cipher = cipher;
        this.signatures = signatures;
        this.variables = variables;
    }

    /**
     * 保存模型使用的接口及数据源配置。调用入口见 {@code ModelVersionTestService.prepare}。
     *
     * @param apiId 接口主键
     * @param ownerProjectId 所属项目主键
     * @return 模型使用的接口及数据源配置
     */
    @Transactional(readOnly = true, noRollbackFor = IllegalArgumentException.class)
    public JSONObject capture(long apiId, Long ownerProjectId) {
        return capture(new ModelApiSelection(apiId, null), ownerProjectId);
    }

    /** 仅在生成制品时保存本次实际使用的审批证据。 */
    @Transactional(readOnly = true, noRollbackFor = IllegalArgumentException.class)
    public JSONObject capture(ModelApiSelection selection, Long projectId) {
        return load(selection.apiId(), projectId, null, new TreeMap<>(), selection.versionId()).descriptor();
    }

    /** 模型输入通过变量主键关联外数接口。 */
    public Map<Long, ModelApiSelection> selections(RuleModel model) {
        return selections(model, variables::getById);
    }

    /** 指定变量业务版本时，从该变量版本取得真实的接口 ID，接口本身仍独立选择版本。 */
    public Map<Long, ModelApiSelection> selections(RuleModel model, Function<Long, RuleVariable> current) {
        return ModelApiSelection.collect(model, (id, anchor) -> {
            if (anchor == null) return current.apply(id);
            var head = resourceVersions.configurationVersion("VARIABLE", id, anchor);
            var variable = JSON.parseObject(head.getSnapshotJson(), RuleVariable.class);
            require(id.equals(variable.getId()) && (projectId(variable.getProjectId()) == 0
                    || Objects.equals(model.getProjectId(), variable.getProjectId())), "模型输入变量业务版本归属不匹配");
            return variable;
        });
    }

    public void validate(RuleModel model) {
        var available = new TreeMap<Long, Map<String, String>>();
        for (var selection : selections(model).values())
            load(selection.apiId(), model.getProjectId(), null, available, selection.versionId());
    }

    /** 同一接口可能还经由变量间接到达模型。只校验这次发布真正改变的模型取数版本。 */
    public void validateReplacement(RuleModel model, long apiId, Long overwriteId, boolean latest, ResourceSnapshot candidate) {
        var selection = selections(model).get(apiId);
        if (selection == null) return;
        if (selection.versionId() == null) {
            if (!latest) return;
        } else if (overwriteId == null || !overwriteId.equals(
                resourceVersions.configurationVersion(API, apiId, selection.versionId()).getId())) return;
        var prior = load(apiId, model.getProjectId(), null, new TreeMap<>(), selection.versionId());
        var replacement = JSON.parseObject(JSON.toJSONString(secrets.restore(candidate)), RuleExternalApiConfig.class);
        var ds = replacement.getDatasourceId() == null ? null : sources.selectById(replacement.getDatasourceId());
        require(ds != null && enabled(ds.getStatus()) && scope(ds) == scope(prior.source()), "下游模型的外数数据源不可用或归属已变更");
        var required = requestedPaths(replacement, ds);
        required.removeAll(prior.paths().keySet());
        require(required.isEmpty(), "下游模型 #" + model.getId() + " 未包含接口新增的请求字段，请先调整模型输入：" + required);
    }

    /**
     * 为模型执行安装冻结的外数绑定。调用入口见 {@code VariableSourceResolver.openModelInputs}。
     *
     * @param descriptors 描述信息
     * @param executionProjectId 实际发起执行的项目主键
     * @return 冻结外数接口作用域
     */
    @Transactional(readOnly = true)
    public FrozenExternalApiScope open(Map<Long, JSONObject> descriptors, Long executionProjectId) {
        return openResolved(descriptors, Map.of(), executionProjectId);
    }

    /** 普通执行仅按本次业务选择解析一次。明确的历史回放使用 open 验证原制品。 */
    @Transactional(readOnly = true)
    public FrozenExternalApiScope openLive(Map<Long, ModelApiSelection> selections, Long projectId) {
        return openResolved(Map.of(), selections, projectId);
    }

    private FrozenExternalApiScope openResolved(Map<Long, JSONObject> descriptors,
            Map<Long, ModelApiSelection> selections, Long executionProjectId) {
        Map<Long, RuleExternalApiConfig> frozenApis = new TreeMap<>();
        Map<Long, RuleExternalDatasource> frozenSources = new TreeMap<>();
        Map<Long, Long> sourceVersions = new TreeMap<>();
        Map<String, String> paths = new TreeMap<>();
        Map<String, String> identities = new TreeMap<>();
        Map<Long, Map<String, String>> availableByProject = new TreeMap<>();
        boolean replay = !descriptors.isEmpty();
        for (Long apiId : replay ? descriptors.keySet() : selections.keySet()) {
            JSONObject evidence = descriptors.get(apiId);
            var selected = selections.get(apiId);
            require(apiId != null && (replay ? evidence != null : selected != null && apiId == selected.apiId()), "缺少外数版本绑定");
            var binding = load(apiId, executionProjectId, evidence, availableByProject, replay ? null : selected.versionId());
            var ds = binding.source();
            Long version = binding.descriptor().getLong("datasourceVersionId");
            var prior = sourceVersions.putIfAbsent(ds.getId(), version);
            require(prior == null || prior.equals(version), "同一模型闭包内的数据源冻结版本冲突");
            frozenApis.put(apiId, binding.api());
            frozenSources.put(ds.getId(), ds);
            binding.paths().forEach((k, v) -> {
                var previous = paths.putIfAbsent(k, v);
                require(previous == null || previous.equals(v), "同一模型闭包内的字段路径冲突");
            });
            identities.put(String.valueOf(apiId), binding.descriptor().getString("seal"));
        }
        return FrozenExternalApiScope.open(frozenApis, frozenSources, paths, Sha256Digests.text(CanonicalJson.write(identities)));
    }

    /**
     * 记录来源和目标之间的关联，执行时据此组织取值。
     *
     * @param descriptor 描述信息
     * @param api 当前接口配置
     * @param source 供应商连接与鉴权配置
     * @param paths 待处理的路径集合
     */
    private record Binding(JSONObject descriptor, RuleExternalApiConfig api, RuleExternalDatasource source, Map<String, String> paths) {}
    /**
     * 封装模型外部绑定关系使用的已审批配置。
     *
     * @param payload 载荷
     * @param versionId 版本记录主键
     * @param evidence 验证记录
     */
    private record Approved(JSONObject payload, long versionId, String evidence) {}

    /**
     * 读取指定版本中的外数依赖。供 {@code open} 使用。
     *
     * @param apiId 接口主键
     * @param executionProject 执行项目
     * @param supplied 调用方显式提供的值
     * @param availableByProject 可用按项目
     * @return 关联关系
     */
    private Binding load(long apiId, Long executionProject, JSONObject supplied, Map<Long, Map<String, String>> availableByProject,
                         Long businessAnchor) {
        var live = apis.selectById(apiId);
        require(live != null && Long.valueOf(apiId).equals(live.getId()) && enabled(live.getStatus()) && live.getDatasourceId() != null,
                "外数接口不存在或已停用");
        var owner = sources.selectById(live.getDatasourceId());
        require(owner != null && live.getDatasourceId().equals(owner.getId()) && enabled(owner.getStatus()), "外数数据源不存在或已停用");
        long project = scope(owner);
        require(project == 0 || Objects.equals(project, executionProject), "外数接口不属于执行项目");
        Long apiVersion = businessAnchor == null ? versionId(supplied, "apiVersionId")
                : resourceVersions.configurationVersion(API, apiId, businessAnchor).getId();
        var apiRevision = approved(API, apiId, project, apiVersion);
        var api = apiRevision.payload().toJavaObject(RuleExternalApiConfig.class);
        // 指定业务版本可仍引用同项目的原数据源，不能套用最新版刚切换的连接。
        if (!owner.getId().equals(api.getDatasourceId())) {
            owner = api.getDatasourceId() == null ? null : sources.selectById(api.getDatasourceId());
            require(owner != null && enabled(owner.getStatus()) && project == scope(owner), "所选接口的数据源已停用或归属不匹配");
        }
        Long sourceId = versionId(supplied, "datasourceVersionId");
        if (supplied == null) {
            var config = com.hengshucredit.rule.server.governance.SourceVersions.apiConfig(api.getExecutionConfig());
            Long anchor = com.hengshucredit.rule.server.governance.SourceVersions.anchor(config, SOURCE, owner.getId());
            if (anchor != null) sourceId = resourceVersions.configurationVersion(SOURCE, owner.getId(), anchor).getId();
        }
        var sourceRevision = approved(SOURCE, owner.getId(), project, sourceId);
        var source = sourceRevision.payload().toJavaObject(RuleExternalDatasource.class);
        require(Objects.equals(api.getDatasourceId(), source.getId()) && scope(source) == project
                && enabled(api.getStatus()) && enabled(source.getStatus()), "历史外数资源的状态或归属不匹配");
        Map<String, String> available = availableByProject.computeIfAbsent(project, variables::buildRefScriptNameMap);
        var requested = requestedPaths(api, source);
        Map<String, String> paths = new TreeMap<>();
        JSONObject recorded = supplied == null ? null : supplied.getJSONObject("paths");
        require(supplied == null || recorded != null && recorded.keySet().equals(requested), "模型冻结字段清单不匹配");
        for (String ref : requested) {
            require(available.containsKey(ref), "模型外数引用字段不在该数据源可用范围内：" + ref);
            String path = recorded == null ? available.get(ref) : recorded.getString(ref);
            require(path != null && !path.isBlank(), "外数引用缺少冻结字段路径");
            paths.put(ref, path);
        }
        JSONObject descriptor = new JSONObject(true);
        descriptor.put("format", FORMAT);
        descriptor.put("projectId", project);
        descriptor.put("apiId", apiId);
        descriptor.put("apiVersionId", apiRevision.versionId());
        descriptor.put("datasourceId", source.getId());
        descriptor.put("datasourceVersionId", sourceRevision.versionId());
        descriptor.put("paths", new JSONObject(new TreeMap<>(paths)));
        String keyId = supplied == null ? signatures.activeKeyId() : supplied.getString("keyId");
        descriptor.put("keyId", keyId);
        String seal = signatures.sign(keyId, FORMAT, CanonicalJson.write(List.of(descriptor, apiRevision.evidence(), sourceRevision.evidence())));
        descriptor.put("seal", seal);
        if (supplied != null) {
            require(MessageDigest.isEqual(CanonicalJson.write(descriptor).getBytes(StandardCharsets.UTF_8),
                    CanonicalJson.write(supplied).getBytes(StandardCharsets.UTF_8)), "模型外数绑定与本机审批证据不匹配");
        }
        return new Binding(descriptor, api, source, paths);
    }

    /**
     * 查找已经通过审批的外数配置。供 {@code load} 使用。
     *
     * @param type 用于选择处理分支的类型
     * @param id 目标记录主键
     * @param project 当前项目记录
     * @param pinnedId 指定的主键
     * @return 已审批配置
     * @throws IllegalArgumentException 外数接口审批配置与生效版本的业务内容不一致（字段
     */
    private Approved approved(String type, long id, long project, Long pinnedId) {
        var resource = resources.selectOne(new LambdaQueryWrapper<GovernedResource>()
                .eq(GovernedResource::getResourceType, type).eq(GovernedResource::getResourceId, id));
        require(resource != null && "ACTIVE".equals(resource.getEffectiveStatus())
                && Long.valueOf(id).equals(resource.getResourceId()) && type.equals(resource.getResourceType())
                && project == projectId(resource.getProjectId()) && resource.getEffectiveVersionId() != null,
                "外数资源缺少有效的本机治理版本：" + type + ":" + id);
        long versionId = pinnedId == null ? resource.getEffectiveVersionId() : pinnedId;
        var version = versions.selectById(versionId);
        require(version != null && Long.valueOf(versionId).equals(version.getId()) && Long.valueOf(id).equals(version.getResourceId())
                && type.equals(version.getResourceType()) && Objects.equals(resource.getId(), version.getGovernedResourceId())
                && "ACTIVE".equals(version.getEffectiveStatus()) && !Boolean.TRUE.equals(version.getDeleted())
                && version.getApprovalRequestId() != null && version.getSnapshotJson() != null
                && Objects.equals(version.getSnapshotDigest(), Sha256Digests.text(version.getSnapshotJson())),
                "外数历史版本归属或摘要校验失败：" + type + ":" + versionId);
        var approval = approvals.selectById(version.getApprovalRequestId());
        require(approval != null && version.getApprovalRequestId().equals(approval.getId())
                && "APPROVED".equals(approval.getStatus()) && approval.getReviewTime() != null
                && approval.getRequestNo() != null && !approval.getRequestNo().isBlank()
                && Long.valueOf(id).equals(approval.getResourceId()) && type.equals(approval.getResourceType())
                && projectId(approval.getProjectId()) == project && approval.getSubmittedSnapshotJson() != null
                && Objects.equals(approval.getSnapshotDigest(), Sha256Digests.text(approval.getSubmittedSnapshotJson())),
                "外数历史配置缺少完整的本机审批证据：" + type + ":" + versionId);
        var publicPayload = JSON.parseObject(version.getSnapshotJson());
        require(Long.valueOf(id).equals(publicPayload.getLong("id")), "审批快照内的资源 ID 不匹配");
        verifySecrets(version.getSecretPayloadCiphertext(), version.getSecretDigest(), publicPayload);
        var effective = secrets.restore(new ResourceSnapshot(version.getSnapshotJson(),
                version.getEffectiveStatus(), version.getSecretPayloadCiphertext(), version.getSecretDigest()));
        boolean identical = Objects.equals(approval.getSnapshotDigest(), version.getSnapshotDigest())
                && Objects.equals(approval.getSecretDigest(), version.getSecretDigest());
        if (!identical) {
            // 审批保留提交表示，而 MySQL JSON 列会重排对象键并规范空白。
            // 分别验真两份快照，再比对全部实际配置（含恢复后的凭据），不能只凭版本行 ID 放行。
            require((API.equals(type) || SOURCE.equals(type)) && ("UPDATE".equals(approval.getAction()) || "RESTORE".equals(approval.getAction())), "外数审批配置与生效版本不一致");
            verifySecrets(approval.getSecretPayloadCiphertext(), approval.getSecretDigest(), JSON.parseObject(approval.getSubmittedSnapshotJson()));
            var submitted = secrets.restore(new ResourceSnapshot(approval.getSubmittedSnapshotJson(),
                    version.getEffectiveStatus(), approval.getSecretPayloadCiphertext(), approval.getSecretDigest()));
            if (SOURCE.equals(type)) {
                var source = new JSONObject(submitted);
                require(project == projectId(source.getLong("projectId")) && Long.valueOf(id).equals(source.getLong("id")),
                        "外数数据源提交快照归属不匹配");
                submitted.remove("projectName");
                effective.remove("projectName");
            }
            var left = comparableApi(submitted, project);
            var right = comparableApi(effective, project);
            if (!left.equals(right)) {
                // Only schema field names are safe in errors. Values can contain credentials or request data.
                var fields = java.util.Arrays.stream(RuleExternalApiConfig.class.getDeclaredFields())
                        .map(java.lang.reflect.Field::getName)
                        .filter(key -> !Objects.equals(left.get(key), right.get(key))).sorted().toList();
                throw new IllegalArgumentException("外数接口审批配置与生效版本的业务内容不一致（字段："
                        + (fields.isEmpty() ? "未识别的配置项" : String.join("、", fields)) + "）");
            }
        }
        // Domain-separated keyed seal protects the private evidence. Neither a plaintext secret
        // nor its (possibly dictionary-checkable) governance digest goes into the descriptor.
        String evidence = CanonicalJson.write(List.of(resource.getId(), versionId, approval.getRequestNo(),
                approval.getId(), approval.getSnapshotDigest(), version.getSnapshotDigest(), Objects.toString(version.getSecretDigest(), "")));
        return new Approved((JSONObject) JSON.toJSON(effective), versionId, evidence);
    }

    /**
     * 提取可用于比对的接口配置。供 {@code approved} 使用。
     *
     * @param input 供本次处理读取的输入字段
     * @param project 当前项目记录
     * @return 可用于比对的接口配置
     */
    private static Map<String, Object> comparableApi(Map<String, Object> input, long project) {
        Map<String, Object> normalized = new TreeMap<>(input);
        // Older imports copied the destination scope into the submitted snapshot only.
        if (normalized.containsKey("projectId")) require(Long.toString(project).equals(String.valueOf(normalized.remove("projectId"))),
                "外数接口审批快照的项目与数据源归属不一致");
        if (normalized.containsKey("scope")) require((project == 0 ? "GLOBAL" : "PROJECT").equals(normalized.remove("scope")),
                "外数接口审批快照的作用域与数据源归属不一致");
        // 实体投影可能省略顶层值为 null 的属性；嵌套业务 JSON 仍区分 null 与缺失。
        normalized.values().removeIf(Objects::isNull);
        for (String key : List.of("unitPrice", "retryBackoffMultiplier", "qpsLimit")) {
            if (normalized.get(key) instanceof Number number) {
                normalized.put(key, new java.math.BigDecimal(number.toString()).stripTrailingZeros());
            }
        }
        for (String key : List.of("executionConfig", "authConfig", "authApiConfig", "headerConfig", "asyncCallbackConfig",
                "billingCondition", "payloadCaptureConfig", "successCondition", "retryCondition", "exceptionCondition",
                "tokenFailureCondition", "cacheKeyConfig", "requestMapping", "responseMapping", "queryConfig",
                "asyncPollConfig", "testSampleParams", "fallbackValue")) {
            if (normalized.get(key) instanceof String text) {
                if (text.isBlank()) normalized.remove(key);
                else if (text.stripLeading().startsWith("{") || text.stripLeading().startsWith("[")) normalized.put(key, JSON.parse(text));
            }
            if (normalized.get(key) == null) normalized.remove(key);
        }
        return normalized;
    }

    /**
     * 核对冻结时的凭据与当前可用凭据。供 {@code approved} 使用。
     *
     * @param ciphertext 密文
     * @param digest 用于核对内容一致性的摘要
     * @param payload 载荷，读取 {@code _secretConfigured}等字段
     */
    private void verifySecrets(String ciphertext, String digest, JSONObject payload) {
        JSONObject markers = payload.getJSONObject("_secretConfigured");
        if (ciphertext == null || ciphertext.isBlank()) {
            require((digest == null || digest.isBlank()) && (markers == null || markers.isEmpty()), "外数冻结凭据缺失");
            return;
        }
        String plain = cipher.decrypt(ciphertext);
        require(Objects.equals(Sha256Digests.text(plain), digest), "外数冻结凭据摘要不匹配");
        JSONObject restored = JSON.parseObject(plain);
        require(restored != null && markers != null && restored.keySet().equals(markers.keySet()), "外数冻结凭据清单不匹配");
        restored.forEach((key, value) -> require(Objects.equals(markers.get(key), value != null && !String.valueOf(value).isBlank()),
                "外数冻结凭据的配置状态不匹配"));
    }

    /**
     * 解析所选资源版本主键。供 {@code load} 使用。
     *
     * @param descriptor 描述信息
     * @param field 当前处理的字段
     * @return 所选资源版本主键，无可用值时返回 null
     */
    private static Long versionId(JSONObject descriptor, String field) {
        if (descriptor == null) return null;
        Long id = descriptor.getLong(field);
        require(id != null && id > 0, "外数绑定缺少有效版本标识");
        return id;
    }

    /**
     * 确定引用可使用的作用域。供 {@code load} 使用。
     *
     * @param source 供应商连接与鉴权配置
     * @return 引用可使用的作用域
     */
    private static long scope(RuleExternalDatasource source) {
        long project = projectId(source.getProjectId());
        require(project == 0 ? "GLOBAL".equals(source.getScope()) : project > 0 && "PROJECT".equals(source.getScope()), "外数数据源归属不明确");
        return project;
    }

    /**
     * 读取引用所属项目的主键。供 {@code scope} 使用。
     *
     * @param id 目标记录主键
     * @return 引用所属项目的主键
     */
    private static long projectId(Long id) { return id == null ? 0L : id; }
    /**
     * 判断模型外部绑定关系是否启用。供 {@code load} 使用。
     *
     * @param status 状态值
     * @return 模型外部绑定关系是否启用
     */
    private static boolean enabled(Integer status) { return Integer.valueOf(1).equals(status); }

    private Set<String> requestedPaths(RuleExternalApiConfig api, RuleExternalDatasource source) {
        if (fieldValidation != null) fieldValidation.validateApiConfiguration(scope(source), api);
        require("HTTP".equalsIgnoreCase(source.getProtocol())
                && (api.getRequestMode() == null || "SYNC".equalsIgnoreCase(api.getRequestMode()))
                && api.getRequestObjectId() == null && api.getResponseObjectId() == null, "下游模型仅支持同步 HTTP 接口及独立字段映射");
        var requested = new java.util.TreeSet<String>();
        for (String config : new String[]{api.getExecutionConfig(), api.getAuthApiConfig(), source.getAuthConfig(),
                api.getHeaderConfig(), api.getQueryConfig(), api.getRequestMapping(), api.getResponseMapping(),
                api.getBillingCondition(), api.getExceptionCondition(), api.getRetryCondition(), api.getTokenFailureCondition(),
                api.getCacheKeyConfig(), api.getSuccessCondition()}) {
            inspectConfig(config, requested);
        }
        return requested;
    }

    /**
     * 检查配置声明的外数绑定。供 {@code load} 使用。
     *
     * @param json JSON原文
     * @param requested 调用方指定的值
     */
    private void inspectConfig(String json, Set<String> requested) {
        if (json == null || json.isBlank()) return;
        String text = json.trim();
        if (text.startsWith("{") || text.startsWith("[")) inspect(JSON.parse(text), requested);
    }

    /**
     * 检查指定资源的版本引用。供 {@code inspectConfig} 使用。
     *
     * @param node 当前处理的节点
     * @param requested 调用方指定的值
     */
    private void inspect(Object node, Set<String> requested) {
        if (node instanceof Collection<?> list) {
            list.forEach(value -> inspect(value, requested));
        } else if (node instanceof JSONObject obj) {
            String kind = obj.getString("kind");
            if ("LITERAL".equals(kind)) return;
            if (kind != null && OperandVersion.fixedVersionId(obj) != null)
                require("BUSINESS_VERSION".equals(obj.getString("versionSource")), "模型外数引用仅支持指定业务版本");
            if ("REFERENCE".equals(kind) || "PATH".equals(kind) && obj.get("refId") != null) {
                Long id = obj.getLong("refId");
                String type = obj.getString("refType");
                require(id != null && id > 0 && type != null && Set.of("VARIABLE", "CONSTANT", "DATA_OBJECT", "DATA_OBJECT_ROOT").contains(type),
                        "外数配置包含未冻结的字段引用");
                requested.add(type + ":" + id);
            }
            for (var entry : obj.entrySet()) {
                String key = entry.getKey();
                Object value = entry.getValue();
                if (SAMPLE_KEYS.contains(key) || com.hengshucredit.rule.server.governance.SourceVersions.KEY.equals(key)) continue;
                if ("validationRuleIds".equals(key)) {
                    if (!ValidationBindings.read(value).isEmpty())
                        require(fieldValidation != null, "模型外数的输入校验规则不可验证");
                    continue;
                }
                if ("steps".equals(key)) {
                    require(value == null || value instanceof Collection<?> values && values.isEmpty(),
                            "模型仅支持同步接口自身的请求；多步调用需独立校验：" + key);
                }
                require(!("apiConfigId".equals(key) || "authApiConfigId".equals(key)) || value == null, "模型外数包含未冻结的关联 API");
                if ("authApiConfig".equals(key) && value instanceof String auth) inspectConfig(auth, requested);
                else inspect(value, requested);
            }
        }
    }

    /**
     * 要求绑定的目标存在并满足使用条件。供 {@code load} 使用。
     *
     * @param allowed 允许
     * @param message 返回或记录的提示信息
     */
    private static void require(boolean allowed, String message) {
        if (!allowed) throw new IllegalArgumentException(message);
    }
}
