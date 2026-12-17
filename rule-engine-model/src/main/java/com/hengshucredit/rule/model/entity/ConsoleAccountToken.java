package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** 邮箱验证、密码重置和账户恢复共用的一次性令牌记录。消费时同时检查用途、有效期和消费时间。 */
@Data
@TableName("console_account_token")
public class ConsoleAccountToken {
    /** 一次性账户令牌主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 控制台账户 ID。 */
    private Long userId;
    /** 令牌用途，EMAIL_VERIFY=邮箱验证，PASSWORD_RESET=密码重置，ADMIN_RECOVERY=服务器签发的超管恢复码，REGISTRATION_VERIFY=自主注册激活验证。 */
    private String purpose;
    /** 令牌 SHA-256 摘要。 */
    private String tokenHash;
    /** 签发时的邮箱，防止链接验证其他邮箱。 */
    private String targetEmail;
    /** 过期时间。 */
    private LocalDateTime expiresAt;
    /** 消费时间。 */
    private LocalDateTime consumedAt;
    /** 请求 IP。 */
    private String requestIp;
    /** 一次性账户令牌的创建时间。 */
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;
}
