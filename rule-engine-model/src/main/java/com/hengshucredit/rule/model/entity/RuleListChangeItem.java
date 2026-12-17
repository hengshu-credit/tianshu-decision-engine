package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** 暂存批次中的一行名单操作。按来源行号反馈校验问题，更新或删除时用基线摘要检测目标记录变化。 */
@Data
@TableName("rule_list_change_item")
public class RuleListChangeItem {
    /** 名单变更行主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 变更批次 ID。 */
    private Long batchId;
    /** 来源行号。 */
    @TableField("source_row")
    private Integer rowNumber;
    /** 名单变更操作，ADD=新增，UPDATE=修改，DELETE=删除。 */
    private String operation;
    /** 目标生效记录 ID。 */
    private Long targetRecordId;
    /** 名单匹配维度，区分手机号、身份证号、设备标识等内容。 */
    private String itemType;
    /** 名单内容。 */
    private String itemContent;
    /** 生效时间。 */
    private LocalDateTime effectiveTime;
    /** 失效时间。 */
    private LocalDateTime expireTime;
    /** 本次对目标名单记录进行变更的原因。 */
    private String reason;
    /** 随本行提交的补充说明。 */
    private String remark;
    /** 应用后的名单状态，0=停用，1=启用。 */
    private Integer targetStatus;
    /** 行校验结果，VALID=有效，DUPLICATE=重复，INVALID=无效。 */
    private String validationStatus;
    /** 校验信息。 */
    private String validationMessage;
    /** 目标记录基线 SHA-256。 */
    private String baselineDigest;

    /** 名单变更行的创建时间。 */
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;
}
