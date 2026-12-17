package com.hengshucredit.rule.model.dto;

import lombok.Data;

import java.time.LocalDateTime;

/** 临时令牌的管理视图。结合撤销时间和宽限截止时间判断令牌阶段，普通列表使用脱敏值。 */
@Data
public class ProjectAuthTokenDTO {
    /** 令牌记录主键，用于查询和撤销。 */
    private Long id;
    /** 令牌所属项目，机构令牌通过来源凭据确认归属。 */
    private Long projectId;
    /** 签发此令牌的长期鉴权配置主键。 */
    private Long authId;
    /** 供审计和检索的令牌展示编码。 */
    private String tokenCode;
    /** 仅完整查询返回的临时令牌原文。 */
    private String accessToken;
    /** 列表展示的脱敏令牌值。 */
    private String tokenMasked;
    /** 签发时间。 */
    private LocalDateTime issuedTime;
    /** 正常有效期截止时间。 */
    private LocalDateTime expireTime;
    /** 宽限期截止时间。 */
    private LocalDateTime graceExpireTime;
    /** 最近一次使用该令牌的时间。 */
    private LocalDateTime lastUsedTime;
    /** 被主动撤销的时间，未撤销时为空。 */
    private LocalDateTime revokedTime;
    /** 撤销标记，0 已撤销，1 未撤销，时效另按截止时间判断。 */
    private Integer status;
}
