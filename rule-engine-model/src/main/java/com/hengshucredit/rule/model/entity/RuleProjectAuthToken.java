package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** 由长期鉴权配置签发的临时访问令牌。认证时检查撤销状态、有效期和宽限期，再回查来源鉴权配置。 */
@Data
@TableName("rule_project_auth_token")
public class RuleProjectAuthToken {
    /** 临时访问令牌主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 签发凭据所属项目 ID，机构令牌通过来源鉴权 ID 确定归属。 */
    private Long projectId;
    /** 来源鉴权配置 ID。 */
    private Long authId;
    /** 令牌展示编码。 */
    private String tokenCode;
    /** 令牌定位摘要。 */
    private String lookupKey;
    /** 令牌密文。 */
    private String tokenCiphertext;
    /** 签发时间。 */
    private LocalDateTime issuedTime;
    /** 正常到期时间。 */
    private LocalDateTime expireTime;
    /** 宽限截止时间。 */
    private LocalDateTime graceExpireTime;
    /** 最后使用时间。 */
    private LocalDateTime lastUsedTime;
    /** 撤销时间。 */
    private LocalDateTime revokedTime;
    /** 令牌撤销状态，1 表示未撤销，仍需按有效期和宽限时间确认可用性。 */
    private Integer status;
    /** 临时访问令牌的创建时间。 */
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;
    /** 临时访问令牌最近一次更新的时间。 */
    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updateTime;
}
