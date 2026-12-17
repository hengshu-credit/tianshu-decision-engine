package com.hengshucredit.rule.server.governance;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.hengshucredit.rule.model.entity.RuleDefinition;
import com.hengshucredit.rule.model.entity.RuleDefinitionRef;
import com.hengshucredit.rule.model.entity.RuleProject;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.mapper.RuleDefinitionMapper;
import com.hengshucredit.rule.server.mapper.RuleDefinitionRefMapper;
import com.hengshucredit.rule.server.mapper.RuleProjectMapper;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * 以规则定义 ID 和项目 ID 管理全局规则的项目绑定，审批时仅新增或移除关联记录。
 */
public class RuleProjectBindingGovernedResourceAdapter
        implements GovernedResourceAdapter {

    private final RuleDefinitionRefMapper refMapper;
    private final RuleDefinitionMapper definitionMapper;
    private final RuleProjectMapper projectMapper;

    /**
     * 绑定规则定义、项目及二者关联记录的读写能力。
     *
     * @param refMapper 项目规则绑定读写接口
     * @param definitionMapper 规则定义读写接口
     * @param projectMapper 项目归属查询接口
     */
    public RuleProjectBindingGovernedResourceAdapter(
            RuleDefinitionRefMapper refMapper,
            RuleDefinitionMapper definitionMapper,
            RuleProjectMapper projectMapper) {
        this.refMapper = refMapper;
        this.definitionMapper = definitionMapper;
        this.projectMapper = projectMapper;
    }

    /**
     * 声明项目与全局规则关联的审批类型。
     *
     * @return 项目规则绑定类型码
     */
    @Override
    public String resourceType() {
        return GovernanceResourceTypes.RULE_PROJECT_BINDING;
    }

    /**
     * 使用绑定记录主键读取现有关联。
     *
     * @param resourceId 规则与项目的关联主键
     * @return 带项目和规则展示名称的绑定快照
     */
    @Override
    public ResourceSnapshot loadEffective(Long resourceId) {
        RuleDefinitionRef ref = refMapper.selectById(resourceId);
        if (ref == null) {
            throw new IllegalArgumentException(
                    "项目规则关联不存在: " + resourceId);
        }
        return snapshot(ref, "ACTIVE");
    }

    /**
     * 只接受绑定、规则和项目主键，展示名称从服务端重新查询。
     *
     * @param draft 待处理的资源草稿快照
     * @return 供审批比对和应用的配置快照
     */
    @Override
    public ResourceSnapshot normalizeDraft(ResourceSnapshot draft) {
        Map<String, Object> source = CanonicalJson.readMap(
                draft == null ? null : draft.snapshotJson());
        Map<String, Object> normalized = new LinkedHashMap<>();
        putId(normalized, "id", source.get("id"));
        putId(normalized, "definitionId", source.get("definitionId"));
        putId(normalized, "projectId", source.get("projectId"));
        putDisplaySummaries(normalized);
        return new ResourceSnapshot(
                CanonicalJson.write(normalized),
                draft.effectiveStatus() == null
                        ? "ACTIVE" : draft.effectiveStatus(),
                null, null);
    }

    /**
     * 核对规则是否全局可用、项目是否存在、原绑定是否改变以及新建是否重复。
     *
     * @param draft 待处理的资源草稿快照
     * @return 预检问题列表，通过时为空
     */
    @Override
    public List<GovernanceIssue> validate(ResourceSnapshot draft) {
        Map<String, Object> value =
                CanonicalJson.readMap(draft.snapshotJson());
        Long bindingId = longValue(value.get("id"));
        Long definitionId = longValue(value.get("definitionId"));
        Long projectId = longValue(value.get("projectId"));
        List<GovernanceIssue> issues = new ArrayList<>();
        if (positive(bindingId)) {
            RuleDefinitionRef current = refMapper.selectById(bindingId);
            if (current == null) {
                issues.add(error(
                        "RULE_PROJECT_BINDING_NOT_FOUND",
                        "项目规则关联已不存在", bindingId, "$"));
            } else if (!Objects.equals(
                    definitionId, current.getDefinitionId())
                    || !Objects.equals(
                    projectId, current.getProjectId())) {
                issues.add(error(
                        "RULE_PROJECT_BINDING_CHANGED",
                        "项目规则关联已发生变化，请刷新后重试",
                        bindingId, "$"));
            }
        }
        if (!positive(definitionId)) {
            issues.add(error(
                    "RULE_PROJECT_BINDING_DEFINITION_REQUIRED",
                    "全局规则 ID 不能为空", bindingId,
                    "$.definitionId"));
        } else {
            RuleDefinition definition =
                    definitionMapper.selectById(definitionId);
            if (definition == null) {
                issues.add(error(
                        "RULE_PROJECT_BINDING_RULE_NOT_FOUND",
                        "全局规则不存在", bindingId,
                        "$.definitionId"));
            } else if (!"GLOBAL".equalsIgnoreCase(
                    definition.getScope())) {
                issues.add(error(
                        "RULE_PROJECT_BINDING_RULE_NOT_GLOBAL",
                        "只能将全局规则加入项目", bindingId,
                        "$.definitionId"));
            }
        }
        if (!positive(projectId)) {
            issues.add(error(
                    "RULE_PROJECT_BINDING_PROJECT_REQUIRED",
                    "项目 ID 不能为空", bindingId,
                    "$.projectId"));
        } else if (projectMapper.selectById(projectId) == null) {
            issues.add(error(
                    "RULE_PROJECT_BINDING_PROJECT_NOT_FOUND",
                    "项目不存在", bindingId, "$.projectId"));
        }
        if (bindingId == null && positive(definitionId)
                && positive(projectId)) {
            Long count = refMapper.selectCount(
                    new LambdaQueryWrapper<RuleDefinitionRef>()
                            .eq(RuleDefinitionRef::getDefinitionId,
                                    definitionId)
                            .eq(RuleDefinitionRef::getProjectId,
                                    projectId));
            if (count != null && count > 0) {
                issues.add(error(
                        "RULE_PROJECT_BINDING_DUPLICATE",
                        "该全局规则已加入当前项目", null, "$"));
            }
        }
        return issues;
    }

    /**
     * 分别登记被引用的全局规则及所属项目。
     *
     * @param draft 待处理的资源草稿快照
     * @return 带引用路径和目标主键的依赖列表
     */
    @Override
    public List<ResourceDependencyRef> collectDependencies(
            ResourceSnapshot draft) {
        Map<String, Object> value =
                CanonicalJson.readMap(draft.snapshotJson());
        List<ResourceDependencyRef> dependencies = new ArrayList<>();
        Long definitionId = longValue(value.get("definitionId"));
        if (positive(definitionId)) {
            dependencies.add(new ResourceDependencyRef(
                    GovernanceResourceTypes.RULE, definitionId,
                    GovernanceResourceTypes.RULE,
                    "$.definitionId", "REFERENCES", true));
        }
        Long projectId = longValue(value.get("projectId"));
        if (positive(projectId)) {
            dependencies.add(new ResourceDependencyRef(
                    GovernanceResourceTypes.PROJECT, projectId,
                    GovernanceResourceTypes.PROJECT,
                    "$.projectId", "BELONGS_TO", true));
        }
        return dependencies;
    }

    /**
     * 比较两个项目规则绑定快照的身份和展示信息。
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
     * 仅新增或删除关联记录，保留被绑定的规则定义和项目本身。
     *
     * @param context 审批动作、目标版本和待应用快照
     * @return 实际写入的主键、版本及生效状态
     */
    @Override
    public AppliedResource apply(ApprovalApplyContext context) {
        String action = context.action() == null
                ? "" : context.action().toUpperCase(Locale.ROOT);
        if ("CREATE".equals(action)) {
            Map<String, Object> value = CanonicalJson.readMap(
                    context.snapshot().snapshotJson());
            RuleDefinitionRef ref = new RuleDefinitionRef();
            ref.setDefinitionId(longValue(value.get("definitionId")));
            ref.setProjectId(longValue(value.get("projectId")));
            ref.setCreateTime(LocalDateTime.now());
            if (refMapper.insert(ref) != 1 || ref.getId() == null) {
                throw new IllegalStateException("项目规则关联创建失败");
            }
            return new AppliedResource(ref.getId(),
                    context.nextVersionNo(), "ACTIVE", null);
        }
        if ("DELETE".equals(action)) {
            if (!positive(context.resourceId())) {
                throw new IllegalArgumentException(
                        "移出项目必须指定关联 ID");
            }
            if (refMapper.deleteById(context.resourceId()) != 1) {
                throw new IllegalStateException(
                        "项目规则关联不存在或已被移除");
            }
            return new AppliedResource(context.resourceId(),
                    context.nextVersionNo(), "DELETED", null);
        }
        throw new IllegalArgumentException(
                "项目规则关联不支持动作: " + context.action());
    }

    /**
     * 通过实际绑定记录生成审批快照并补齐两端展示名。
     *
     * @param ref 已保存的规则项目关联
     * @param effectiveStatus 资源生效状态
     * @return 供审批比对和应用的配置快照
     */
    private ResourceSnapshot snapshot(RuleDefinitionRef ref,
                                      String effectiveStatus) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("id", ref.getId());
        value.put("definitionId", ref.getDefinitionId());
        value.put("projectId", ref.getProjectId());
        putDisplaySummaries(value);
        return new ResourceSnapshot(CanonicalJson.write(value),
                effectiveStatus, null, null);
    }

    /**
     * 将关联校验错误定位到规则或项目主键字段。
     *
     * @param code 问题编码
     * @param message 问题说明
     * @param resourceId 业务资源主键
     * @param referencePath 引用在源配置中的字段路径
     * @return 包含资源及字段位置的校验问题
     */
    private GovernanceIssue error(String code, String message,
                                  Long resourceId,
                                  String referencePath) {
        return GovernanceIssue.error(code, message,
                GovernanceResourceTypes.RULE_PROJECT_BINDING,
                resourceId, referencePath);
    }

    /**
     * 将能解析的关联主键写入快照，跳过缺失或无效值。
     *
     * @param value 接收主键的配置映射
     * @param key 配置字段名
     * @param rawValue 待解析的原始标识
     */
    private void putId(Map<String, Object> value,
                       String key, Object rawValue) {
        Long id = longValue(rawValue);
        if (id != null) {
            value.put(key, id);
        }
    }

    /**
     * 按规则和项目主键分别查询名称，原地补充展示信息。
     *
     * @param value 包含关联主键的配置映射
     */
    private void putDisplaySummaries(Map<String, Object> value) {
        Long definitionId = longValue(value.get("definitionId"));
        if (positive(definitionId)) {
            RuleDefinition definition =
                    definitionMapper.selectById(definitionId);
            if (definition != null && definition.getRuleName() != null
                    && !definition.getRuleName().isBlank()) {
                value.put("ruleName", definition.getRuleName());
            }
        }
        Long projectId = longValue(value.get("projectId"));
        if (positive(projectId)) {
            RuleProject project = projectMapper.selectById(projectId);
            if (project != null && project.getProjectName() != null
                    && !project.getProjectName().isBlank()) {
                value.put("projectName", project.getProjectName());
            }
        }
    }

    /**
     * 判断关联身份能否用于后续查询。
     *
     * @param value 待检查的字段值
     * @return 提供了正数主键时为 true
     */
    private boolean positive(Long value) {
        return value != null && value > 0;
    }

    /**
     * 从绑定配置解析主键，兼容数字与数字文本。
     *
     * @param value 待检查的字段值
     * @return 长整数，缺失或非法时为 null
     */
    private Long longValue(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value == null || String.valueOf(value).isBlank()) {
            return null;
        }
        try {
            return Long.valueOf(String.valueOf(value));
        } catch (NumberFormatException invalid) {
            return null;
        }
    }
}
