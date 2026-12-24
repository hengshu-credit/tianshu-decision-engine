package com.hengshucredit.rule.server.governance;

import com.hengshucredit.rule.server.service.ExternalApiExecutionConfig;

import com.alibaba.fastjson.JSON;
import com.hengshucredit.rule.server.artifact.CanonicalJson;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Function;

/**
 * 单表资源的治理实现，使用可配置的身份、状态和字段约束统一处理快照、凭据及生命周期写入。
 *
 * @param <T> 当前适配器管理的业务实体类型
 */
public class SimpleEntityGovernedResourceAdapter<T>
        implements GovernedResourceAdapter {

    private static final Set<String> READ_ONLY_KEYS = Set.of(
            "createTime", "updateTime", "accessToken", "configuredSecrets", "builtIn", "ownerProjectId", "ownerScope");
    private static final Set<String> BUSINESS_VALUE_KEYS = Set.of(
            "testParams", "testSampleParams", "sampleParams", "sample", "samples", "requestSample", "responseSample", "defaultValue", "optionValue");

    private final String resourceType;
    private final Class<T> entityType;
    private final EntityStore<T> store;
    private final Function<T, Long> idGetter;
    private final BiConsumer<T, Long> idSetter;
    private final Function<T, Integer> statusGetter;
    private final BiConsumer<T, Integer> statusSetter;
    private final Set<String> requiredKeys;
    private final Set<String> sensitiveKeys;
    private final GovernanceSecretCodec secretCodec;

    /**
     * 以实体类型、字段约束和主键及状态访问函数配置通用单表适配器。
     *
     * @param resourceType 治理资源类型
     * @param entityType 实体反序列化所需的类型
     * @param store 业务实体读写接口
     * @param idGetter 读取资源主键的函数
     * @param idSetter 写入资源主键的回调
     * @param statusGetter 读取业务状态的函数
     * @param statusSetter 设置业务状态的回调
     * @param requiredKeys 必须填写的业务字段名
     * @param sensitiveKeys 需保护的敏感字段名
     * @param secretCodec 快照凭据加解密组件
     */
    public SimpleEntityGovernedResourceAdapter(
            String resourceType,
            Class<T> entityType,
            EntityStore<T> store,
            Function<T, Long> idGetter,
            BiConsumer<T, Long> idSetter,
            Function<T, Integer> statusGetter,
            BiConsumer<T, Integer> statusSetter,
            Set<String> requiredKeys,
            Set<String> sensitiveKeys,
            GovernanceSecretCodec secretCodec) {
        this.resourceType = resourceType;
        this.entityType = entityType;
        this.store = store;
        this.idGetter = idGetter;
        this.idSetter = idSetter;
        this.statusGetter = statusGetter;
        this.statusSetter = statusSetter;
        this.requiredKeys = requiredKeys == null
                ? Set.of() : Set.copyOf(requiredKeys);
        this.sensitiveKeys = sensitiveKeys == null
                ? Set.of() : Set.copyOf(sensitiveKeys);
        this.secretCodec = secretCodec;
    }

    /**
     * 查询构造时注册的治理类型。
     *
     * @return 当前适配器处理的资源类型码
     */
    @Override
    public String resourceType() {
        return resourceType;
    }

    /**
     * 判断单表资源能否提前保存未生效的主记录。
     *
     * @return 支持未生效草稿工作区
     */
    @Override
    public boolean supportsDraftWorkspace() { return true; }

    /**
     * 从业务表读取实体，将启用、停用或删除状态和公开内容转换为治理快照。
     *
     * @param resourceId 业务资源主键
     * @return 供审批比对和应用的配置快照
     */
    @Override
    public ResourceSnapshot loadEffective(Long resourceId) {
        T entity = store.load(resourceId);
        if (entity == null) {
            throw new IllegalArgumentException(
                    resourceType + " 资源不存在: " + resourceId);
        }
        return normalizeDraft(new ResourceSnapshot(
                JSON.toJSONString(entity),
                statusGetter != null && Integer.valueOf(-1).equals(statusGetter.apply(entity)) ? "DELETED" : statusGetter != null
                        && Integer.valueOf(0).equals(
                        statusGetter.apply(entity))
                        ? "DISABLED" : "ACTIVE",
                null, null));
    }

    /**
     * 去掉客户端不可修改的只读字段，按敏感字段清单拆分公开内容和密文。
     *
     * @param draft 待处理的资源草稿快照
     * @return 供审批比对和应用的配置快照
     */
    @Override
    public ResourceSnapshot normalizeDraft(ResourceSnapshot draft) {
        Map<String, Object> value = new LinkedHashMap<>(
                CanonicalJson.readMap(draft.snapshotJson()));
        READ_ONLY_KEYS.forEach(value::remove);
        return secretCodec.normalize(new ResourceSnapshot(
                        CanonicalJson.write(value),
                        draft.effectiveStatus(),
                        draft.secretPayloadCiphertext(),
                        draft.secretDigest()),
                sensitiveKeys);
    }

    /**
     * 逐项检查资源注册时声明的必填字段。
     *
     * @param draft 待处理的资源草稿快照
     * @return 预检问题列表，通过时为空
     */
    @Override
    public List<GovernanceIssue> validate(ResourceSnapshot draft) {
        Map<String, Object> value =
                CanonicalJson.readMap(draft.snapshotJson());
        List<GovernanceIssue> issues = new ArrayList<>();
        for (String requiredKey : requiredKeys) {
            Object required = value.get(requiredKey);
            if (required == null || String.valueOf(required).isBlank()) {
                issues.add(GovernanceIssue.error(
                        "RESOURCE_FIELD_REQUIRED",
                        requiredKey + " 不能为空",
                        resourceType, longValue(value.get("id")),
                        "$." + requiredKey));
            }
        }
        return issues;
    }

    /**
     * 从公开草稿中收集可静态定位的资源主键及引用路径。
     *
     * @param draft 待处理的资源草稿快照
     * @return 带引用路径和目标主键的依赖列表
     */
    @Override
    public List<ResourceDependencyRef> collectDependencies(
            ResourceSnapshot draft) {
        return dependenciesIn(draft.snapshotJson());
    }

    /**
     * 解析完整快照中的资源引用并对等价依赖去重。
     *
     * @param snapshotJson 资源配置的快照文本
     * @return 带引用路径和目标主键的依赖列表
     */
    static List<ResourceDependencyRef> dependenciesIn(String snapshotJson) {
        List<ResourceDependencyRef> dependencies = new ArrayList<>();
        collect(CanonicalJson.readMap(snapshotJson),
                "$", dependencies);
        return dependencies.stream().distinct().toList();
    }

    /**
     * 统一比较资源的公开业务字段和受保护凭据状态。
     *
     * @param left 变更前的快照
     * @param right 变更后的快照
     * @return 按配置路径列出的变化
     */
    @Override
    public ResourceDiff diff(ResourceSnapshot left,
                             ResourceSnapshot right) {
        return JsonResourceDiff.compare(left, right);
    }

    /**
     * 恢复受保护内容后由审批动作确定业务状态，按主键新增、更新或完整恢复生产记录。
     *
     * @param context 审批动作、目标版本和待应用快照
     * @return 实际写入的主键、版本及生效状态
     */
    @Override
    public AppliedResource apply(ApprovalApplyContext context) {
        Map<String, Object> restored = secretCodec.restore(
                context.snapshot());
        T entity = JSON.parseObject(
                CanonicalJson.write(restored), entityType);
        String action = context.action() == null
                ? "UPDATE"
                : context.action().toUpperCase(Locale.ROOT);
        String effectiveStatus = switch (action) {
            case "DRAFT_CREATE", "DRAFT_UPDATE" -> "DRAFT";
            case "DELETE", "DRAFT_DELETE" -> "DELETED";
            case "DISABLE" -> "DISABLED";
            case "CREATE", "ENABLE", "RESTORE", "SET_LATEST" -> "ACTIVE";
            default -> context.snapshot().effectiveStatus() == null
                    ? "ACTIVE" : context.snapshot().effectiveStatus();
        };
        if (statusSetter != null) {
            statusSetter.accept(entity,
                    "ACTIVE".equals(effectiveStatus) ? 1
                            : "DELETED".equals(effectiveStatus) ? -1 : 0);
        }
        if (context.insertRoot()) {
            idSetter.accept(entity, null);
            store.insert(entity);
        } else {
            if (context.resourceId() == null) {
                throw new IllegalArgumentException(
                        "非创建操作必须指定资源 ID");
            }
            idSetter.accept(entity, context.resourceId());
            if (context.projectionOnly() || context.selectingLatest()) store.restore(entity); else store.update(entity);
        }
        Long resourceId = idGetter.apply(entity);
        if (resourceId == null) {
            throw new IllegalStateException(
                    "资源写入后没有返回 ID");
        }
        return new AppliedResource(resourceId,
                context.nextVersionNo(), effectiveStatus, null);
    }

    /**
     * 递归提取配置、脚本和序列化数组中的显式引用，保留固定版本身份，跳过业务字面量和样例。
     *
     * @param value 当前遍历的配置节点
     * @param path 配置字段路径
     * @param dependencies 接收识别结果的依赖列表
     */
    private static void collect(Object value,
                         String path,
                         List<ResourceDependencyRef> dependencies) {
        if (value instanceof Map<?, ?> rawMap) {
            @SuppressWarnings("unchecked")
            Map<String, Object> map = (Map<String, Object>) rawMap;
            if ("LITERAL".equals(map.get("kind"))) return;
            SourceVersions.validate(map);
            for (Map.Entry<String, Object> entry : map.entrySet()) {
                if (SourceVersions.KEY.equals(entry.getKey())) continue;
                if (BUSINESS_VALUE_KEYS.contains(entry.getKey())) {
                    if (ExternalApiExecutionConfig.isRequestFieldDefault(entry.getKey(), path, map))
                        ExternalApiExecutionConfig.visitDefaultOperands(entry.getValue(), path + "." + entry.getKey(),
                                (parent, child) -> parent + "." + child, (at, operand) -> collect(operand, at, dependencies));
                    continue;
                }
                Long id = longValue(entry.getValue());
                String targetType = dependencyType(
                        entry.getKey(), map);
                if ("targetVarId".equals(entry.getKey()) && path.contains(".openApiConfigJson") && path.contains(".requestMappings["))
                    targetType = refType(map.get("targetRefType"));
                if ("sourceVarId".equals(entry.getKey()) && path.contains(".openApiConfigJson") && path.contains(".responseMappings["))
                    targetType = refType(map.get("sourceRefType"));
                if (targetType != null && id != null && id > 0) {
                    DependencyVersionSelection selection = SourceVersions.selection(map, targetType, id);
                    if (selection == null) selection = DependencyVersionSelection.forReference(entry.getKey(), map, id);
                    if (selection != null) targetType = "CONSTANT".equals(selection.refType()) ? "VARIABLE" : selection.refType();
                    dependencies.add(new ResourceDependencyRef(
                            "DATA_OBJECT_ROOT".equals(targetType) ? "DATA_OBJECT" : targetType, id, targetType,
                            path + "." + entry.getKey(),
                            "REFERENCES", true, selection));
                }
                if ((Set.of("script", "requestScript", "responseScript", "conditionExpression", "expression").contains(entry.getKey())
                        || "implScript".equals(entry.getKey()) && "SCRIPT".equals(map.get("implType")))
                        && entry.getValue() instanceof String script && !script.isBlank()) {
                    var scriptTree = new com.alibaba.fastjson.JSONObject(); scriptTree.put("script", script);
                    for (var reference : com.hengshucredit.rule.server.service.OperandDependencyCollector.collectReferences(scriptTree)) {
                        DependencyVersionSelection selection = "FIXED".equals(reference.getVersionMode())
                                ? new DependencyVersionSelection(reference.getRefType(), reference.getRefId(),
                                "RULE".equals(reference.getRefType()) ? "RULE_BINDING" : java.util.Objects.toString(reference.getVersionSource(), "SNAPSHOT"),
                                "RULE".equals(reference.getRefType()) ? reference.getVersionBindingId() : reference.getVersionId()) : null;
                        String type = "CONSTANT".equals(reference.getRefType()) ? "VARIABLE" : reference.getRefType();
                        dependencies.add(new ResourceDependencyRef("DATA_OBJECT_ROOT".equals(type) ? "DATA_OBJECT" : type, reference.getRefId(), type,
                                path + "." + entry.getKey() + reference.getPath().substring("$.script".length()), "REFERENCES", true, selection));
                    }
                }
                if ("inputValidationConfig".equals(entry.getKey()) && entry.getValue() != null) {
                    Object bindings = entry.getValue();
                    if (bindings instanceof String text && text.stripLeading().startsWith("{")) bindings = JSON.parseObject(text);
                    if (bindings instanceof Map<?,?> values) for (var binding : values.entrySet()) {
                        for (var item : com.hengshucredit.rule.server.service.ValidationBindings.read(binding.getValue())) {
                            if (!(item instanceof Map<?,?>)) dependencies.add(new ResourceDependencyRef(
                                    "FIELD_VALIDATION", SourceVersions.positiveId(item), "FIELD_VALIDATION",
                                    path + ".inputValidationConfig." + binding.getKey(), "REFERENCES", true));
                        }
                    }
                }
                Object referenceIds = entry.getValue();
                if (targetType != null && referenceIds instanceof String text && text.stripLeading().startsWith("[")) {
                    referenceIds = JSON.parseArray(text);
                }
                if (targetType != null && referenceIds instanceof List<?> ids) {
                    for (int index = 0; index < ids.size(); index++) {
                        Long itemId = longValue(ids.get(index));
                        if (itemId != null && itemId > 0) {
                            dependencies.add(new ResourceDependencyRef(
                                    "DATA_OBJECT_ROOT".equals(targetType) ? "DATA_OBJECT" : targetType, itemId, targetType,
                                    path + "." + entry.getKey()
                                            + "[" + index + "]",
                                    "REFERENCES", true, SourceVersions.selection(map, targetType, itemId)));
                        }
                    }
                }
                collect(entry.getValue(),
                        path + "." + entry.getKey(), dependencies);
            }
        } else if (value instanceof List<?> list) {
            for (int index = 0; index < list.size(); index++) {
                collect(list.get(index), path + "[" + index + "]",
                        dependencies);
            }
        } else if (value instanceof String text) {
            String trimmed = text.trim();
            if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
                Object nested;
                try {
                    nested = JSON.parse(trimmed);
                } catch (com.alibaba.fastjson.JSONException ignored) {
                    // User-authored scripts and templates may resemble JSON.
                    return;
                }
                if (nested instanceof Map<?, ?> || nested instanceof List<?>) collect(nested, path + "[json]", dependencies);
            }
        }
    }

    /**
     * 根据属性角色和相邻类型标记识别主键指向的资源。
     *
     * @param key 配置字段名
     * @param owner 当前属性所属的配置对象
     * @return 关联资源类别，普通字段返回 null
     */
    private static String dependencyType(String key,
                                  Map<String, Object> owner) {
        return switch (key) {
            case "projectId" -> "PROJECT";
            case "modelId", "refModelId" -> "MODEL";
            case "variableId", "refVariableId" -> "VARIABLE";
            case "_varId" -> refType(owner.get("_refType") == null
                    ? owner.get("refType") : owner.get("_refType"));
            case "leftVarId" -> refType(owner.get("leftRefType"));
            case "rightVarId" -> refType(owner.get("rightRefType"));
            case "_targetVarId" -> refType(owner.get("_targetRefType"));
            case "_condVarId" -> refType(owner.get("_condVarRefType"));
            case "_matchVarId" -> refType(owner.get("_matchVarRefType"));
            case "_checkVarId" -> refType(owner.get("_checkVarRefType"));
            case "_rightVarId" -> refType(owner.get("_rightRefType"));
            case "varId", "refId" -> refType(owner.get("refType"));
            case "functionId" -> "FUNCTION";
            case "definitionId", "ruleId" -> "RULE";
            case "experimentId" -> "EXPERIMENT";
            case "datasourceId" -> owner.containsKey("sql")
                    ? "DATABASE" : "EXTERNAL_DATASOURCE";
            case "dbDatasourceId" -> "DATABASE";
            case "sftpDatasourceId" -> "SFTP";
            case "apiConfigId", "apiId" -> "EXTERNAL_API";
            case "listId", "listIds", "listLibraryId" -> "LIST_LIBRARY";
            case "validationRuleId", "validationRuleIds" -> "FIELD_VALIDATION";
            case "objectId", "parentObjectId", "refObjectId",
                    "requestObjectId", "responseObjectId" ->
                    "DATA_OBJECT";
            default -> null;
        };
    }

    /**
     * 统一引用类型别名，兼容没有明确类型的旧变量引用。
     *
     * @param value 原始引用类型
     * @return 用于依赖查询的资源类别
     */
    private static String refType(Object value) {
        if (value == null) {
            return "VARIABLE";
        }
        String type = String.valueOf(value)
                .toUpperCase(Locale.ROOT);
        return switch (type) {
            case "MODEL", "MODEL_OUTPUT", "RULE", "EXPERIMENT", "EXTERNAL_API", "EXTERNAL_DATASOURCE",
                 "DATABASE", "SFTP", "LIST_LIBRARY", "FIELD_VALIDATION" -> type;
            case "FUNCTION" -> "FUNCTION";
            case "DATA_OBJECT", "OBJECT" -> "DATA_OBJECT";
            case "DATA_OBJECT_ROOT" -> type;
            default -> "VARIABLE";
        };
    }

    /**
     * 解析依赖扫描中可能为数字文本的资源身份。
     *
     * @param value 待检查的字段值
     * @return 长整数，空白或格式异常时为 null
     */
    private static Long longValue(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value == null || String.valueOf(value).isBlank()) {
            return null;
        }
        try {
            return Long.valueOf(String.valueOf(value));
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    /**
     * 屏蔽不同业务表的查询及写入差异，供单表适配器新增、修改和恢复生产配置。
     *
     * @param <T> 持久化的业务实体类型
     */
    public interface EntityStore<T> {
        /**
         * 读取指定主键的当前业务记录。
         *
         * @param id 业务资源主键
         * @return 业务实体，未命中时可为空
         */
        T load(Long id);

        /**
         * 插入新业务记录，由实现回填生成的主键。
         *
         * @param entity 待写入的业务实体
         */
        void insert(T entity);

        /**
         * 以实体携带的既有主键更新业务记录。
         *
         * @param entity 待写入的业务实体
         */
        void update(T entity);
        /**
         * 按快照恢复生产配置，默认委托更新方法，需要显式清空字段的存储可覆盖。
         *
         * @param entity 待写入的业务实体
         */
        default void restore(T entity) { update(entity); }
    }
}
