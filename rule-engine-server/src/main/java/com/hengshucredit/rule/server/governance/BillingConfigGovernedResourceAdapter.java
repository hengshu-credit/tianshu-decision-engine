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
import com.hengshucredit.rule.model.entity.RuleBillingConfig;
import com.hengshucredit.rule.model.entity.RuleDbDatasource;
import com.hengshucredit.rule.model.entity.RuleDefinition;
import com.hengshucredit.rule.model.entity.RuleDefinitionRef;
import com.hengshucredit.rule.model.entity.RuleExternalApiConfig;
import com.hengshucredit.rule.model.entity.RuleExternalDatasource;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.mapper.RuleBillingConfigMapper;
import com.hengshucredit.rule.server.mapper.RuleDbDatasourceMapper;
import com.hengshucredit.rule.server.mapper.RuleDefinitionMapper;
import com.hengshucredit.rule.server.mapper.RuleDefinitionRefMapper;
import com.hengshucredit.rule.server.mapper.RuleExternalApiConfigMapper;
import com.hengshucredit.rule.server.mapper.RuleExternalDatasourceMapper;
import com.hengshucredit.rule.server.mapper.RuleProjectMapper;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 计费配置的审批适配器，按资源类别核对计费对象所属范围，并负责配置、单价和启停状态的落库。
 */
public class BillingConfigGovernedResourceAdapter
        implements GovernedResourceAdapter {

    private static final Set<String> BILLING_TARGETS = Set.of(
            "ENGINE", "API", "DB");
    private static final Set<String> CHARGE_TYPES = Set.of(
            "COUNT", "SUCCESS", "DURATION", "FIXED");

    private final RuleBillingConfigMapper billingMapper;
    private final RuleProjectMapper projectMapper;
    private final RuleDefinitionMapper definitionMapper;
    private final RuleDefinitionRefMapper definitionRefMapper;
    private final RuleExternalApiConfigMapper apiMapper;
    private final RuleExternalDatasourceMapper externalDatasourceMapper;
    private final RuleDbDatasourceMapper dbMapper;

    /**
     * 为计费配置绑定读写接口，并提供跨规则、外数与数据库的归属校验。
     *
     * @param billingMapper 计费配置读写接口
     * @param projectMapper 项目归属查询接口
     * @param definitionMapper 规则定义读写接口
     * @param definitionRefMapper 全局规则与项目绑定查询
     * @param apiMapper 外数接口查询
     * @param externalDatasourceMapper 外数数据源查询
     * @param dbMapper 数据库数据源查询
     */
    public BillingConfigGovernedResourceAdapter(
            RuleBillingConfigMapper billingMapper,
            RuleProjectMapper projectMapper,
            RuleDefinitionMapper definitionMapper,
            RuleDefinitionRefMapper definitionRefMapper,
            RuleExternalApiConfigMapper apiMapper,
            RuleExternalDatasourceMapper externalDatasourceMapper,
            RuleDbDatasourceMapper dbMapper) {
        this.billingMapper = billingMapper;
        this.projectMapper = projectMapper;
        this.definitionMapper = definitionMapper;
        this.definitionRefMapper = definitionRefMapper;
        this.apiMapper = apiMapper;
        this.externalDatasourceMapper = externalDatasourceMapper;
        this.dbMapper = dbMapper;
    }

    /**
     * 标识计费配置的治理类型。
     *
     * @return 计费配置类型码 BILLING_CONFIG
     */
    @Override
    public String resourceType() {
        return GovernanceResourceTypes.BILLING_CONFIG;
    }

    /**
     * 按主键读取计费配置并将业务状态转换成审批快照。
     *
     * @param resourceId 业务资源主键
     * @return 供审批比对和应用的配置快照
     */
    @Override
    public ResourceSnapshot loadEffective(Long resourceId) {
        RuleBillingConfig config = billingMapper.selectById(resourceId);
        if (config == null) {
            throw new IllegalArgumentException(
                    "计费配置不存在: " + resourceId);
        }
        return normalizeDraft(new ResourceSnapshot(
                CanonicalJson.write(config),
                effectiveStatus(config.getStatus()), null, null));
    }

    /**
     * 保留计费业务字段，统一全局项目 ID、计价类型、币种和初始状态。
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
        put(value, "billingCode", source.get("billingCode"));
        put(value, "billingName", source.get("billingName"));
        put(value, "billEmail", stringValue(source.get("billEmail")));
        String company = stringValue(source.get("billCompanyName"));
        if (company != null && !company.isBlank()) value.put("billCompanyName", company.strip());
        value.put("billingTarget",
                upper(source.get("billingTarget"), "ENGINE"));
        putLong(value, "targetRefId", source.get("targetRefId"));
        value.put("chargeType",
                upper(source.get("chargeType"), "COUNT"));
        value.put("unitPrice", decimalValue(
                source.get("unitPrice"), BigDecimal.ZERO));
        value.put("currency", defaultString(
                source.get("currency"), "CNY"));
        put(value, "effectiveTime", source.get("effectiveTime"));
        put(value, "expireTime", source.get("expireTime"));
        put(value, "description", source.get("description"));
        value.put("status", defaultInteger(source.get("status"), 1));
        String status = draft == null || draft.effectiveStatus() == null
                ? effectiveStatus(defaultInteger(source.get("status"), 1))
                : draft.effectiveStatus();
        return new ResourceSnapshot(CanonicalJson.write(value), status,
                null, null);
    }

    /**
     * 未指定动作时按更新规则预检计费配置。
     *
     * @param draft 待处理的资源草稿快照
     * @return 预检问题列表，通过时为空
     */
    @Override
    public List<GovernanceIssue> validate(ResourceSnapshot draft) {
        return validate(draft, "UPDATE");
    }

    /**
     * 检查价格、收件信息、时段、目标可见性和编码唯一性，普通更新不得改变归属或启停状态。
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
        String code = stringValue(value.get("billingCode"));
        String name = stringValue(value.get("billingName"));
        String target = stringValue(value.get("billingTarget"));
        Long targetRefId = longValue(value.get("targetRefId"));
        String chargeType = stringValue(value.get("chargeType"));
        BigDecimal unitPrice = decimalValue(value.get("unitPrice"), null);
        String currency = stringValue(value.get("currency"));
        Integer status = integerValue(value.get("status"));
        String normalizedAction = upper(action, "UPDATE");
        List<GovernanceIssue> issues = new ArrayList<>();

        required(issues, code, "BILLING_CODE_REQUIRED",
                "计费编码不能为空", id, "$.billingCode");
        required(issues, name, "BILLING_NAME_REQUIRED",
                "计费名称不能为空", id, "$.billingName");
        required(issues, currency, "BILLING_CURRENCY_REQUIRED",
                "币种不能为空", id, "$.currency");
        if (!"GLOBAL".equals(scope) && !"PROJECT".equals(scope)) {
            issues.add(error("BILLING_SCOPE_INVALID",
                    "作用范围只能是全局或项目", id, "$.scope"));
        }
        if ("PROJECT".equals(scope)) {
            if (projectId == null || projectId <= 0) {
                issues.add(error("BILLING_PROJECT_REQUIRED",
                        "项目级计费配置必须选择所属项目", id,
                        "$.projectId"));
            } else if (projectMapper.selectById(projectId) == null) {
                issues.add(error("BILLING_PROJECT_NOT_FOUND",
                        "所属项目不存在", id, "$.projectId"));
            }
        }
        if (!BILLING_TARGETS.contains(target)) {
            issues.add(error("BILLING_TARGET_INVALID",
                    "计费对象类型不受支持", id, "$.billingTarget"));
        }
        if (!CHARGE_TYPES.contains(chargeType)) {
            issues.add(error("BILLING_CHARGE_TYPE_INVALID",
                    "计费方式不受支持", id, "$.chargeType"));
        }
        if (unitPrice == null || unitPrice.signum() < 0) {
            issues.add(error("BILLING_UNIT_PRICE_INVALID",
                    "计费单价必须是大于或等于零的数值", id,
                    "$.unitPrice"));
        }
        if (status == null || (status != 0 && status != 1)) {
            issues.add(error("BILLING_STATUS_INVALID",
                    "计费配置状态只能是启用或停用", id, "$.status"));
        }
        String email = stringValue(value.get("billEmail"));
        if (hasText(email) && !com.hengshucredit.rule.server.consolelogin.ConsoleMailService.validBillRecipient(email)) {
            issues.add(error("BILLING_MAIL_INVALID", "请输入一个有效的账单收件邮箱", id, "$.billEmail"));
        }
        String company = stringValue(value.get("billCompanyName"));
        if (company != null && (company.length() > 128 || company.chars().anyMatch(Character::isISOControl))) {
            issues.add(error("BILLING_COMPANY_INVALID", "账单公司抬头须为 128 字以内的单行名称", id, "$.billCompanyName"));
        }
        validateTimeRange(value, id, issues);

        RuleBillingConfig current = id == null
                ? null : billingMapper.selectById(id);
        if (id != null && current == null) {
            issues.add(error("BILLING_CONFIG_NOT_FOUND",
                    "计费配置已不存在，请刷新后重试", id, "$"));
        } else if (current != null) {
            if (!Objects.equals(current.getProjectId(), projectId)
                    || !Objects.equals(current.getScope(), scope)
                    || !ReservedContentCode.sameOrRepaired(current.getBillingCode(), code)) {
                issues.add(error("BILLING_IDENTITY_CHANGED",
                        "计费编码和作用范围创建后不可修改", id, "$"));
            }
            if ("UPDATE".equals(normalizedAction)
                    && !Objects.equals(current.getStatus(), status)) {
                issues.add(error("BILLING_STATUS_ACTION_REQUIRED",
                        "启用或停用计费配置请使用对应生命周期动作",
                        id, "$.status"));
            }
        }

        if (hasText(code) && ("GLOBAL".equals(scope)
                || "PROJECT".equals(scope))) {
            LambdaQueryWrapper<RuleBillingConfig> query =
                    new LambdaQueryWrapper<RuleBillingConfig>()
                            .eq(RuleBillingConfig::getScope, scope)
                            .eq(RuleBillingConfig::getProjectId,
                                    "GLOBAL".equals(scope) ? 0L : projectId)
                            .eq(RuleBillingConfig::getBillingCode, code)
                            .ne(RuleBillingConfig::getStatus, -1);
            if (id != null) query.ne(RuleBillingConfig::getId, id);
            Long count = billingMapper.selectCount(query);
            if (count != null && count > 0) {
                issues.add(error("BILLING_CODE_DUPLICATE",
                        "同一作用范围内计费编码已存在", id,
                        "$.billingCode"));
            }
        }
        if (BILLING_TARGETS.contains(target) && targetRefId != null) {
            validateTarget(scope, projectId, target, targetRefId,
                    id, issues);
        }
        return issues;
    }

    /**
     * 将所属项目和实际计费对象记录为必要依赖。
     *
     * @param draft 待处理的资源草稿快照
     * @return 带引用路径和目标主键的依赖列表
     */
    @Override
    public List<ResourceDependencyRef> collectDependencies(
            ResourceSnapshot draft) {
        Map<String, Object> value = CanonicalJson.readMap(
                draft.snapshotJson());
        List<ResourceDependencyRef> dependencies = new ArrayList<>();
        Long projectId = longValue(value.get("projectId"));
        if ("PROJECT".equals(value.get("scope"))
                && projectId != null && projectId > 0) {
            dependencies.add(new ResourceDependencyRef(
                    GovernanceResourceTypes.PROJECT, projectId,
                    GovernanceResourceTypes.PROJECT, "$.projectId",
                    "BELONGS_TO", true));
        }
        Long targetId = longValue(value.get("targetRefId"));
        String targetType = targetResourceType(
                stringValue(value.get("billingTarget")));
        if (targetId != null && targetId > 0 && targetType != null) {
            dependencies.add(new ResourceDependencyRef(
                    targetType, targetId, targetType,
                    "$.targetRefId", "BILLS", true));
        }
        return dependencies;
    }

    /**
     * 比较变更前后的计费业务字段。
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
     * 判断计费配置能否保存为未启用的工作区记录。
     *
     * @return 支持草稿工作区
     */
    @Override
    public boolean supportsDraftWorkspace() { return true; }

    /**
     * 根据审批动作插入或按原 ID 更新配置，删除时仅更改业务状态。
     *
     * @param context 审批动作、目标版本和待应用快照
     * @return 实际写入的主键、版本及生效状态
     */
    @Override
    public AppliedResource apply(ApprovalApplyContext context) {
        RuleBillingConfig config = JSON.parseObject(
                context.snapshot().snapshotJson(),
                RuleBillingConfig.class);
        String action = upper(context.action(), "UPDATE");
        String status = switch (action) {
            case "DRAFT_CREATE", "DRAFT_UPDATE" -> "DRAFT";
            case "CREATE", "ENABLE", "RESTORE" -> "ACTIVE";
            case "DISABLE" -> "DISABLED";
            case "DELETE", "DRAFT_DELETE" -> "DELETED";
            default -> effectiveStatus(config.getStatus());
        };
        config.setStatus("ACTIVE".equals(status) ? 1
                : "DELETED".equals(status) ? -1 : 0);
        if (context.insertRoot()) {
            config.setId(null);
            if (billingMapper.insert(config) != 1
                    || config.getId() == null) {
                throw new IllegalStateException("计费配置创建失败");
            }
        } else {
            if (context.resourceId() == null) {
                throw new IllegalArgumentException(
                        "非创建操作必须指定计费配置 ID");
            }
            config.setId(context.resourceId());
            if (billingMapper.updateById(config) != 1) {
                throw new IllegalStateException(
                        "计费配置不存在或已被并发修改");
            }
        }
        return new AppliedResource(config.getId(),
                context.nextVersionNo(), status, null);
    }

    /**
     * 校验生效时间不得晚于失效时间，单独报告格式错误。
     *
     * @param value 含起止时间的计费配置
     * @param id 计费配置主键
     * @param issues 接收校验问题的列表
     */
    private void validateTimeRange(Map<String, Object> value,
                                   Long id,
                                   List<GovernanceIssue> issues) {
        try {
            LocalDateTime effective = localDateTime(
                    value.get("effectiveTime"));
            LocalDateTime expire = localDateTime(value.get("expireTime"));
            if (effective != null && expire != null
                    && effective.isAfter(expire)) {
                issues.add(error("BILLING_TIME_RANGE_INVALID",
                        "生效时间不能晚于失效时间", id,
                        "$.expireTime"));
            }
        } catch (RuntimeException invalid) {
            issues.add(error("BILLING_TIME_FORMAT_INVALID",
                    "生效或失效时间格式无效", id, "$.effectiveTime"));
        }
    }

    /**
     * 按目标类别核实规则、外数接口或数据库是否存在且可用于当前计费范围。
     *
     * @param scope 资源作用范围
     * @param projectId 所属项目主键
     * @param target 计费目标类型
     * @param targetId 目标资源主键
     * @param configId 计费配置主键
     * @param issues 接收校验问题的列表
     */
    private void validateTarget(String scope, Long projectId,
                                String target, Long targetId,
                                Long configId,
                                List<GovernanceIssue> issues) {
        if ("ENGINE".equals(target)) {
            RuleDefinition definition = definitionMapper.selectById(targetId);
            if (definition == null) {
                targetNotFound(configId, issues);
            } else if (!visibleRule(scope, projectId, definition)) {
                targetScopeMismatch(configId, issues);
            }
            return;
        }
        if ("API".equals(target)) {
            RuleExternalApiConfig api = apiMapper.selectById(targetId);
            RuleExternalDatasource datasource = api == null ? null
                    : externalDatasourceMapper.selectById(
                    api.getDatasourceId());
            if (api == null || datasource == null) {
                targetNotFound(configId, issues);
            } else if (!visible(scope, projectId, datasource.getScope(),
                    datasource.getProjectId())) {
                targetScopeMismatch(configId, issues);
            }
            return;
        }
        RuleDbDatasource datasource = dbMapper.selectById(targetId);
        if (datasource == null) {
            targetNotFound(configId, issues);
        } else if (!visible(scope, projectId, datasource.getScope(),
                datasource.getProjectId())) {
            targetScopeMismatch(configId, issues);
        }
    }

    /**
     * 检查规则归属，项目引用全局规则还须存在显式项目绑定。
     *
     * @param scope 资源作用范围
     * @param projectId 所属项目主键
     * @param definition 目标规则定义
     * @return 规则可在当前范围计费时为 true
     */
    private boolean visibleRule(String scope, Long projectId,
                                RuleDefinition definition) {
        boolean globalRule = "GLOBAL".equals(definition.getScope())
                || Long.valueOf(0L).equals(definition.getProjectId());
        if ("GLOBAL".equals(scope)) return globalRule;
        if (Objects.equals(projectId, definition.getProjectId())
                && !globalRule) return true;
        if (!globalRule || projectId == null) return false;
        Long count = definitionRefMapper.selectCount(
                new LambdaQueryWrapper<RuleDefinitionRef>()
                        .eq(RuleDefinitionRef::getDefinitionId,
                                definition.getId())
                        .eq(RuleDefinitionRef::getProjectId, projectId));
        return count != null && count > 0;
    }

    /**
     * 全局配置只可关联全局数据源，项目配置还可关联本项目数据源。
     *
     * @param ownerScope 计费配置作用范围
     * @param ownerProjectId 配置所属项目主键
     * @param targetScope 数据源作用范围
     * @param targetProjectId 数据源所属项目主键
     * @return 目标在允许范围内时为 true
     */
    private boolean visible(String ownerScope, Long ownerProjectId,
                            String targetScope, Long targetProjectId) {
        if ("GLOBAL".equals(ownerScope)) {
            return "GLOBAL".equals(targetScope)
                    || Long.valueOf(0L).equals(targetProjectId);
        }
        return "GLOBAL".equals(targetScope)
                || Long.valueOf(0L).equals(targetProjectId)
                || Objects.equals(ownerProjectId, targetProjectId);
    }

    /**
     * 在计费目标字段上记录目标不存在的问题。
     *
     * @param id 计费配置主键
     * @param issues 接收校验问题的列表
     */
    private void targetNotFound(Long id, List<GovernanceIssue> issues) {
        issues.add(error("BILLING_TARGET_NOT_FOUND",
                "指定的计费对象不存在", id, "$.targetRefId"));
    }

    /**
     * 在计费目标字段上记录跨范围引用问题。
     *
     * @param id 计费配置主键
     * @param issues 接收校验问题的列表
     */
    private void targetScopeMismatch(Long id,
                                     List<GovernanceIssue> issues) {
        issues.add(error("BILLING_TARGET_SCOPE_MISMATCH",
                "计费对象不属于当前作用范围", id, "$.targetRefId"));
    }

    /**
     * 将计费对象类别转换为依赖图使用的资源类型。
     *
     * @param target 计费对象类别
     * @return 规则、外数接口或数据库类型，未知时为 null
     */
    private String targetResourceType(String target) {
        return switch (target == null ? "" : target) {
            case "ENGINE" -> GovernanceResourceTypes.RULE;
            case "API" -> GovernanceResourceTypes.EXTERNAL_API;
            case "DB" -> GovernanceResourceTypes.DATABASE;
            default -> null;
        };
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
     * 从计费快照解析生效或失效时间。
     *
     * @param value 日期时间文本
     * @return 本地日期时间，空白时为 null
     */
    private LocalDateTime localDateTime(Object value) {
        if (value == null || String.valueOf(value).isBlank()) return null;
        return LocalDateTime.parse(String.valueOf(value));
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
     * 只将已填写的字段复制到计费快照，保留原始值。
     *
     * @param target 待构建的计费字段映射
     * @param key 配置字段名
     * @param value 原始字段值
     */
    private void put(Map<String, Object> target, String key, Object value) {
        if (value != null && !String.valueOf(value).isBlank()) {
            target.put(key, value);
        }
    }



    /**
     * 缺少文本属性时使用业务默认值。
     *
     * @param value 待检查的字段值
     * @param fallback 未提供值时使用的默认值
     * @return 原值的文本表示或默认值
     */
    private String defaultString(Object value, String fallback) {
        return value == null ? fallback : String.valueOf(value);
    }



    /**
     * 解析计费单价，区分缺省价格和非法输入。
     *
     * @param value 待检查的字段值
     * @param fallback 未提供值时使用的默认值
     * @return 十进制价格，空白时取默认值，格式无效时为 null
     */
    private BigDecimal decimalValue(Object value, BigDecimal fallback) {
        if (value == null || String.valueOf(value).isBlank()) return fallback;
        try {
            return new BigDecimal(String.valueOf(value));
        } catch (NumberFormatException invalid) {
            return null;
        }
    }




}
