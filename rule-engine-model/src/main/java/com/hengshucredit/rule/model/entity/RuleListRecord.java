package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** 名单库中的一条当前记录。匹配时结合内容类型、值、状态和有效期判断，操作历史由 {@link RuleListRecordLog} 保存。 */
@Data
@TableName("rule_list_record")
public class RuleListRecord {
    /** 名单记录主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 名单库 ID。 */
    private Long listId;
    /** 名单匹配维度，区分手机号、身份证号、设备标识等内容。 */
    private String itemType;
    /** 名单内容。 */
    private String itemContent;
    /** 生效时间。 */
    private LocalDateTime effectiveTime;
    /** 失效时间。 */
    private LocalDateTime expireTime;
    /** 插入原因。 */
    private String reason;
    /** 插入备注。 */
    private String remark;
    /** ADD/UPDATE/DELETE，表示当前记录最近一次执行操作。 */
    private String lastOperation;
    /** 名单记录状态，0 表示停用，1 表示启用。 */
    private Integer status;

    /** 插入时间。 */
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;

    /** 名单记录最近一次更新的时间。 */
    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updateTime;
}
