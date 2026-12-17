package com.hengshucredit.rule.server.governance;

import com.hengshucredit.rule.model.entity.GovernanceApprovalRequest;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 审批任务的公开视图，分开保留编辑中的草稿和实际提交的配置，对受保护内容只返回存在标记。
 *
 * @param id 申请主键
 * @param requestNo 展示和追查使用的申请编号
 * @param resourceType 治理资源类型
 * @param resourceId 对应的业务主键
 * @param projectId 资源所属项目主键
 * @param action 申请的生命周期动作
 * @param status 当前审批状态
 * @param baseVersionId 发起变更时的基准快照主键
 * @param baseVersionNo 基准业务版本号
 * @param sourceVersionId 恢复所依据的来源版本主键
 * @param restoreMode 历史版本恢复方式
 * @param publishMode 新增、覆盖或独立发布策略
 * @param targetVersionId 拟覆盖业务版本的定位主键
 * @param expectedTargetSnapshotId 用户确认覆盖时的目标快照主键
 * @param draftSnapshotJson 当前草稿的公开配置 JSON
 * @param submittedSnapshotJson 提交时冻结的公开配置 JSON
 * @param snapshotDigest 用于并发复核的配置摘要
 * @param hasProtectedCredential 是否保留受保护凭据的摘要
 * @param dependencyDigest 冻结的依赖摘要
 * @param validationReportJson 提交预检结论及诊断 JSON
 * @param changeSummary 本次变更摘要
 * @param submitComment 申请人提交意见
 * @param reviewComment 实际审核意见
 * @param applicant 发起申请的操作人
 * @param submitTime 提交审核时间
 * @param reviewer 审核操作人
 * @param reviewTime 作出审核决定的时间
 * @param createTime 首次建草稿时间
 * @param updateTime 申请最后更新时间
 */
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

    /**
     * 旧迁移申请包含当时的目标差异，仅通过复核当前范围的附件详情展示。
     *
     * @param type 治理资源类型
     * @param json 申请快照 JSON
     * @return 迁移计划仅保留公开标识和摘要，其他类型返回原快照
     */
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

    /**
     * 生成审批任务公开视图，凭据仅显示是否配置，迁移内容按公开字段提取。
     *
     * @param request 当前审批申请
     * @return 供控制台展示的申请信息
     */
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
