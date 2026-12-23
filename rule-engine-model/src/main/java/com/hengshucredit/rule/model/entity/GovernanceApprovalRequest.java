package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.annotation.Version;
import lombok.Data;

import java.time.LocalDateTime;

/** 资源从编辑到审批结束的一次申请。送审时冻结快照，审核时复核基准版本、内容摘要及依赖状态。 */
@Data
@TableName("governance_approval_request")
public class GovernanceApprovalRequest implements AccountOwnedRecord {
    /** 服务端记录的控制台账户 ID，历史归属不明时可为空。 */
    @com.baomidou.mybatisplus.annotation.TableField(fill = com.baomidou.mybatisplus.annotation.FieldFill.INSERT, updateStrategy = com.baomidou.mybatisplus.annotation.FieldStrategy.NEVER)
    private Long actorUserId;
    /** 审批单主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 审批单号。 */
    private String requestNo;
    /** 受治理的业务资源类型，与资源主键配合定位原始配置。 */
    private String resourceType;
    /** 业务资源 ID。 */
    private Long resourceId;
    /** 所属项目 ID。 */
    private Long projectId;
    /** 申请生效后执行的业务操作，取值见 {@link com.hengshucredit.rule.model.enums.GovernanceAction}。 */
    private String action;
    /** 审批单当前状态，决定能否继续编辑、送审或审核。 */
    private String status;
    /** 限制同一资源并发申请的活动键，申请结束后清空。 */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String activeResourceKey;
    /** 基准版本 ID。 */
    private Long baseVersionId;
    /** 基准版本号。 */
    private Integer baseVersionNo;
    /** 恢复来源版本 ID。 */
    private Long sourceVersionId;
    /** 历史恢复方式，NEW=生成新的业务版本，REUSE=复用来源业务版本号。 */
    private String restoreMode;
    /** 发布方式，NEW 新建并切换、NEW_FIXED 新建并保留原指向、OVERWRITE 覆盖、SET_LATEST 切换生产指向。 */
    private String publishMode;
    /** 覆盖发布时选择的目标治理版本主键。 */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private Long targetVersionId;
    /** 预期目标版本的快照标识，用于检测并发覆盖。 */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private Long expectedTargetSnapshotId;
    /** 可编辑草稿快照。 */
    private String draftSnapshotJson;
    /** 提交后冻结快照。 */
    private String submittedSnapshotJson;
    /** 草稿或送审快照的摘要，用于核对本次编辑的基线。 */
    private String snapshotDigest;
    /** 与公开快照分开保存的敏感字段密文。 */
    private String secretPayloadCiphertext;
    /** 敏感字段摘要。 */
    private String secretDigest;
    /** 依赖快照摘要。 */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String dependencyDigest;
    /** 预检结果 JSON。 */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String validationReportJson;
    /** 变更摘要。 */
    private String changeSummary;
    /** 提交说明。 */
    private String submitComment;
    /** 审批意见。 */
    private String reviewComment;
    /** 发起申请的账户标识，用于本人申请筛选。 */
    private String applicant;
    /** 提交时间。 */
    private LocalDateTime submitTime;
    /** 处理本次审批的账户标识。 */
    private String reviewer;
    /** 审批时间。 */
    private LocalDateTime reviewTime;
    /** 并发修改审批单时校验的乐观锁版本。 */
    @Version
    private Integer lockVersion;
    /** 审批单的创建时间。 */
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;
    /** 审批单最近一次更新的时间。 */
    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updateTime;
}
