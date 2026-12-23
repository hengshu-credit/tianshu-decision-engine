package com.hengshucredit.rule.model.dto;

import lombok.Data;

/** 提交当前治理草稿。服务端可核对所见快照摘要，再冻结内容并进入待审状态。 */
@Data
public class GovernanceSubmitRequest {
    /** 上次读取的草稿摘要，提供后必须与当前快照一致。 */
    private String expectedSnapshotDigest;
    /** 新增版本时 NEW 更新最新版，NEW_FIXED 保留原最新版。OVERWRITE 覆盖指定版本。 */
    private String publishMode;
    /** 覆盖的业务版本锚点及用户确认的当前修订。 */
    private Long targetVersionId;
    private Long expectedTargetSnapshotId;
    /** 随送审记录保存的申请说明。 */
    private String comment;
}
