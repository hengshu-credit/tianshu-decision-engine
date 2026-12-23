package com.hengshucredit.rule.model.dto;

import lombok.Data;

/** 创建或更新资源变更草稿。公开配置与敏感内容分开传递，继续编辑或覆盖发布时携带读取到的快照信息。 */
@Data
public class GovernanceDraftRequest {
    /** 待变更的资源类型，决定快照的解析和校验方式。 */
    private String resourceType;
    /** 目标业务资源主键，新建时可为空。 */
    private Long resourceId;
    /** 申请所属的项目主键。 */
    private Long projectId;
    /** 要执行的业务操作，取值见 {@link com.hengshucredit.rule.model.enums.GovernanceAction}。 */
    private String action;
    /** 草稿的资源配置快照，敏感内容另行封装。 */
    private String snapshotJson;
    /** 审批通过后资源应处于的状态。 */
    private String effectiveStatus;
    /** 服务端封装的敏感配置密文，与公开快照分开保存。 */
    private String secretPayloadCiphertext;
    /** 用于核对敏感内容是否发生变化的摘要。 */
    private String secretDigest;
    /** 供审批列表和审核人查看的变更说明。 */
    private String changeSummary;
    /** 从历史恢复时采用的治理版本快照主键。 */
    private Long sourceVersionId;
    /** 恢复为新业务版本用 NEW，复用来源版本号用 REUSE。 */
    private String restoreMode;
    /** NEW 新增并设为最新版，NEW_FIXED 保留原最新版，OVERWRITE 覆盖选定业务版本。 */
    private String publishMode;
    /** 覆盖时选定的治理版本主键。 */
    private Long targetVersionId;
    /** 读取目标业务版本时看到的快照主键，供并发覆盖校验。 */
    private Long expectedTargetSnapshotId;
    /** 另存或复制时由服务端核对来源草稿及所见摘要。 */
    private Long sourceDraftId;
    private String sourceDraftDigest;
    /** 覆盖本人编辑中草稿时选定的申请主键。 */
    private Long targetDraftId;
    /** 上次读取的草稿摘要，防止覆盖他人修改。 */
    private String expectedSnapshotDigest;
}
