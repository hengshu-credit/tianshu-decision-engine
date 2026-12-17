package com.hengshucredit.rule.server.transfer;

import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.governance.*;

import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 将离线迁移方案接入统一审批，凭原始方案摘要进行复核，审批成功后登记后续执行任务。
 */
@Component
final class TransferImportPlanAdapter implements GovernedResourceAdapter {
    private final TransferImportPlanStore store;
    private final TransferImportPlanService plans;

    /**
     * 将迁移方案存储与审批执行服务接入统一治理。
     *
     * @param store 迁移方案存储服务
     * @param plans 负责方案复核与审批后调度的服务
     */
    TransferImportPlanAdapter(
            TransferImportPlanStore store, @Lazy TransferImportPlanService plans) {
        this.store = store;
        this.plans = plans;
    }

    /**
     * 声明离线迁移审批的治理类型。
     *
     * @return 迁移方案类型码
     */
    @Override
    public String resourceType() {
        return TransferImportPlanService.TYPE;
    }

    /**
     * 从持久化方案生成供审批查看的摘要快照。
     *
     * @param id 迁移方案主键
     * @return 供审批比对和应用的配置快照
     */
    @Override
    public ResourceSnapshot loadEffective(Long id) {
        return ResourceSnapshot.ofJson(CanonicalJson.write(plans.snapshot(store.find(id, false))));
    }

    /**
     * 复核提交快照后从服务端重新生成可信的审批摘要。
     *
     * @param proposed 申请中提供的方案标识与摘要
     * @return 供审批比对和应用的配置快照
     */
    @Override
    public ResourceSnapshot normalizeDraft(ResourceSnapshot proposed) {
        return ResourceSnapshot.ofJson(CanonicalJson.write(plans.snapshot(plans.verify(proposed))));
    }

    /**
     * 检查审批快照与封存方案是否一致，验证失败直接抛出异常。
     *
     * @param draft 待处理的资源草稿快照
     * @return 通过检查时返回空问题列表
     */
    @Override
    public List<GovernanceIssue> validate(ResourceSnapshot draft) {
        plans.verify(draft);
        return List.of();
    }

    /**
     * 迁移资源之间的依赖由整包预检处理。
     *
     * @param draft 待处理的资源草稿快照
     * @return 空列表，不额外登记跨包治理依赖
     */
    @Override
    public List<ResourceDependencyRef> collectDependencies(ResourceSnapshot draft) {
        return List.of();
    }

    /**
     * 仅比较两个迁移方案对控制台公开的回执信息。
     *
     * @param left 变更前的快照
     * @param right 变更后的快照
     * @return 按配置路径列出的变化
     */
    @Override
    public ResourceDiff diff(ResourceSnapshot left, ResourceSnapshot right) {
        return JsonResourceDiff.compare(
                ResourceSnapshot.ofJson(GovernanceRequestView.viewSnapshot(resourceType(),left.snapshotJson())),
                ResourceSnapshot.ofJson(GovernanceRequestView.viewSnapshot(resourceType(),right.snapshotJson())));
    }

    /**
     * 只接受新建申请，审批通过后登记待执行方案，由提交后任务实际导入。
     *
     * @param context 审批动作、目标版本和待应用快照
     * @return 迁移方案 ID 及统一审批生效状态
     */
    @Override
    public AppliedResource apply(ApprovalApplyContext context) {
        if (!"CREATE".equals(context.action())) throw new IllegalArgumentException("迁移方案只支持新申请");
        var plan = plans.verify(context.snapshot());
        plans.approved(plan, context.requestId(), context.actor());
        return new AppliedResource(plan.id(), 1, "ACTIVE", null);
    }

    /**
     * 复核申请身份后将待审方案更新为终止状态，并保留审核说明。
     *
     * @param draft 待处理的资源草稿快照
     * @param actor 当前操作人标识
     * @param comment 本次操作说明
     * @param status 驳回、取消或冲突等终态
     * @param requestId 审批申请主键
     */
    @Override
    public void onCreateApprovalTerminated(
            ResourceSnapshot draft, String actor, String comment, String status, Long requestId) {
        var plan = plans.verify(draft);
        if (!java.util.Objects.equals(plan.approval(),requestId)) throw new IllegalArgumentException("迁移方案与审批申请不匹配");
        if ("PENDING".equals(plan.status()))
            store.status(
                    plan.id(), status, java.util.Map.of("comment", comment == null ? "" : comment));
    }
}
