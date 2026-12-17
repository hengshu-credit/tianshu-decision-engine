package com.hengshucredit.rule.server.governance;

import com.alibaba.fastjson.JSON;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.hengshucredit.rule.model.entity.RuleExperiment;
import com.hengshucredit.rule.model.entity.RuleExperimentGroup;
import com.hengshucredit.rule.server.mapper.RuleExperimentGroupMapper;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 分流实验治理适配器，校验路由、分组执行规则及固定版本，在正式应用后登记实验业务版本。
 */
public class ExperimentGovernedResourceAdapter
        extends AggregateEntityGovernedResourceAdapter<RuleExperiment> {

    private final RuleExperimentGroupMapper groupMapper;
    @jakarta.annotation.Resource @org.springframework.context.annotation.Lazy
    private com.hengshucredit.rule.server.service.RuleExperimentService experimentService;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.hengshucredit.rule.server.service.EngineFieldValidationService fieldValidationService;

    /**
     * 正式应用实验后记录实验版本，历史复用时沿用指定业务版本号。
     *
     * @param context 审批动作、目标版本和待应用快照
     * @param applied 主记录的实际写入结果
     * @return 实际写入的主键、版本及生效状态
     */
    @Override
    protected AppliedResource afterAggregateApplied(ApprovalApplyContext context, AppliedResource applied) {
        if (experimentService == null) return applied;
        int number = experimentService.recordAppliedVersion(applied.resourceId(), context.reuseVersion() ? context.nextVersionNo() : null,
                "审批 " + context.requestId(), context.actor());
        return new AppliedResource(applied.resourceId(), number, applied.effectiveStatus(), applied.artifactId());
    }

    /**
     * 绑定实验主表及实验组读写能力。
     *
     * @param store 业务实体读写接口
     * @param groupMapper 实验组读写接口
     * @param secretCodec 快照凭据加解密组件
     */
    public ExperimentGovernedResourceAdapter(
            SimpleEntityGovernedResourceAdapter.EntityStore<RuleExperiment>
                    store,
            RuleExperimentGroupMapper groupMapper,
            GovernanceSecretCodec secretCodec) {
        super(new SimpleEntityGovernedResourceAdapter<>(
                GovernanceResourceTypes.EXPERIMENT,
                RuleExperiment.class,
                store,
                RuleExperiment::getId,
                RuleExperiment::setId,
                RuleExperiment::getStatus,
                RuleExperiment::setStatus,
                Set.of("experimentCode", "experimentName",
                        "routingMode"),
                Set.of(),
                secretCodec));
        this.groupMapper = groupMapper;
    }

    /**
     * 按排序号和主键将实验组补入快照。
     *
     * @param resourceId 业务资源主键
     * @param snapshot 本次操作的资源快照
     */
    @Override
    protected void enrichSnapshot(Long resourceId,
                                  Map<String, Object> snapshot) {
        snapshot.put("groups", groupMapper.selectList(
                new LambdaQueryWrapper<RuleExperimentGroup>()
                        .eq(RuleExperimentGroup::getExperimentId,
                                resourceId)
                        .orderByAsc(RuleExperimentGroup::getSortOrder)
                        .orderByAsc(RuleExperimentGroup::getId)));
    }

    /**
     * 识别实验组回指所属实验的内部路径。
     *
     * @param dependency 待判断的资源引用
     * @return 分组的 experimentId 归属引用返回 true
     */
    @Override
    protected boolean isOwnershipReference(
            ResourceDependencyRef dependency) {
        return isCollectionOwnershipReference(
                dependency, "groups", "experimentId");
    }

    /**
     * 通过常规新建策略替换实验分组。
     *
     * @param resourceId 业务资源主键
     * @param snapshot 本次操作的资源快照
     */
    @Override
    protected void applyAggregate(Long resourceId,
                                  Map<String, Object> snapshot) {
        applyGroups(resourceId, snapshot, false);
    }

    /**
     * 按审批恢复策略重建实验组，保留主记录的生效信息。
     *
     * @param context 审批动作、目标版本和待应用快照
     * @param applied 主记录的实际写入结果
     * @param snapshot 本次操作的资源快照
     * @return 实际写入的主键、版本及生效状态
     */
    @Override
    protected AppliedResource applyAggregateWithResult(ApprovalApplyContext context, AppliedResource applied, Map<String, Object> snapshot) {
        applyGroups(applied.resourceId(), snapshot, context.reuseVersion());
        return applied;
    }

    /**
     * 清理当前实验的原分组后按快照顺序写入，复用 ID 时检查归属冲突。
     *
     * @param resourceId 业务资源主键
     * @param snapshot 本次操作的资源快照
     * @param reuse 是否保留历史版本中的主键
     */
    private void applyGroups(Long resourceId, Map<String, Object> snapshot, boolean reuse) {
        groupMapper.delete(new LambdaQueryWrapper<RuleExperimentGroup>()
                .eq(RuleExperimentGroup::getExperimentId, resourceId));
        List<RuleExperimentGroup> groups = groups(snapshot);
        for (int index = 0; index < groups.size(); index++) {
            RuleExperimentGroup group = groups.get(index);
            if (reuse && group.getId() != null && groupMapper.selectById(group.getId()) != null)
                throw new IllegalArgumentException("历史分组 ID 已被其他实验占用，不能复用原版本");
            if (!reuse) group.setId(null);
            group.setExperimentId(resourceId);
            group.setSortOrder(index);
            groupMapper.insert(group);
        }
    }

    /**
     * 检查输入校验配置、分组执行规则、版本绑定和流量分配。
     *
     * @param snapshot 本次操作的资源快照
     * @param issues 接收校验问题的列表
     */
    @Override
    protected void validateAggregate(Map<String, Object> snapshot,
                                     List<GovernanceIssue> issues) {
        if (fieldValidationService != null) {
            try {
                String normalized = fieldValidationService
                        .normalizeExperimentConfiguration(
                                longValue(snapshot.get("projectId")),
                                snapshot.get("inputValidationConfig") == null
                                        ? null
                                        : String.valueOf(snapshot.get("inputValidationConfig")));
                snapshot.put("inputValidationConfig", normalized);
            } catch (IllegalArgumentException error) {
                issues.add(GovernanceIssue.error(
                        "EXPERIMENT_INPUT_VALIDATION_INVALID",
                        error.getMessage(), GovernanceResourceTypes.EXPERIMENT,
                        longValue(snapshot.get("id")),
                        "$.inputValidationConfig"));
            }
        }
        List<RuleExperimentGroup> groups = groups(snapshot);
        for (int index = 0; index < groups.size(); index++) {
            RuleExperimentGroup group = groups.get(index);
            if (group.getRuleId() == null || group.getRuleId() <= 0) {
                issues.add(GovernanceIssue.error("EXPERIMENT_RULE_REQUIRED",
                        "实验组尚未选择执行规则，请选择已发布的规则后再发布实验",
                        GovernanceResourceTypes.EXPERIMENT, longValue(snapshot.get("id")),
                        "$.groups[" + index + "].ruleId"));
            }
            if (experimentService != null) {
                try { experimentService.validateGroupVersion(group); }
                catch (IllegalArgumentException | IllegalStateException error) { issues.add(GovernanceIssue.error("EXPERIMENT_RULE_VERSION_INVALID", error.getMessage(),
                        GovernanceResourceTypes.EXPERIMENT, longValue(snapshot.get("id")), "$.groups[" + index + "].versionBindingId")); }
            }
        }
        try {
            experimentService.validateExperiment(JSON.parseObject(JSON.toJSONString(snapshot), RuleExperiment.class));
        } catch (IllegalArgumentException invalid) {
            issues.add(GovernanceIssue.error("EXPERIMENT_ROUTING_INVALID", invalid.getMessage(),
                    GovernanceResourceTypes.EXPERIMENT, longValue(snapshot.get("id")), "$.groups"));
        }
    }

    /**
     * 从实验快照还原组配置。
     *
     * @param snapshot 本次操作的资源快照
     * @return 实验组列表，未提供时为空
     */
    private List<RuleExperimentGroup> groups(
            Map<String, Object> snapshot) {
        List<RuleExperimentGroup> groups = JSON.parseArray(
                JSON.toJSONString(snapshot.get("groups")),
                RuleExperimentGroup.class);
        return groups == null ? List.of() : groups;
    }

    /**
     * 从数值属性读取资源主键。
     *
     * @param value 待检查的字段值
     * @return 长整数值，非数值输入返回 null
     */
    private Long longValue(Object value) {
        return value instanceof Number number
                ? number.longValue() : null;
    }
}
