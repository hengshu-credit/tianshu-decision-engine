package com.hengshucredit.rule.server.governance;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.TypeReference;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.hengshucredit.rule.model.entity.RuleDataObject;
import com.hengshucredit.rule.model.entity.RuleDataObjectField;
import com.hengshucredit.rule.model.entity.RuleDataObjectFieldOption;
import com.hengshucredit.rule.server.service.DataObjectFieldReferenceValidator;
import com.hengshucredit.rule.server.mapper.RuleDataObjectMapper;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.mapper.RuleDataObjectFieldMapper;
import com.hengshucredit.rule.server.mapper.RuleDataObjectFieldOptionMapper;
import com.hengshucredit.rule.server.mapper.RuleVariableMapper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 数据对象治理适配器，将对象、字段与枚举选项作为整体保存，按实际字段身份重建父子关系并保护在用引用。
 */
public class DataObjectGovernedResourceAdapter
        extends AggregateEntityGovernedResourceAdapter<RuleDataObject> {

    private final RuleDataObjectFieldMapper fieldMapper;
    private final RuleDataObjectFieldOptionMapper optionMapper;
    private final DataObjectFieldReferenceValidator referenceValidator;
    @jakarta.annotation.Resource @org.springframework.context.annotation.Lazy
    private com.hengshucredit.rule.server.testdata.TestDataCatalog mockCatalog;
    @jakarta.annotation.Resource private VariableSourceReferenceValidator sourceValidator;
    @jakarta.annotation.Resource private DataObjectUpdateReferenceGuard updateReferenceGuard;

    /**
     * 写入前重新检查数据对象字段的删除和变型影响，避免预检后新增的引用失效。
     *
     * @param context 审批动作、目标版本和待应用快照
     * @return 实际写入的主键、版本及生效状态
     */
    @Override
    public AppliedResource apply(ApprovalApplyContext context) {
        if ("UPDATE".equals(context.action()) && updateReferenceGuard != null) {
            List<GovernanceIssue> issues = updateReferenceGuard.validate(context.resourceId(),
                    CanonicalJson.readMap(context.snapshot().snapshotJson()));
            if (!issues.isEmpty()) throw new IllegalArgumentException(issues.get(0).message());
        }
        return super.apply(context);
    }

    /**
     * 为旧对象快照补全脚本名、延迟加载和引用方式的兼容默认值。
     *
     * @param draft 待处理的资源草稿快照
     * @return 供审批比对和应用的配置快照
     */
    @Override
    @SuppressWarnings("unchecked")
    public ResourceSnapshot normalizeDraft(ResourceSnapshot draft) {
        Map<String, Object> value = CanonicalJson.readMap(draft.snapshotJson());
        String rootName = stringValue(value.get("scriptName"));
        if (rootName == null || rootName.isBlank()) value.put("scriptName", value.get("objectCode"));
        // Old versions must restore their defaults, not retain a newer projection's non-null settings.
        value.putIfAbsent("lazyLoadReferences", false);
        if (value.get("fields") instanceof List<?> fields) {
            for (Object field : fields) if (field instanceof Map<?, ?>) {
                ((Map<String, Object>) field).putIfAbsent("referenceMode", "VALUE");
            }
        }
        return super.normalizeDraft(new ResourceSnapshot(CanonicalJson.write(value), draft.effectiveStatus(),
                draft.secretPayloadCiphertext(), draft.secretDigest()));
    }

    /**
     * 装配数据对象主表、字段与选项写入能力。
     *
     * @param store 业务实体读写接口
     * @param fieldMapper 数据对象字段读写接口
     * @param optionMapper 字段选项读写接口
     * @param secretCodec 快照凭据加解密组件
     */
    public DataObjectGovernedResourceAdapter(
            SimpleEntityGovernedResourceAdapter.EntityStore<RuleDataObject>
                    store,
            RuleDataObjectFieldMapper fieldMapper,
            RuleDataObjectFieldOptionMapper optionMapper,
            GovernanceSecretCodec secretCodec) {
        this(store, fieldMapper, optionMapper, secretCodec, null);
    }

    /**
     * 为字段引用校验增加变量查询入口。
     *
     * @param store 业务实体读写接口
     * @param fieldMapper 数据对象字段读写接口
     * @param optionMapper 字段选项读写接口
     * @param secretCodec 快照凭据加解密组件
     * @param variableMapper 变量定义查询接口
     */
    public DataObjectGovernedResourceAdapter(
            SimpleEntityGovernedResourceAdapter.EntityStore<RuleDataObject>
                    store,
            RuleDataObjectFieldMapper fieldMapper,
            RuleDataObjectFieldOptionMapper optionMapper,
            GovernanceSecretCodec secretCodec,
            RuleVariableMapper variableMapper) {
        this(store, fieldMapper, optionMapper, secretCodec, variableMapper, null);
    }

    /**
     * 配置对象聚合治理，按字段、对象和变量的稳定身份校验引用。
     *
     * @param store 业务实体读写接口
     * @param fieldMapper 数据对象字段读写接口
     * @param optionMapper 字段选项读写接口
     * @param secretCodec 快照凭据加解密组件
     * @param variableMapper 变量定义查询接口
     * @param objectMapper 数据对象查询接口
     */
    public DataObjectGovernedResourceAdapter(
            SimpleEntityGovernedResourceAdapter.EntityStore<RuleDataObject> store,
            RuleDataObjectFieldMapper fieldMapper,
            RuleDataObjectFieldOptionMapper optionMapper,
            GovernanceSecretCodec secretCodec,
            RuleVariableMapper variableMapper,
            RuleDataObjectMapper objectMapper) {
        super(new SimpleEntityGovernedResourceAdapter<>(
                GovernanceResourceTypes.DATA_OBJECT,
                RuleDataObject.class,
                store,
                RuleDataObject::getId,
                RuleDataObject::setId,
                RuleDataObject::getStatus,
                RuleDataObject::setStatus,
                Set.of("objectCode", "objectLabel", "objectType"),
                Set.of(),
                secretCodec));
        this.fieldMapper = fieldMapper;
        this.optionMapper = optionMapper;
        this.referenceValidator = new DataObjectFieldReferenceValidator(variableMapper, objectMapper, fieldMapper);
    }

    /**
     * 按排序号和主键读取对象字段及选项，原地补齐聚合快照。
     *
     * @param resourceId 业务资源主键
     * @param snapshot 本次操作的资源快照
     */
    @Override
    protected void enrichSnapshot(Long resourceId,
                                  Map<String, Object> snapshot) {
        List<RuleDataObjectField> fields = fieldMapper.selectList(
                new LambdaQueryWrapper<RuleDataObjectField>()
                        .eq(RuleDataObjectField::getObjectId, resourceId)
                        .orderByAsc(RuleDataObjectField::getSortOrder)
                        .orderByAsc(RuleDataObjectField::getId));
        List<Map<String, Object>> values = new ArrayList<>();
        for (RuleDataObjectField field : fields) {
            Map<String, Object> value = new LinkedHashMap<>(
                    CanonicalJson.readMap(JSON.toJSONString(field)));
            value.put("options", optionMapper.selectList(
                    new LambdaQueryWrapper<RuleDataObjectFieldOption>()
                            .eq(RuleDataObjectFieldOption::getFieldId,
                                    field.getId())
                            .orderByAsc(
                                    RuleDataObjectFieldOption::getSortOrder)
                            .orderByAsc(
                                    RuleDataObjectFieldOption::getId)));
            values.add(value);
        }
        snapshot.put("fields", values);
    }

    /**
     * 判断依赖是否来自字段的所属对象标识。
     *
     * @param dependency 待判断的资源引用
     * @return 仅字段集合中指向本对象的归属路径返回 true
     */
    @Override
    protected boolean isOwnershipReference(
            ResourceDependencyRef dependency) {
        return isCollectionOwnershipReference(
                dependency, "fields", "objectId");
    }

    /**
     * 按常规创建策略将对象快照中的字段和选项应用到主记录。
     *
     * @param resourceId 业务资源主键
     * @param snapshot 本次操作的资源快照
     */
    @Override
    protected void applyAggregate(Long resourceId,
                                  Map<String, Object> snapshot) {
        applyFields(resourceId, snapshot);
    }

    /**
     * 保存对象字段并随落库结果返回新旧 ID 对应关系。
     *
     * @param applied 主记录的实际写入结果
     * @param snapshot 本次操作的资源快照
     * @return 实际写入的主键、版本及生效状态
     */
    @Override
    protected AppliedResource applyAggregateWithResult(
            AppliedResource applied, Map<String, Object> snapshot) {
        Map<Long, Long> fields = applyFields(applied.resourceId(), snapshot);
        return new AppliedResource(applied.resourceId(), applied.versionNo(),
                applied.effectiveStatus(), applied.artifactId(), fields);
    }

    /**
     * 为普通新增或更新写入对象字段，新增项由目标库分配主键。
     *
     * @param resourceId 业务资源主键
     * @param snapshot 本次操作的资源快照
     * @return 快照字段主键到落库主键的映射
     */
    private Map<Long, Long> applyFields(Long resourceId,
                                      Map<String, Object> snapshot) {
        return applyFields(resourceId, snapshot, false);
    }

    /**
     * 根据恢复方式选择是否沿用历史字段 ID，写入后返回真实映射。
     *
     * @param context 审批动作、目标版本和待应用快照
     * @param applied 主记录的实际写入结果
     * @param snapshot 本次操作的资源快照
     * @return 实际写入的主键、版本及生效状态
     */
    @Override
    protected AppliedResource applyAggregateWithResult(ApprovalApplyContext context, AppliedResource applied, Map<String, Object> snapshot) {
        Map<Long, Long> fields = applyFields(applied.resourceId(), snapshot, context.reuseVersion());
        return new AppliedResource(applied.resourceId(), applied.versionNo(), applied.effectiveStatus(), applied.artifactId(), fields);
    }

    /**
     * 校验源 ID 唯一性后清理移除项，按父子依赖逐批写入字段并重建选项。
     *
     * @param resourceId 业务资源主键
     * @param snapshot 本次操作的资源快照
     * @param reuse 是否保留历史版本中的主键
     * @return 快照字段主键到实际主键的映射
     * @throws IllegalArgumentException 主键重复或冲突、父引用缺失或成环
     */
    private Map<Long, Long> applyFields(Long resourceId, Map<String, Object> snapshot, boolean reuse) {
        List<RuleDataObjectField> existing = fieldMapper.selectList(
                new LambdaQueryWrapper<RuleDataObjectField>()
                        .eq(RuleDataObjectField::getObjectId, resourceId));
        Map<Long, RuleDataObjectField> existingById = new HashMap<>();
        existing.forEach(field -> existingById.put(field.getId(), field));

        List<FieldDraft> drafts = parseDrafts(snapshot);
        Set<Long> retainedIds = new HashSet<>();
        Set<Long> sourceIds = new HashSet<>();
        for (FieldDraft draft : drafts) {
            if (draft.field().getId() != null && !sourceIds.add(draft.field().getId())) {
                throw new IllegalArgumentException("数据对象字段 ID 重复，无法建立唯一引用映射");
            }
            if (draft.field().getId() != null
                    && existingById.containsKey(draft.field().getId())) {
                retainedIds.add(draft.field().getId());
            }
        }
        for (RuleDataObjectField removed : existing) {
            if (!retainedIds.contains(removed.getId())) {
                optionMapper.delete(new LambdaQueryWrapper<
                                RuleDataObjectFieldOption>()
                        .eq(RuleDataObjectFieldOption::getFieldId,
                                removed.getId()));
                fieldMapper.deleteById(removed.getId());
            }
        }

        Map<Long, Long> remappedIds = new HashMap<>();
        List<FieldDraft> pending = new ArrayList<>(drafts);
        int guard = pending.size() + 1;
        while (!pending.isEmpty() && guard-- > 0) {
            boolean progressed = false;
            for (int index = pending.size() - 1; index >= 0; index--) {
                FieldDraft draft = pending.get(index);
                Long parentId = draft.field().getParentFieldId();
                if (parentId != null
                        && !retainedIds.contains(parentId)
                        && !remappedIds.containsKey(parentId)) {
                    continue;
                }
                RuleDataObjectField field = draft.field();
                Long clientId = field.getId();
                field.setObjectId(resourceId);
                field.setProjectId(longValue(snapshot.get("projectId")));
                field.setScope(stringValue(snapshot.get("scope")));
                field.setStatus(field.getStatus() == null
                        ? 1 : field.getStatus());
                if (parentId != null
                        && remappedIds.containsKey(parentId)) {
                    field.setParentFieldId(remappedIds.get(parentId));
                }
                if (clientId != null
                        && existingById.containsKey(clientId)) {
                    fieldMapper.updateById(field);
                } else {
                    if (reuse && clientId != null && fieldMapper.selectById(clientId) != null)
                        throw new IllegalArgumentException("历史字段 ID 已被其他对象占用，不能复用原版本");
                    if (!reuse) field.setId(null);
                    fieldMapper.insert(field);
                }
                if (clientId != null) {
                    remappedIds.put(clientId, field.getId());
                }
                replaceOptions(field.getId(), draft.options(), reuse);
                pending.remove(index);
                progressed = true;
            }
            if (!progressed) {
                throw new IllegalArgumentException(
                        "数据对象字段存在缺失或循环的父字段引用");
            }
        }
        return remappedIds;
    }

    /**
     * 预检对象及字段样例、来源配置、引用类型和父字段完整性。
     *
     * @param snapshot 本次操作的资源快照
     * @param issues 接收校验问题的列表
     */
    @Override
    protected void validateAggregate(Map<String, Object> snapshot,
                                     List<GovernanceIssue> issues) {
        List<FieldDraft> fields = parseDrafts(snapshot);
        RuleDataObject owner = JSON.parseObject(CanonicalJson.write(snapshot), RuleDataObject.class);
        if ((owner.getExampleMode() != null || owner.getMockRuleId() != null) && !mockCatalog.validExample(owner.getExampleMode(), owner.getMockRuleId(), "OBJECT", owner.getProjectId(), owner.getExampleCaseBinding()))
            issues.add(GovernanceIssue.error("MOCK_RULE_INVALID", "请检查整体对象示例的规则、用例路径与数据类型", "DATA_OBJECT", owner.getId(), "$.mockRuleId"));
        validateObjectSource(snapshot, owner, issues);
        if ("API".equals(owner.getSourceType()) && sourceValidator != null) {
            var source = new com.hengshucredit.rule.model.entity.RuleVariable();
            source.setProjectId(owner.getProjectId()); source.setScope(owner.getScope());
            source.setVarCode(owner.getObjectCode()); source.setVarSource("API"); source.setSourceConfig(owner.getSourceContent());
            issues.addAll(sourceValidator.validate(source));
            for (FieldDraft field : fields) if (field.field().getSourceConfig() != null) {
                var config = JSON.parseObject(owner.getSourceContent());
                config.putAll(JSON.parseObject(field.field().getSourceConfig()));
                source.setSourceConfig(config.toJSONString());
                issues.addAll(sourceValidator.validate(source));
            }
        }
        List<RuleDataObjectField> referenceFields = fields.stream().map(FieldDraft::field).toList();
        Set<Long> ids = new HashSet<>();
        for (FieldDraft draft : fields) {
            RuleDataObjectField field = draft.field();
            if (field.getId() != null) {
                ids.add(field.getId());
            }
            if (field.getVarCode() == null
                    || field.getVarCode().isBlank()
                    || field.getVarType() == null
                    || field.getVarType().isBlank()) {
                issues.add(GovernanceIssue.error(
                        "DATA_OBJECT_FIELD_INVALID",
                        "数据对象字段编码和类型不能为空",
                        GovernanceResourceTypes.DATA_OBJECT,
                        longValue(snapshot.get("id")),
                        "$.fields"));
            }
            if ((field.getExampleMode() != null || field.getMockRuleId() != null) && !mockCatalog.validExample(field.getExampleMode(), field.getMockRuleId(), field.getVarType(), owner.getProjectId(), field.getExampleCaseBinding()))
                issues.add(GovernanceIssue.error("MOCK_RULE_INVALID", "请检查子字段示例的规则、用例路径与数据类型", "DATA_OBJECT", owner.getId(), "$.fields"));
            referenceValidator.validate(owner, field, referenceFields).forEach(issue ->
                    issues.add(GovernanceIssue.error(issue.getCode(), issue.getMessage(),
                            GovernanceResourceTypes.DATA_OBJECT, owner.getId(), issue.getPath())));
        }
        for (FieldDraft draft : fields) {
            RuleDataObjectField field = draft.field();
            Long parentId = field.getParentFieldId();
            if (parentId != null && !ids.contains(parentId)) {
                issues.add(GovernanceIssue.error(
                        "DATA_OBJECT_PARENT_FIELD_MISSING",
                        "数据对象字段引用的父字段不在当前聚合快照中",
                        GovernanceResourceTypes.DATA_OBJECT,
                        longValue(snapshot.get("id")),
                        "$.fields[*].parentFieldId"));
            }
        }
    }

    /**
     * 检查 API、数据库来源的 JSON、上游主键及必要查询 SQL。
     *
     * @param snapshot 本次操作的资源快照
     * @param owner 快照对应的数据对象
     * @param issues 接收校验问题的列表
     */
    private void validateObjectSource(Map<String, Object> snapshot,
                                      RuleDataObject owner,
                                      List<GovernanceIssue> issues) {
        String sourceType = owner.getSourceType() == null ? "" : owner.getSourceType().trim().toUpperCase();
        if (!"API".equals(sourceType) && !"DB".equals(sourceType)
                && !"DATABASE".equals(sourceType)) return;
        String content = owner.getSourceContent();
        Map<String, Object> config;
        try {
            config = JSON.parseObject(content,
                    new TypeReference<Map<String, Object>>() { });
        } catch (RuntimeException e) {
            issues.add(GovernanceIssue.error("DATA_OBJECT_SOURCE_INVALID",
                    "数据对象来源配置不是合法 JSON", GovernanceResourceTypes.DATA_OBJECT,
                    owner.getId(), "$.sourceContent"));
            return;
        }
        if (config == null) {
            issues.add(GovernanceIssue.error("DATA_OBJECT_SOURCE_REQUIRED",
                    "API 或数据库数据对象必须配置来源内容", GovernanceResourceTypes.DATA_OBJECT,
                    owner.getId(), "$.sourceContent"));
            return;
        }
        if ("API".equals(sourceType) && longValue(config.get("apiConfigId")) == null) {
            issues.add(GovernanceIssue.error("DATA_OBJECT_API_REQUIRED",
                    "API 数据对象必须选择 API 配置", GovernanceResourceTypes.DATA_OBJECT,
                    owner.getId(), "$.sourceContent.apiConfigId"));
        }
        if (("DB".equals(sourceType) || "DATABASE".equals(sourceType))
                && longValue(config.get(config.containsKey("dbDatasourceId") ? "dbDatasourceId" : "datasourceId")) == null) {
            issues.add(GovernanceIssue.error("DATA_OBJECT_DB_REQUIRED",
                    "数据库数据对象必须选择数据库源", GovernanceResourceTypes.DATA_OBJECT,
                    owner.getId(), "$.sourceContent.dbDatasourceId"));
        }
        if (("DB".equals(sourceType) || "DATABASE".equals(sourceType))
                && (config.get("sql") == null || String.valueOf(config.get("sql")).isBlank())) {
            issues.add(GovernanceIssue.error("DATA_OBJECT_SQL_REQUIRED",
                    "数据库数据对象必须填写查询 SQL", GovernanceResourceTypes.DATA_OBJECT,
                    owner.getId(), "$.sourceContent.sql"));
        }
    }

    /**
     * 将聚合快照的 fields 拆成字段与选项组合。
     *
     * @param snapshot 本次操作的资源快照
     * @return 按原顺序保留的字段草稿，缺少列表时为空
     */
    private List<FieldDraft> parseDrafts(Map<String, Object> snapshot) {
        Object raw = snapshot.get("fields");
        if (!(raw instanceof List<?> values)) {
            return List.of();
        }
        List<FieldDraft> drafts = new ArrayList<>();
        for (Object value : values) {
            Map<String, Object> map = CanonicalJson.readMap(
                    CanonicalJson.write(value));
            RuleDataObjectField field = JSON.parseObject(
                    CanonicalJson.write(map),
                    RuleDataObjectField.class);
            List<RuleDataObjectFieldOption> options = JSON.parseArray(
                    JSON.toJSONString(map.get("options")),
                    RuleDataObjectFieldOption.class);
            drafts.add(new FieldDraft(field,
                    options == null ? List.of() : options));
        }
        return drafts;
    }

    /**
     * 删除字段旧选项后按提交次序重建，复用历史版本时检查 ID 是否被占用。
     *
     * @param fieldId 业务字段主键
     * @param options 目标字段的有序选项
     * @param reuse 是否保留历史版本中的主键
     */
    private void replaceOptions(
            Long fieldId, List<RuleDataObjectFieldOption> options, boolean reuse) {
        optionMapper.delete(new LambdaQueryWrapper<
                        RuleDataObjectFieldOption>()
                .eq(RuleDataObjectFieldOption::getFieldId, fieldId));
        for (int index = 0; index < options.size(); index++) {
            RuleDataObjectFieldOption option = options.get(index);
            if (reuse && option.getId() != null && optionMapper.selectById(option.getId()) != null)
                throw new IllegalArgumentException("历史选项 ID 已被其他字段占用，不能复用原版本");
            if (!reuse) option.setId(null);
            option.setFieldId(fieldId);
            option.setSortOrder(index);
            optionMapper.insert(option);
        }
    }

    /**
     * 按十进制精确读取快照主键，控制台使用字符串传输大整数。
     *
     * @param value 待检查的字段值
     * @return 长整数值，非数值输入返回 null
     */
    private Long longValue(Object value) {
        if (!(value instanceof Number || value instanceof String)) return null;
        String id = value.toString();
        if (!id.matches("0|[1-9][0-9]{0,18}")) return null;
        try {
            return Long.valueOf(id);
        } catch (NumberFormatException invalid) {
            return null;
        }
    }

    /**
     * 读取对象作用域等可选文本。
     *
     * @param value 待检查的字段值
     * @return 原值的文本表示，空引用仍为 null
     */
    private String stringValue(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    /**
     * 将一个字段和它的选项合并处理，便于字段落库取得主键后再保存选项。
     *
     * @param field 字段配置及其父字段标识
     * @param options 与此字段关联的候选值列表
     */
    private record FieldDraft(
            RuleDataObjectField field,
            List<RuleDataObjectFieldOption> options) {
    }
}
