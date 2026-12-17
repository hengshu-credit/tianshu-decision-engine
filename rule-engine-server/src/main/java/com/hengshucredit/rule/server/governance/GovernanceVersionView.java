package com.hengshucredit.rule.server.governance;

import com.hengshucredit.rule.model.entity.GovernedResourceVersion;

import java.time.LocalDateTime;

/**
 * 业务版本的公开快照视图，同时给出可复用的业务版本号和不可变修订序号。
 *
 * @param id 治理版本记录主键
 * @param resourceType 所属资源类型
 * @param resourceId 所属业务主键
 * @param versionNo 控制台展示的业务版本号
 * @param revisionNo 不可变的修订序号
 * @param sourceVersionId 恢复或派生所用的来源版本主键
 * @param approvalRequestId 产生该版本的审批申请主键
 * @param snapshotJson 该修订的公开配置 JSON
 * @param snapshotDigest 快照内容摘要
 * @param hasProtectedCredential 是否存在受保护内容摘要
 * @param deleted 相应业务版本是否已标记删除
 * @param effectiveStatus 快照生效状态
 * @param changeSummary 本次版本变更说明
 * @param createBy 版本创建人
 * @param createTime 版本创建时间
 */
public record GovernanceVersionView(
        Long id,
        String resourceType,
        Long resourceId,
        Integer versionNo,
        Integer revisionNo,
        Long sourceVersionId,
        Long approvalRequestId,
        String snapshotJson,
        String snapshotDigest,
        boolean hasProtectedCredential,
        boolean deleted,
        String effectiveStatus,
        String changeSummary,
        String createBy,
        LocalDateTime createTime) {

    /**
     * 区分业务版本号和不可变修订序号，凭据只公开配置标记。
     *
     * @param version 待检查的版本记录
     * @return 控制台可展示的治理版本信息
     */
    public static GovernanceVersionView from(
            GovernedResourceVersion version) {
        return new GovernanceVersionView(
                version.getId(),
                version.getResourceType(),
                version.getResourceId(),
                version.getDisplayVersion(),
                version.getVersionNo(),
                version.getSourceVersionId(),
                version.getApprovalRequestId(),
                GovernanceRequestView.viewSnapshot(version.getResourceType(),version.getSnapshotJson()),
                version.getSnapshotDigest(),
                version.getSecretDigest() != null,
                Boolean.TRUE.equals(version.getDeleted()),
                version.getEffectiveStatus(),
                version.getChangeSummary(),
                version.getCreateBy(),
                version.getCreateTime());
    }
}
