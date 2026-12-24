package com.hengshucredit.rule.server.governance;

import com.hengshucredit.rule.server.service.ReservedContentCode;

import static com.hengshucredit.rule.server.governance.SnapshotValues.longValue;
import static com.hengshucredit.rule.server.governance.SnapshotValues.integerValue;
import static com.hengshucredit.rule.server.governance.SnapshotValues.stringValue;
import static com.hengshucredit.rule.server.governance.SnapshotValues.hasText;
import static com.hengshucredit.rule.server.governance.SnapshotValues.upper;
import static com.hengshucredit.rule.server.governance.SnapshotValues.defaultLong;
import static com.hengshucredit.rule.server.governance.SnapshotValues.defaultInteger;
import static com.hengshucredit.rule.server.governance.SnapshotValues.putLong;

import com.alibaba.fastjson.JSON;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.hengshucredit.rule.model.entity.RuleDefinitionInputField;
import com.hengshucredit.rule.model.entity.RuleFieldValidation;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.mapper.RuleDefinitionInputFieldMapper;
import com.hengshucredit.rule.server.mapper.RuleFieldValidationMapper;
import com.hengshucredit.rule.server.mapper.RuleProjectMapper;
import com.hengshucredit.rule.server.service.BuiltinFieldValidationCatalog;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 字段校验规则治理适配器，保护系统内置规则和稳定身份，删除或停用前核实下游引用。
 */
public class FieldValidationGovernedResourceAdapter
        implements GovernedResourceAdapter {

    private static final Set<String> VALIDATION_TYPES = Set.of(
            "REQUIRED", "REGEX", "MIN_VALUE", "MAX_VALUE",
            "MIN_LENGTH", "MAX_LENGTH", "IN", "NOT_IN");

    private final RuleFieldValidationMapper validationMapper;
    private final RuleProjectMapper projectMapper;
    private final RuleDefinitionInputFieldMapper inputFieldMapper;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.hengshucredit.rule.server.service.FieldValidationReferenceScanner referenceScanner;

    /**
     * 装配字段校验规则读写和下游引用检查能力。
     *
     * @param validationMapper 字段校验规则读写接口
     * @param projectMapper 项目归属查询接口
     * @param inputFieldMapper 规则输入字段查询接口
     */
    public FieldValidationGovernedResourceAdapter(
            RuleFieldValidationMapper validationMapper,
            RuleProjectMapper projectMapper,
            RuleDefinitionInputFieldMapper inputFieldMapper) {
        this.validationMapper = validationMapper;
        this.projectMapper = projectMapper;
        this.inputFieldMapper = inputFieldMapper;
    }

    /**
     * 标识字段校验规则的统一审批类型。
     *
     * @return 字段校验类型码 FIELD_VALIDATION
     */
    @Override
    public String resourceType() {
        return GovernanceResourceTypes.FIELD_VALIDATION;
    }

    /**
     * 按主键读取已保存的字段校验规则并封装生效快照。
     *
     * @param resourceId 业务资源主键
     * @return 供审批比对和应用的配置快照
     */
    @Override
    public ResourceSnapshot loadEffective(Long resourceId) {
        RuleFieldValidation rule = validationMapper.selectById(resourceId);
        if (rule == null) {
            throw new IllegalArgumentException(
                    "字段校验规则不存在: " + resourceId);
        }
        return normalizeDraft(new ResourceSnapshot(
                CanonicalJson.write(rule), effectiveStatus(rule.getStatus()),
                null, null));
    }

    /**
     * 只保留可治理的规则字段并整理校验类型、归属与状态。
     *
     * @param draft 待处理的资源草稿快照
     * @return 供审批比对和应用的配置快照
     */
    @Override
    public ResourceSnapshot normalizeDraft(ResourceSnapshot draft) {
        Map<String, Object> source = CanonicalJson.readMap(
                draft == null ? null : draft.snapshotJson());
        Map<String, Object> value = new LinkedHashMap<>();
        putLong(value, "id", source.get("id"));
        String scope = upper(source.get("scope"), "PROJECT");
        value.put("projectId", "GLOBAL".equals(scope)
                ? 0L : defaultLong(source.get("projectId"), 0L));
        value.put("scope", scope);
        put(value, "validationCode", source.get("validationCode"));
        put(value, "validationName", source.get("validationName"));
        value.put("validationType",
                upper(source.get("validationType"), ""));
        put(value, "validationValue", source.get("validationValue"));
        put(value, "errorMessage", source.get("errorMessage"));
        put(value, "description", source.get("description"));
        value.put("status", defaultInteger(source.get("status"), 1));
        String status = draft == null || draft.effectiveStatus() == null
                ? effectiveStatus(defaultInteger(source.get("status"), 1))
                : draft.effectiveStatus();
        return new ResourceSnapshot(CanonicalJson.write(value), status,
                null, null);
    }

    /**
     * 默认按更新操作校验字段校验规则。
     *
     * @param draft 待处理的资源草稿快照
     * @return 预检问题列表，通过时为空
     */
    @Override
    public List<GovernanceIssue> validate(ResourceSnapshot draft) {
        return validate(draft, "UPDATE");
    }

    /**
     * 预检校验参数、内置保留编码、身份和状态变更，停用或删除时核对实际引用。
     *
     * @param draft 待处理的资源草稿快照
     * @param action 本次申请的生命周期动作
     * @return 预检问题列表，通过时为空
     */
    @Override
    public List<GovernanceIssue> validate(ResourceSnapshot draft,
                                          String action) {
        Map<String, Object> value = CanonicalJson.readMap(
                draft.snapshotJson());
        Long id = longValue(value.get("id"));
        Long projectId = longValue(value.get("projectId"));
        String scope = stringValue(value.get("scope"));
        String code = stringValue(value.get("validationCode"));
        String name = stringValue(value.get("validationName"));
        String type = stringValue(value.get("validationType"));
        String validationValue = stringValue(value.get("validationValue"));
        String errorMessage = stringValue(value.get("errorMessage"));
        Integer status = integerValue(value.get("status"));
        String normalizedAction = upper(action, "UPDATE");
        List<GovernanceIssue> issues = new ArrayList<>();

        required(issues, code, "FIELD_VALIDATION_CODE_REQUIRED",
                "校验编码不能为空", id, "$.validationCode");
        required(issues, name, "FIELD_VALIDATION_NAME_REQUIRED",
                "校验名称不能为空", id, "$.validationName");
        required(issues, errorMessage,
                "FIELD_VALIDATION_MESSAGE_REQUIRED",
                "失败提示不能为空", id, "$.errorMessage");
        if (!VALIDATION_TYPES.contains(type)) {
            issues.add(error("FIELD_VALIDATION_TYPE_INVALID",
                    "校验类型不受支持", id, "$.validationType"));
        } else if (!validValue(type, validationValue)) {
            issues.add(error("FIELD_VALIDATION_VALUE_INVALID",
                    "校验值与当前校验类型不匹配", id,
                    "$.validationValue"));
        }
        if (!"GLOBAL".equals(scope) && !"PROJECT".equals(scope)) {
            issues.add(error("FIELD_VALIDATION_SCOPE_INVALID",
                    "作用范围只能是全局或项目", id, "$.scope"));
        }
        if (status == null || (status != 0 && status != 1)) {
            issues.add(error("FIELD_VALIDATION_STATUS_INVALID",
                    "字段校验状态只能是启用或停用", id, "$.status"));
        }
        if ("PROJECT".equals(scope)) {
            if (projectId == null || projectId <= 0) {
                issues.add(error("FIELD_VALIDATION_PROJECT_REQUIRED",
                        "项目级字段校验必须选择所属项目", id,
                        "$.projectId"));
            } else if (projectMapper.selectById(projectId) == null) {
                issues.add(error("FIELD_VALIDATION_PROJECT_NOT_FOUND",
                        "所属项目不存在", id, "$.projectId"));
            }
        }

        RuleFieldValidation current = id == null
                ? null : validationMapper.selectById(id);
        if (id != null && current == null) {
            issues.add(error("FIELD_VALIDATION_NOT_FOUND",
                    "字段校验规则已不存在，请刷新后重试", id, "$"));
        } else if (current != null) {
            if (BuiltinFieldValidationCatalog.isBuiltin(current)) {
                issues.add(error("FIELD_VALIDATION_BUILTIN_IMMUTABLE",
                        "系统内置校验规则不可变更", id, "$"));
            } else if (!Objects.equals(current.getProjectId(), projectId)
                    || !Objects.equals(current.getScope(), scope)
                    || !ReservedContentCode.sameOrRepaired(current.getValidationCode(), code)) {
                issues.add(error("FIELD_VALIDATION_IDENTITY_CHANGED",
                        "校验编码和作用范围创建后不可修改", id, "$"));
            }
            if ("UPDATE".equals(normalizedAction)
                    && !Objects.equals(current.getStatus(), status)) {
                issues.add(error(
                        "FIELD_VALIDATION_STATUS_ACTION_REQUIRED",
                        "启用或停用字段校验请使用对应生命周期动作",
                        id, "$.status"));
            }
        } else if (BuiltinFieldValidationCatalog.isReservedCode(code)) {
            issues.add(error("FIELD_VALIDATION_CODE_RESERVED",
                    "校验编码为系统内置规则保留", id,
                    "$.validationCode"));
        }

        if (hasText(code) && ("GLOBAL".equals(scope)
                || "PROJECT".equals(scope))) {
            LambdaQueryWrapper<RuleFieldValidation> query =
                    new LambdaQueryWrapper<RuleFieldValidation>()
                            .eq(RuleFieldValidation::getScope, scope)
                            .eq(RuleFieldValidation::getProjectId,
                                    "GLOBAL".equals(scope) ? 0L : projectId)
                            .eq(RuleFieldValidation::getValidationCode, code)
                            .ne(RuleFieldValidation::getStatus, -1);
            if (id != null) query.ne(RuleFieldValidation::getId, id);
            Long count = validationMapper.selectCount(query);
            if (count != null && count > 0) {
                issues.add(error("FIELD_VALIDATION_CODE_DUPLICATE",
                        "同一作用范围内校验编码已存在", id,
                        "$.validationCode"));
            }
        }

        if (id != null && ("DISABLE".equals(normalizedAction)
                || "DELETE".equals(normalizedAction)) && referenced(id)) {
            issues.add(error("FIELD_VALIDATION_IN_USE",
                    "字段校验规则已被规则、实验或外数 API 引用，不能停用或删除",
                    id, "$"));
        }
        return issues;
    }

    /**
     * 仅为项目范围的校验规则登记所属项目依赖。
     *
     * @param draft 待处理的资源草稿快照
     * @return 带引用路径和目标主键的依赖列表
     */
    @Override
    public List<ResourceDependencyRef> collectDependencies(
            ResourceSnapshot draft) {
        Map<String, Object> value = CanonicalJson.readMap(
                draft.snapshotJson());
        Long projectId = longValue(value.get("projectId"));
        if (!"PROJECT".equals(value.get("scope"))
                || projectId == null || projectId <= 0) {
            return List.of();
        }
        return List.of(new ResourceDependencyRef(
                GovernanceResourceTypes.PROJECT, projectId,
                GovernanceResourceTypes.PROJECT, "$.projectId",
                "BELONGS_TO", true));
    }

    /**
     * 比较字段校验配置的版本变化。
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
     * 判断校验规则是否可保留未启用的工作区记录。
     *
     * @return 支持草稿工作区
     */
    @Override
    public boolean supportsDraftWorkspace() { return true; }

    /**
     * 删除前再次核对引用，根据生命周期动作插入或更新校验规则的业务状态。
     *
     * @param context 审批动作、目标版本和待应用快照
     * @return 实际写入的主键、版本及生效状态
     */
    @Override
    public AppliedResource apply(ApprovalApplyContext context) {
        RuleFieldValidation rule = JSON.parseObject(
                context.snapshot().snapshotJson(),
                RuleFieldValidation.class);
        String action = upper(context.action(), "UPDATE");
        if (("DELETE".equals(action) || "DRAFT_DELETE".equals(action)) && context.resourceId() != null && referenced(context.resourceId())) {
            throw new IllegalArgumentException("字段校验规则仍被规则、实验或外数 API 引用，请先删除下游配置");
        }
        String status = switch (action) {
            case "DRAFT_CREATE", "DRAFT_UPDATE" -> "DRAFT";
            case "CREATE", "ENABLE", "RESTORE" -> "ACTIVE";
            case "DISABLE" -> "DISABLED";
            case "DELETE", "DRAFT_DELETE" -> "DELETED";
            default -> effectiveStatus(rule.getStatus());
        };
        rule.setStatus("ACTIVE".equals(status) ? 1
                : "DELETED".equals(status) ? -1 : 0);
        if (context.insertRoot()) {
            rule.setId(null);
            if (validationMapper.insert(rule) != 1
                    || rule.getId() == null) {
                throw new IllegalStateException("字段校验规则创建失败");
            }
        } else {
            if (context.resourceId() == null) {
                throw new IllegalArgumentException(
                        "非创建操作必须指定字段校验规则 ID");
            }
            rule.setId(context.resourceId());
            if (validationMapper.updateById(rule) != 1) {
                throw new IllegalStateException(
                        "字段校验规则不存在或已被并发修改");
            }
        }
        return new AppliedResource(rule.getId(), context.nextVersionNo(),
                status, null);
    }

    /**
     * 查找仍在使用校验规则的配置，缺少统一扫描器时检查规则输入字段。
     *
     * @param id 校验规则主键
     * @return 发现下游引用时为 true
     */
    private boolean referenced(Long id) {
        if (referenceScanner != null) return referenceScanner.referenced(id);
        List<RuleDefinitionInputField> fields = inputFieldMapper.selectList(
                new LambdaQueryWrapper<RuleDefinitionInputField>()
                        .inSql(RuleDefinitionInputField::getDefinitionId,
                                "SELECT id FROM rule_definition WHERE status <> -1")
                        .isNotNull(RuleDefinitionInputField
                                ::getValidationRuleIds));
        for (RuleDefinitionInputField field : fields == null
                ? List.<RuleDefinitionInputField>of() : fields) {
            if (!hasText(field.getValidationRuleIds())) continue;
            try {
                List<Long> ids = com.hengshucredit.rule.server.service.ValidationBindings.ids(field.getValidationRuleIds());
                if (ids != null && ids.contains(id)) return true;
            } catch (RuntimeException invalidLegacyValue) {
                throw new IllegalArgumentException(
                        "规则输入字段包含无效的校验规则引用", invalidLegacyValue);
            }
        }
        return false;
    }

    /**
     * 根据校验类型检查正则、数值、长度或枚举内容，必填检查无需附加值。
     *
     * @param type 校验类别
     * @param value 校验值文本
     * @return 配置符合该类型约束时为 true
     */
    private boolean validValue(String type, String value) {
        if ("REQUIRED".equals(type)) return true;
        if (!hasText(value)) return false;
        try {
            String trimmed = value.trim();
            if ("REGEX".equals(type)) Pattern.compile(value);
            if ("MIN_VALUE".equals(type) || "MAX_VALUE".equals(type)) {
                new BigDecimal(trimmed);
            }
            if ("MIN_LENGTH".equals(type) || "MAX_LENGTH".equals(type)) {
                if (Integer.parseInt(trimmed) < 0) return false;
            }
            if ("IN".equals(type) || "NOT_IN".equals(type)) {
                List<?> values = trimmed.startsWith("[")
                        ? JSON.parseArray(trimmed)
                        : List.of(trimmed.split(","));
                return values.stream().anyMatch(item -> item != null
                        && !String.valueOf(item).trim().isEmpty());
            }
            return true;
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    /**
     * 必填文本为空时将带字段路径的错误追加到预检结果。
     *
     * @param issues 接收校验问题的列表
     * @param value 待检查的字段值
     * @param code 问题编码
     * @param message 问题说明
     * @param resourceId 业务资源主键
     * @param path 配置字段路径
     */
    private void required(List<GovernanceIssue> issues, String value,
                          String code, String message, Long resourceId,
                          String path) {
        if (!hasText(value)) {
            issues.add(error(code, message, resourceId, path));
        }
    }

    /**
     * 将校验失败关联到当前适配器所管理的资源和字段。
     *
     * @param code 问题编码
     * @param message 问题说明
     * @param resourceId 业务资源主键
     * @param path 配置字段路径
     * @return 包含资源及字段位置的校验问题
     */
    private GovernanceIssue error(String code, String message,
                                  Long resourceId, String path) {
        return GovernanceIssue.error(code, message, resourceType(),
                resourceId, path);
    }

    /**
     * 将业务表状态转换为统一治理状态。
     *
     * @param status 业务表状态值
     * @return -1 对应已删除，0 对应停用，其他值对应生效
     */
    private String effectiveStatus(Integer status) {
        if (Integer.valueOf(-1).equals(status)) return "DELETED";
        return Integer.valueOf(0).equals(status)
                ? "DISABLED" : "ACTIVE";
    }

    /**
     * 将非空引用的业务值按原字段名写入配置。
     *
     * @param target 待构建的校验快照
     * @param key 配置字段名
     * @param value 原始字段值
     */
    private void put(Map<String, Object> target, String key, Object value) {
        if (value != null) target.put(key, value);
    }








}
