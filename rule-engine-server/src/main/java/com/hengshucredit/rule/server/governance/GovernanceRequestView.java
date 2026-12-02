package com.hengshucredit.rule.server.governance;

import com.hengshucredit.rule.model.entity.GovernanceApprovalRequest;

import java.time.LocalDateTime;
import java.util.List;

public record GovernanceRequestView(
        Long id,
        String requestNo,
        String resourceType,
        Long resourceId,
        Long projectId,
        String action,
        String status,
        Long baseVersionId,
        Integer baseVersionNo,
        Long sourceVersionId,
        String restoreMode,
        String publishMode,
        Long targetVersionId,
        Long expectedTargetSnapshotId,
        String draftSnapshotJson,
        String submittedSnapshotJson,
        String snapshotDigest,
        boolean hasProtectedCredential,
        String dependencyDigest,
        String validationReportJson,
        String changeSummary,
        String submitComment,
        String reviewComment,
        String applicant,
        LocalDateTime submitTime,
        String reviewer,
        LocalDateTime reviewTime,
        LocalDateTime createTime,
        LocalDateTime updateTime) {

    /** 旧迁移申请包含当时的目标差异，仅通过复核当前范围的附件详情展示。 */
    public static String viewSnapshot(String type, String json) {
        if (!"TRANSFER_PLAN".equals(type) || json == null) return json;
        var raw = com.hengshucredit.rule.server.artifact.CanonicalJson.readMap(json);
        var safe = new java.util.LinkedHashMap<String,Object>();
        for (String key : List.of("id","planCode","planName","packageDigest","reviewDigest","scope","projectId","resourceCount")) {
            Object value = raw.get(key);
            if (value instanceof String || value instanceof Number) safe.put(key,value);
        }
        return com.hengshucredit.rule.server.artifact.CanonicalJson.write(safe);
    }

    public static GovernanceRequestView from(
            GovernanceApprovalRequest request) {
        return new GovernanceRequestView(
                request.getId(),
                request.getRequestNo(),
                request.getResourceType(),
                request.getResourceId(),
                request.getProjectId(),
                request.getAction(),
                request.getStatus(),
                request.getBaseVersionId(),
                request.getBaseVersionNo(),
                request.getSourceVersionId(),
                request.getRestoreMode(),
                request.getPublishMode(),
                request.getTargetVersionId(),
                request.getExpectedTargetSnapshotId(),
                viewSnapshot(request.getResourceType(),request.getDraftSnapshotJson()),
                viewSnapshot(request.getResourceType(),request.getSubmittedSnapshotJson()),
                request.getSnapshotDigest(),
                request.getSecretDigest() != null,
                request.getDependencyDigest(),
                request.getValidationReportJson(),
                request.getChangeSummary(),
                request.getSubmitComment(),
                request.getReviewComment(),
                request.getApplicant(),
                request.getSubmitTime(),
                request.getReviewer(),
                request.getReviewTime(),
                request.getCreateTime(),
                request.getUpdateTime());
    }
}
