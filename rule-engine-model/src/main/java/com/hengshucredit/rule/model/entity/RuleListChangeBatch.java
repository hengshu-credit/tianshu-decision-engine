package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** 名单单条编辑或批量导入的暂存批次。汇总逐行校验结果，申请通过后才将合格变更应用到名单记录。 */
@Data
@TableName("rule_list_change_batch")
public class RuleListChangeBatch {
    /** 名单变更批次主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 名单库 ID。 */
    private Long listId;
    /** 变更来源，SINGLE=单条编辑，IMPORT=批量导入。 */
    private String sourceType;
    /** 批次处理阶段，区分暂存、校验失败、应用成功、驳回、撤销和冲突。 */
    private String status;
    /** 本次暂存的原始变更行数。 */
    private Integer totalCount;
    /** 拟新增的名单记录数。 */
    private Integer addCount;
    /** 拟更新的名单记录数。 */
    private Integer updateCount;
    /** 拟删除的名单记录数。 */
    private Integer deleteCount;
    /** 校验时识别出的重复行数。 */
    private Integer duplicateCount;
    /** 未通过行级校验的记录数。 */
    private Integer invalidCount;
    /** 规范化批次内容 SHA-256。 */
    private String contentDigest;
    /** 审批申请 ID。 */
    private Long approvalRequestId;
    /** 创建名单变更批次的操作人。 */
    private String createdBy;
    /** 将已批准变更应用到名单库的操作人。 */
    private String appliedBy;
    /** 应用时间。 */
    private LocalDateTime appliedTime;
    /** 终止或失败说明。 */
    private String terminalMessage;

    /** 名单变更批次的创建时间。 */
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;

    /** 名单变更批次最近一次更新的时间。 */
    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updateTime;
}
