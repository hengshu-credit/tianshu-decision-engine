package com.hengshucredit.rule.server.transfer;

import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.governance.*;

import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

import java.util.List;

@Component
final class TransferImportPlanAdapter implements GovernedResourceAdapter {
    private final TransferImportPlanStore store;
    private final TransferImportPlanService plans;

    TransferImportPlanAdapter(
            TransferImportPlanStore store, @Lazy TransferImportPlanService plans) {
        this.store = store;
        this.plans = plans;
    }

    @Override
    public String resourceType() {
        return TransferImportPlanService.TYPE;
    }

    @Override
    public ResourceSnapshot loadEffective(Long id) {
        return ResourceSnapshot.ofJson(CanonicalJson.write(plans.snapshot(store.find(id, false))));
    }

    @Override
    public ResourceSnapshot normalizeDraft(ResourceSnapshot proposed) {
        return ResourceSnapshot.ofJson(CanonicalJson.write(plans.snapshot(plans.verify(proposed))));
    }

    @Override
    public List<GovernanceIssue> validate(ResourceSnapshot draft) {
        plans.verify(draft);
        return List.of();
    }

    @Override
    public List<ResourceDependencyRef> collectDependencies(ResourceSnapshot draft) {
        return List.of();
    }

    @Override
    public ResourceDiff diff(ResourceSnapshot left, ResourceSnapshot right) {
        return JsonResourceDiff.compare(
                ResourceSnapshot.ofJson(GovernanceRequestView.viewSnapshot(resourceType(),left.snapshotJson())),
                ResourceSnapshot.ofJson(GovernanceRequestView.viewSnapshot(resourceType(),right.snapshotJson())));
    }

    @Override
    public AppliedResource apply(ApprovalApplyContext context) {
        if (!"CREATE".equals(context.action())) throw new IllegalArgumentException("迁移方案只支持新申请");
        var plan = plans.verify(context.snapshot());
        plans.approved(plan, context.requestId(), context.actor());
        return new AppliedResource(plan.id(), 1, "ACTIVE", null);
    }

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
