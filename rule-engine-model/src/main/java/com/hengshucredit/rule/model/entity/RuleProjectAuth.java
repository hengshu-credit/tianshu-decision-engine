package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** 项目或机构的长期鉴权配置。通过定位摘要检索凭据，认证后再按所属主体、授权项目和访问策略限制使用范围。 */
@Data
@TableName("rule_project_auth")
public class RuleProjectAuth {
    /** 鉴权配置主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 项目凭据的归属项目 ID，独立机构凭据为空。 */
    private Long projectId;
    /** 全局调用机构标识，普通项目凭据为空。 */
    private Long institutionId;
    /** 本凭据是否同时允许 SFTP 交件，1=开通，0=关闭。 */
    private Boolean sftpEnabled;
    /** 系统给 API Key 分配的 SSH 登录别名，使用原凭据标识时为空。 */
    private String sftpLogin;
    /** 已开通 SFTP 的登录名定位摘要，按原始大小写和完整字节计算。 */
    @TableField(updateStrategy = com.baomidou.mybatisplus.annotation.FieldStrategy.ALWAYS)
    private String sftpLoginHash;
    /** 机构凭据可选的管理归属项目，不授予该项目的执行权限。 */
    private Long managementProjectId;
    /** 全局项目凭据的执行范围，GLOBAL_ONLY=仅全局资源，SELECTED=全局及指定项目，ALL=全局及全部启用项目。 */
    private String projectAccessMode;
    /** 仅用于 SFTP 密码认证的加盐单向验证值。 */
    @TableField(updateStrategy = com.baomidou.mybatisplus.annotation.FieldStrategy.ALWAYS)
    @lombok.ToString.Exclude
    private String sftpPasswordHash;
    /** SFTP 授权修订号，撤权或轮换后令旧会话失效。 */
    private Long sftpRevision;
    /** 鉴权配置编码。 */
    private String authCode;
    /** 鉴权配置名称。 */
    private String authName;
    /** 长期凭据类型，区分历史访问令牌、API Key、Basic 和 HMAC 签名。 */
    private String authType;
    /** 凭据定位摘要。 */
    private String lookupKey;
    /** 凭据标识密文。 */
    private String identifierCiphertext;
    /** 凭据密文。 */
    private String secretCiphertext;
    /** 非敏感鉴权配置。 */
    private String configJson;
    /** IP/Host、QPS、并发和总超时策略。 */
    private String accessPolicyJson;
    /** 是否异步记录访问日志，0=否，1=是。 */
    private Integer asyncAccessLogEnabled;
    /** 临时令牌有效秒数。 */
    private Integer tokenTtlSeconds;
    /** 临时令牌宽限秒数。 */
    private Integer tokenGraceSeconds;
    /** 鉴权配置状态，0 表示停用，1 表示启用。 */
    private Integer status;
    /** 鉴权配置的创建时间。 */
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;
    /** 鉴权配置最近一次更新的时间。 */
    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updateTime;

    /**
     * 向服务端 SFTP 认证逻辑提供密码校验值。该属性标记为 JavaBeans 临时属性，避免作为普通展示字段。
     *
     * @return SFTP 密码的加盐摘要，未配置时可为空
     */
    @java.beans.Transient
    public String getSftpPasswordHash() { return sftpPasswordHash; }
}
