package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** SFTP 连接池与远端文件访问配置。敏感字段由治理层和凭据处理器保护，借用连接时按配置校验主机身份。 */
@Data
@TableName(value = "rule_sftp_datasource", autoResultMap = true)
public class RuleSftpDatasource {
    /** SFTP 数据源主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 所属项目 ID，0 表示全局。 */
    private Long projectId;
    /** 作用范围，GLOBAL=全局，PROJECT=项目级。 */
    private String scope;
    /** SFTP 数据源编码。 */
    private String datasourceCode;
    /** SFTP 数据源名称。 */
    private String datasourceName;
    /** 连接方式，DIRECT=直连，PROXY=通过代理连接。 */
    private String connectionMode;
    /** SFTP 主机。 */
    private String host;
    /** SFTP 端口。 */
    private Integer port;
    /** 远端根目录。 */
    private String basePath;
    /** SFTP 用户名。 */
    private String username;
    /** 远端 SFTP 账户密码，持久化时加密。 */
    @TableField(typeHandler = com.hengshucredit.rule.model.security.EncryptedCredentialTypeHandler.class)
    private String password;
    /** 远端认证使用的 SSH 私钥，持久化时加密。 */
    @TableField(typeHandler = com.hengshucredit.rule.model.security.EncryptedCredentialTypeHandler.class)
    private String privateKey;
    /** 用于解锁私钥的口令，持久化时加密。 */
    @TableField(typeHandler = com.hengshucredit.rule.model.security.EncryptedCredentialTypeHandler.class)
    private String passphrase;
    /** 已知远程主机指纹清单，用于服务器身份校验。 */
    @TableField(typeHandler = com.hengshucredit.rule.model.security.EncryptedCredentialTypeHandler.class)
    private String knownHosts;
    /** 是否校验远程主机指纹，0=否，1=是。 */
    private Boolean strictHostKeyChecking;
    /** 连接超时毫秒。 */
    private Integer connectTimeoutMs;
    /** 会话超时毫秒。 */
    private Integer sessionTimeoutMs;
    /** Socket 超时毫秒。 */
    private Integer socketTimeoutMs;
    /** 最大连接数。 */
    private Integer maxPoolSize;
    /** 最小空闲连接数。 */
    private Integer minIdle;
    /** 借用连接超时毫秒。 */
    private Integer borrowTimeoutMs;
    /** 空闲连接超时毫秒。 */
    private Integer idleTimeoutMs;
    /** 单文件最大读取字节数。 */
    private Integer maxFileSizeBytes;
    /** 文件名编码。 */
    private String fileNameEncoding;
    /** JSch 扩展配置 JSON。 */
    private String extraConfig;
    /** SFTP 数据源的业务说明。 */
    private String description;
    /** 资源状态，-1 表示已逻辑删除，0 表示停用，1 表示启用。 */
    private Integer status;
    /** 查询时补充的所属项目名称，展示用，不写入本表。 */
    @TableField(exist = false)
    private String projectName;
    /** 编辑页按凭据字段名读取已有值标记，避免返回凭据原文。 */
    @TableField(exist = false)
    private java.util.Map<String, Boolean> configuredSecrets;
    /** 用户显式要求清除的凭据字段名，空白输入本身不表示清除。 */
    @TableField(exist = false)
    private java.util.List<String> clearCredentials;
    /** SFTP 数据源的创建时间。 */
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;
    /** SFTP 数据源最近一次更新的时间。 */
    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updateTime;
}
