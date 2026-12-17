package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** 名单记录一次变更后的内容快照。对照相邻日志查看变化，规则触发的动作还可按任务和追踪号回查。 */
@Data
@TableName("rule_list_record_log")
public class RuleListRecordLog implements AccountOwnedRecord {
    /** 服务端记录的控制台账户 ID，历史归属不明时可为空。 */
    @com.baomidou.mybatisplus.annotation.TableField(fill = com.baomidou.mybatisplus.annotation.FieldFill.INSERT, updateStrategy = com.baomidou.mybatisplus.annotation.FieldStrategy.NEVER)
    private Long actorUserId;
    /** 名单变更日志主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 名单库 ID。 */
    private Long listId;
    /** 名单记录 ID。 */
    private Long recordId;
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
    /** 名单变更操作，ADD=新增，UPDATE=修改，DELETE=删除。 */
    private String operation;
    /** 执行本次名单变更的操作人。 */
    private String operator;
    /** 规则名单动作任务 ID。 */
    private String taskId;
    /** 规则名单动作来源快照，含触发规则 ID 与追踪 ID、实验组及根规则执行结果。 */
    private String actionSource;
    /** 规则根追踪 ID。 */
    private String rootTraceId;
    /** 规则编码。 */
    private String ruleCode;
    /** 规则版本。 */
    private String ruleVersion;
    /** 规则修订 ID。 */
    private String revisionId;
    /** 规则制品摘要。 */
    private String artifactDigest;

    /** 查询时对照同一记录的前一份快照生成的变更说明。 */
    @TableField(exist = false)
    private String changeContent;

    /** 操作时间。 */
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;
}
