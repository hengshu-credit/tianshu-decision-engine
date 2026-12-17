package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** 资源审批生效时保存的快照。历史恢复以快照主键选取内容，展示时可使用复用后的业务版本号。 */
@Data
@TableName("governed_resource_version")
public class GovernedResourceVersion implements AccountOwnedRecord {
    /** 服务端记录的控制台账户 ID，历史归属不明时可为空。 */
    @com.baomidou.mybatisplus.annotation.TableField(fill = com.baomidou.mybatisplus.annotation.FieldFill.INSERT, updateStrategy = com.baomidou.mybatisplus.annotation.FieldStrategy.NEVER)
    private Long actorUserId;
    /** 治理版本快照主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 治理资源 ID。 */
    private Long governedResourceId;
    /** 受治理的业务资源类型，与资源主键配合定位原始配置。 */
    private String resourceType;
    /** 业务资源 ID。 */
    private Long resourceId;
    /** 同一治理资源内不可变的快照序号。 */
    private Integer versionNo;
    /** 业务版本号可复用；versionNo 始终为不可变快照序号。 */
    private Integer businessVersion;
    /** 版本是否已逻辑退役，退役后保留执行和审批证据。 */
    private Boolean deleted;
    /**
     * 为治理资源版本列表和历史对比读取展示版本。
     *
     * @return 优先返回业务版本号，未记录业务版本的旧数据回退到快照序号
     */
    public Integer getDisplayVersion() { return businessVersion == null ? versionNo : businessVersion; }
    /** 历史恢复来源版本 ID。 */
    private Long sourceVersionId;
    /** 来源审批单 ID。 */
    private Long approvalRequestId;
    /** 规范资源快照。 */
    private String snapshotJson;
    /** 快照 SHA-256 摘要。 */
    private String snapshotDigest;
    /** 与快照分开存储的敏感字段密文。 */
    private String secretPayloadCiphertext;
    /** 敏感字段摘要。 */
    private String secretDigest;
    /** 生效状态，ACTIVE=启用，DISABLED=停用，DELETED=已删除。 */
    private String effectiveStatus;
    /** 变更摘要。 */
    private String changeSummary;
    /** 存量版本迁移前的资源类型，与原记录主键配对追溯。 */
    private String legacySourceType;
    /** 旧版本来源 ID。 */
    private Long legacySourceId;
    /** 创建治理版本快照的操作人。 */
    private String createBy;
    /** 治理版本快照的创建时间。 */
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;
}
