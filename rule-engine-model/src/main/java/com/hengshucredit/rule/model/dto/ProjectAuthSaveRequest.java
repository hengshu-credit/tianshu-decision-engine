package com.hengshucredit.rule.model.dto;

import lombok.Data;

import java.util.List;

/** 创建或修改项目、机构鉴权配置。长期凭据按鉴权方式填写，项目访问范围与管理归属分别设置。 */
@Data
public class ProjectAuthSaveRequest {
    /** 鉴权配置主键，新增时可为空。 */
    private Long id;
    /** 独立机构凭据的调用机构主键。 */
    private Long institutionId;
    /** 调用机构的展示名称。 */
    private String institutionName;
    /** 是否允许本凭据通过 SFTP 交件。 */
    private Boolean sftpEnabled;
    /** 机构凭据的管理归属项目，单独指定此值不授予执行权。 */
    private Long managementProjectId;
    /** 机构执行范围，GLOBAL_ONLY 只含全局，SELECTED 额外允许指定项目，ALL 允许全部启用项目。 */
    private String projectAccessMode;
    /** SELECTED 模式下单独授权的项目主键列表。 */
    private List<Long> accessProjectIds;
    /** 用于识别该鉴权配置的编码。 */
    private String authCode;
    /** 鉴权配置的展示名称。 */
    private String authName;
    /** 长期凭据的鉴权方式。 */
    private String authType;
    /** 由鉴权方式决定的登录名或签名标识，编辑时留空沿用原值。 */
    private String identifier;
    /** 新增或替换时提供的凭据原文，编辑时留空保留已有值。 */
    private String secret;
    /** API Key 的传递位置，HEADER 为请求头，QUERY 为查询参数。 */
    private String placement;
    /** 携带 API Key 的请求头名或查询参数名。 */
    private String parameterName;
    /** 访问白名单、请求速率、并发及超时限制 JSON。 */
    private String accessPolicyJson;
    /** 访问日志写入方式，1 表示异步，0 表示同步。 */
    private Integer asyncAccessLogEnabled;
    /** 临时令牌自签发起的正常有效秒数。 */
    private Integer tokenTtlSeconds;
    /** 正常到期后仍可使用临时令牌的宽限秒数。 */
    private Integer tokenGraceSeconds;
    /** 凭据启用状态，1 启用，0 停用。 */
    private Integer status;
}
