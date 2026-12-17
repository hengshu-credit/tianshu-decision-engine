package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** 一次项目或机构凭据的鉴权结果。区分直接认证、临时令牌有效期和宽限期，供排查访问失败。 */
@Data
@TableName("rule_auth_access_log")
public class RuleAuthAccessLog implements AccountOwnedRecord {
    /** 服务端记录的控制台账户 ID，历史归属不明时可为空。 */
    @com.baomidou.mybatisplus.annotation.TableField(fill = com.baomidou.mybatisplus.annotation.FieldFill.INSERT, updateStrategy = com.baomidou.mybatisplus.annotation.FieldStrategy.NEVER)
    private Long actorUserId;
    /** 调用鉴权日志主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 项目 ID。 */
    private Long projectId;
    /** 本次请求认证的调用机构 ID，非机构鉴权或认证失败时为空。 */
    private Long institutionId;
    /** 项目编码快照。 */
    private String projectCode;
    /** 鉴权配置 ID。 */
    private Long authId;
    /** 鉴权配置编码快照。 */
    private String authCode;
    /** 调用时采用的鉴权类型，区分长期凭据、临时令牌和全局签名。 */
    private String authType;
    /** 临时令牌 ID。 */
    private Long tokenId;
    /** 临时令牌编码快照。 */
    private String tokenCode;
    /** 鉴权阶段，DIRECT=长期凭据直接认证，VALID=临时令牌有效期，GRACE=临时令牌宽限期。 */
    private String authPhase;
    /** 本次请求使用的 HTTP 方法。 */
    private String requestMethod;
    /** 请求路径。 */
    private String requestUri;
    /** 请求 ID。 */
    private String requestId;
    /** 客户端 IP。 */
    private String clientIp;
    /** 本次鉴权是否通过，1 表示通过，0 表示失败。 */
    private Integer success;
    /** 失败原因。 */
    private String failureReason;
    /** 发生时间。 */
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;
}
