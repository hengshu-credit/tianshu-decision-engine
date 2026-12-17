package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** 登录、账户恢复和授权变更的安全审计事件。保留当时的账户名和目标标识，便于还原操作经过。 */
@Data
@TableName("console_security_audit_log")
public class ConsoleSecurityAuditLog {
    /** 账户安全审计记录主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 账户 ID。 */
    private Long userId;
    /** 账户名快照。 */
    private String username;
    /** 安全事件类型，区分登录、重置密码、授权和账户恢复等操作。 */
    private String action;
    /** 审计目标类型，CONSOLE_USER=控制台账户，CONSOLE_ROLE=控制台角色。 */
    private String targetType;
    /** 目标 ID。 */
    private String targetId;
    /** 与本次安全事件相关的补充信息 JSON。 */
    private String detailsJson;
    /** 客户端 IP。 */
    private String clientIp;
    /** 操作时间。 */
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;
}
