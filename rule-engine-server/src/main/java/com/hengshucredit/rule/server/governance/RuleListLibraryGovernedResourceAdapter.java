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

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.hengshucredit.rule.model.entity.RuleListLibrary;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.mapper.RuleListLibraryMapper;
import com.hengshucredit.rule.server.mapper.RuleProjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 名单库定义的审批适配器，管理库的作用范围、编码、类别及启停状态，名单内容独立按批次审批。
 */
public class RuleListLibraryGovernedResourceAdapter
        implements GovernedResourceAdapter {

    private static final Set<String> LIST_TYPES = Set.of(
            "BLACK", "GREY", "WHITE", "OTHER");

    private final RuleListLibraryMapper listMapper;
    private final RuleProjectMapper projectMapper;

    /**
     * 为名单库配置接入所属项目核验和业务表读写。
     *
     * @param listMapper 名单库配置读写接口
     * @param projectMapper 项目归属查询接口
     */
    public RuleListLibraryGovernedResourceAdapter(
            RuleListLibraryMapper listMapper,
            RuleProjectMapper projectMapper) {
        this.listMapper = listMapper;
        this.projectMapper = projectMapper;
    }

    /**
     * 确定名单库配置的审批分派类型。
     *
     * @return 名单库类型码 LIST_LIBRARY
     */
    @Override
    public String resourceType() {
        return GovernanceResourceTypes.LIST_LIBRARY;
    }

    /**
     * 读取名单库当前配置并生成快照，名单记录由独立批次处理。
     *
     * @param resourceId 业务资源主键
     * @return 供审批比对和应用的配置快照
     */
    @Override
    public ResourceSnapshot loadEffective(Long resourceId) {
        RuleListLibrary library = listMapper.selectById(resourceId);
        if (library == null) {
            throw new IllegalArgumentException(
                    "名单库不存在: " + resourceId);
        }
        return normalizeDraft(new ResourceSnapshot(
                CanonicalJson.write(library),
                effectiveStatus(library.getStatus()), null, null));
    }

    /**
     * 提取名单编码、类型、名称和作用范围，缺少名单类别时按黑名单处理。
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
        put(value, "listCode", source.get("listCode"));
        put(value, "listName", source.get("listName"));
        value.put("listType", upper(source.get("listType"), "BLACK"));
        put(value, "description", source.get("description"));
        value.put("status", defaultInteger(source.get("status"), 1));
        String status = draft == null || draft.effectiveStatus() == null
                ? effectiveStatus(defaultInteger(source.get("status"), 1))
                : draft.effectiveStatus();
        return new ResourceSnapshot(CanonicalJson.write(value), status,
                null, null);
    }

    /**
     * 校验名单配置、项目有效性、同范围编码唯一性及已有身份不可变约束。
     *
     * @param draft 待处理的资源草稿快照
     * @return 预检问题列表，通过时为空
     */
    @Override
    public List<GovernanceIssue> validate(ResourceSnapshot draft) {
        Map<String, Object> value = CanonicalJson.readMap(
                draft.snapshotJson());
        Long id = longValue(value.get("id"));
        Long projectId = longValue(value.get("projectId"));
        String scope = stringValue(value.get("scope"));
        String code = stringValue(value.get("listCode"));
        String name = stringValue(value.get("listName"));
        String type = stringValue(value.get("listType"));
        Integer status = integerValue(value.get("status"));
        List<GovernanceIssue> issues = new ArrayList<>();
        if (!hasText(code)) {
            issues.add(error("LIST_CODE_REQUIRED", "名单编码不能为空",
                    id, "$.listCode"));
        }
        if (!hasText(name)) {
            issues.add(error("LIST_NAME_REQUIRED", "名单名称不能为空",
                    id, "$.listName"));
        }
        if (!"GLOBAL".equals(scope) && !"PROJECT".equals(scope)) {
            issues.add(error("LIST_SCOPE_INVALID",
                    "作用范围只能是全局或项目", id, "$.scope"));
        }
        if (!LIST_TYPES.contains(type)) {
            issues.add(error("LIST_TYPE_INVALID", "名单类型不受支持",
                    id, "$.listType"));
        }
        if (status == null || (status != 0 && status != 1)) {
            issues.add(error("LIST_STATUS_INVALID",
                    "名单状态只能是启用或停用", id, "$.status"));
        }
        if ("PROJECT".equals(scope)) {
            if (projectId == null || projectId <= 0) {
                issues.add(error("LIST_PROJECT_REQUIRED",
                        "项目级名单必须选择所属项目", id,
                        "$.projectId"));
            } else if (projectMapper.selectById(projectId) == null) {
                issues.add(error("LIST_PROJECT_NOT_FOUND",
                        "所属项目不存在", id, "$.projectId"));
            }
        }
        RuleListLibrary current = id == null
                ? null : listMapper.selectById(id);
        if (id != null && current == null) {
            issues.add(error("LIST_LIBRARY_NOT_FOUND",
                    "名单库已不存在，请刷新后重试", id, "$"));
        } else if (current != null && (!Objects.equals(
                current.getProjectId(), projectId)
                || !Objects.equals(current.getScope(), scope)
                || !ReservedContentCode.sameOrRepaired(current.getListCode(), code))) {
            issues.add(error("LIST_IDENTITY_CHANGED",
                    "名单库编码和作用范围创建后不可修改", id, "$"));
        }
        if (hasText(code) && ("GLOBAL".equals(scope)
                || "PROJECT".equals(scope))) {
            LambdaQueryWrapper<RuleListLibrary> query =
                    new LambdaQueryWrapper<RuleListLibrary>()
                            .eq(RuleListLibrary::getScope, scope)
                            .eq(RuleListLibrary::getProjectId,
                                    "GLOBAL".equals(scope) ? 0L : projectId)
                            .eq(RuleListLibrary::getListCode, code);
            if (id != null) {
                query.ne(RuleListLibrary::getId, id);
            }
            Long count = listMapper.selectCount(query);
            if (count != null && count > 0) {
                issues.add(error("LIST_CODE_DUPLICATE",
                        "同一作用范围内名单编码已存在", id,
                        "$.listCode"));
            }
        }
        return issues;
    }

    /**
     * 为项目级名单登记必要的项目依赖，全局名单无此依赖。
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
     * 对比两次名单库配置中的字段变化。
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
     * 判断名单库是否可以保留未生效的草稿记录。
     *
     * @return 支持工作区写入
     */
    @Override
    public boolean supportsDraftWorkspace() { return true; }

    /**
     * 按动作写入名单库配置和状态，停用及删除保留主记录。
     *
     * @param context 审批动作、目标版本和待应用快照
     * @return 实际写入的主键、版本及生效状态
     */
    @Override
    public AppliedResource apply(ApprovalApplyContext context) {
        Map<String, Object> value = CanonicalJson.readMap(
                context.snapshot().snapshotJson());
        RuleListLibrary library = new RuleListLibrary();
        library.setProjectId(longValue(value.get("projectId")));
        library.setScope(stringValue(value.get("scope")));
        library.setListCode(stringValue(value.get("listCode")));
        library.setListName(stringValue(value.get("listName")));
        library.setListType(stringValue(value.get("listType")));
        library.setDescription(stringValue(value.get("description")));
        String action = upper(context.action(), "UPDATE");
        String status = switch (action) {
            case "DRAFT_CREATE", "DRAFT_UPDATE" -> "DRAFT";
            case "CREATE", "ENABLE", "RESTORE" -> "ACTIVE";
            case "DISABLE" -> "DISABLED";
            case "DELETE", "DRAFT_DELETE" -> "DELETED";
            default -> effectiveStatus(integerValue(value.get("status")));
        };
        library.setStatus("ACTIVE".equals(status) ? 1
                : "DELETED".equals(status) ? -1 : 0);
        if (context.insertRoot()) {
            if (listMapper.insert(library) != 1
                    || library.getId() == null) {
                throw new IllegalStateException("名单库创建失败");
            }
        } else {
            if (context.resourceId() == null) {
                throw new IllegalArgumentException(
                        "非创建操作必须指定名单库 ID");
            }
            library.setId(context.resourceId());
            if (listMapper.updateById(library) != 1) {
                throw new IllegalStateException(
                        "名单库不存在或已被并发修改");
            }
        }
        return new AppliedResource(library.getId(),
                context.nextVersionNo(), status, null);
    }

    /**
     * 将名单库校验问题定位到出错的配置字段。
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
     * 将名单库表状态转换为治理状态。
     *
     * @param status 业务表状态值
     * @return -1 表示删除，0 表示停用，其他值表示生效
     */
    private String effectiveStatus(Integer status) {
        if (Integer.valueOf(-1).equals(status)) return "DELETED";
        return Integer.valueOf(0).equals(status)
                ? "DISABLED" : "ACTIVE";
    }

    /**
     * 将已提供的字段按原值复制到名单库配置。
     *
     * @param target 待构建的名单快照
     * @param key 配置字段名
     * @param value 原始字段值
     */
    private void put(Map<String, Object> target, String key, Object value) {
        if (value != null) target.put(key, value);
    }








}
