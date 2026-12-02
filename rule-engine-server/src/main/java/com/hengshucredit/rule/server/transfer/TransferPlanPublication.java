package com.hengshucredit.rule.server.transfer;

import com.hengshucredit.rule.model.dto.*;
import com.hengshucredit.rule.server.governance.GovernanceApprovalService;
import com.hengshucredit.rule.server.service.*;

import lombok.RequiredArgsConstructor;

import org.springframework.stereotype.Service;

import java.util.*;

/** Executes a single approved delivery step against the exact imported draft. */
@Service
@RequiredArgsConstructor
class TransferPlanPublication {
    private final RuleLifecycleService lifecycle;
    private final RuleGovernanceSubmissionService submission;
    private final GovernanceApprovalService approvals;
    private final RuleApiDocScenarioService scenarios;
    private final RuleScenarioRunner runner;
    private final RuleVersionBindingService versions;
    private final TransferFixedVersionPlan resources;

    Map<String, Object> apply(Map<String, Object> step, String actor) {
        String after = Objects.toString(step.get("delivery"), "PUBLISH");
        if ("DRAFT".equals(after)) return Map.of("status", "DRAFT");
        long id = TransferVersionReferences.positive(step.get("actionId"));
        String digest = Objects.toString(step.get("digest"), "");
        String comment = "执行已审批的离线迁移方案";
        if ("EXPERIMENT".equals(step.get("type"))) {
            var submit = new GovernanceSubmitRequest();
            submit.setExpectedSnapshotDigest(digest);
            submit.setComment(comment);
            var request = approvals.submit(id, submit, actor);
            if ("PUBLISH".equals(after)) {
                approve(request.getId(), actor, comment);
                var version = resources.applied(request.getId());
                return Map.of(
                        "status",
                        "PUBLISHED",
                        "targetVersionId",
                        version.getId(),
                        "businessVersion",
                        version.getDisplayVersion());
            }
            return Map.of("status", "PENDING", "approvalRequestId", request.getId());
        }
        long owner = TransferVersionReferences.positive(step.get("targetId"));
        var revision = lifecycle.getRevision(owner, id);
        if (!digest.equals(revision.getContentDigest()))
            throw new IllegalStateException("导入的规则修订已变化，请重新核对");
        if ("PUBLISHED".equals(revision.getState())) return publishedBinding(owner, id);
        if ("DRAFT".equals(revision.getState())) {
            if (!Objects.equals(
                    String.valueOf(revision.getLockVersion()),
                    String.valueOf(step.get("lockVersion"))))
                throw new IllegalStateException("规则草稿已编辑，请重新提交迁移方案");
            var source = new RuleTestExecutionSource();
            source.setSourceType("REVISION");
            source.setSourceId(String.valueOf(id));
            source.setLockVersion(String.valueOf(revision.getLockVersion()));
            for (var item : scenarios.listByDefinition(owner)) {
                if (!Integer.valueOf(1).equals(item.getStatus())) continue;
                var test = new ApiScenarioExecutionRequest();
                test.setScenarioId(item.getId());
                test.setExecutionSource(source);
                var result = runner.run(owner, test);
                if (!result.execution().isSuccess()
                        || !"PASSED".equals(result.validation().getStatus()))
                    throw new IllegalStateException(
                            "固定用例「"
                                    + item.getScenarioName()
                                    + "」未通过："
                                    + Objects.toString(
                                            result.execution().getErrorMessage(),
                                            result.validation().getMessage()));
            }
            var action = new RuleLifecycleActionRequest();
            action.setComment(comment);
            action.setExpectedLockVersion(revision.getLockVersion());
            action.setExpectedContentDigest(digest);
            revision = submission.submit(id, action);
        }
        if ("PUBLISH".equals(after)) {
            if (!"REVIEW".equals(revision.getState()) || revision.getGovernanceRequestId() == null)
                throw new IllegalStateException("规则已离开待审批状态，请重新核对");
            approve(revision.getGovernanceRequestId(), actor, comment);
            return publishedBinding(owner, id);
        }
        return Map.of("status", "PENDING", "approvalRequestId", revision.getGovernanceRequestId());
    }

    private Map<String, Object> publishedBinding(long owner, long revision) {
        var selected =
                versions.publishedVersions(owner, false).stream()
                        .filter(
                                row ->
                                        Objects.equals(
                                                String.valueOf(row.get("revisionId")),
                                                String.valueOf(revision)))
                        .findFirst()
                        .orElseThrow();
        return Map.of(
                "status",
                "PUBLISHED",
                "businessVersion",
                selected.get("version"),
                "targetVersionId",
                selected.get("bindingId"),
                "targetSnapshotId",
                selected.get("id"));
    }

    private void approve(long request, String actor, String comment) {
        var review = new GovernanceReviewRequest();
        review.setComment(comment);
        var result = approvals.approve(request, review, actor);
        if (!"APPROVED".equals(result.getStatus()))
            throw new IllegalStateException("资源审批未生效：" + result.getStatus());
    }
}
