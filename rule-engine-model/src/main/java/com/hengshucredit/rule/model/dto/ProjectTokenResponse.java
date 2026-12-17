package com.hengshucredit.rule.model.dto;

import lombok.Data;

import java.time.LocalDateTime;

/** 通过长期凭据换取临时令牌的响应。调用方使用签发值发起请求，并在到期前安排刷新。 */
@Data
public class ProjectTokenResponse {
    /** 后续接口调用所需的临时令牌原文。 */
    private String accessToken;
    /** 后续请求携带令牌时使用的认证方案。 */
    private String tokenType;
    /** 用于日志查询的令牌编码。 */
    private String tokenCode;
    /** 签发令牌所属项目的编码。 */
    private String projectCode;
    /** 签发时使用的长期鉴权配置编码。 */
    private String authCode;
    /** 用于换取临时令牌的鉴权方式。 */
    private String authType;
    /** 临时令牌的签发时刻。 */
    private LocalDateTime issuedAt;
    /** 正常有效期的截止时刻。 */
    private LocalDateTime expiresAt;
    /** 宽限期的截止时刻。 */
    private LocalDateTime graceExpiresAt;
    /** 签发到正常到期的总秒数。 */
    private Integer expiresInSeconds;
    /** 签发至宽限截止的总秒数，包含正常有效期。 */
    private Integer graceExpiresInSeconds;
}
