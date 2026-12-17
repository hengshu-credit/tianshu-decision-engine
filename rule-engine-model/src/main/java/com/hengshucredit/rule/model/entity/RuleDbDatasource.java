package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** 外部数据库的连接池配置。直连或经 SSH 隧道建立连接，凭据列由专用类型处理器加解密，编辑页只需回传变更意图。 */
@Data
@TableName(value = "rule_db_datasource", autoResultMap = true)
public class RuleDbDatasource {
    /** 数据库数据源主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 所属项目 ID，0 表示全局。 */
    private Long projectId;
    /** 作用范围，GLOBAL=全局，PROJECT=项目级。 */
    private String scope;
    /** 数据库数据源编码。 */
    private String datasourceCode;
    /** 数据库数据源名称。 */
    private String datasourceName;
    /** 目标数据库类型，用于选择 JDBC 驱动与连接参数。 */
    private String dbType;
    /** 连接方式，DIRECT-直连，SSH_TUNNEL-SSH 隧道。 */
    private String connectionMode;
    /** 数据库主机（用于表单生成 JDBC URL 和 SSH 远端转发）。 */
    private String host;
    /** 数据库端口。 */
    private Integer port;
    /** 数据库名/服务名。 */
    private String databaseName;
    /** JDBC 扩展参数，不含前导问号。 */
    private String jdbcParams;
    /** JDBC 驱动类。 */
    private String driverClassName;
    /** JDBC 连接串。 */
    private String jdbcUrl;
    /** 连接目标数据库的登录用户。 */
    private String username;
    /** 数据库登录密码，写入凭据列时加密。 */
    @TableField(typeHandler = com.hengshucredit.rule.model.security.EncryptedCredentialTypeHandler.class)
    private String password;
    /** SSH 堡垒机主机。 */
    private String sshHost;
    /** SSH 堡垒机端口。 */
    private Integer sshPort;
    /** SSH 用户名。 */
    private String sshUsername;
    /** SSH 隧道登录密码，写入凭据列时加密。 */
    @TableField(typeHandler = com.hengshucredit.rule.model.security.EncryptedCredentialTypeHandler.class)
    private String sshPassword;
    /** 建立 SSH 隧道用的私钥原文，持久化时加密。 */
    @TableField(typeHandler = com.hengshucredit.rule.model.security.EncryptedCredentialTypeHandler.class)
    private String sshPrivateKey;
    /** 解锁 SSH 私钥的口令，持久化时加密。 */
    @TableField(typeHandler = com.hengshucredit.rule.model.security.EncryptedCredentialTypeHandler.class)
    private String sshPassphrase;
    /** SSH 连接超时时间毫秒。 */
    private Integer sshTimeoutMs;
    /** 最大连接数。 */
    private Integer maxPoolSize;
    /** 最小空闲连接数。 */
    private Integer minIdle;
    /** 从连接池获取连接的最长等待时间，单位为毫秒。 */
    private Integer connectionTimeoutMs;
    /** 空闲超时时间毫秒。 */
    private Integer idleTimeoutMs;
    /** 连接校验 SQL。 */
    private String validationQuery;
    /** 数据库数据源的业务说明。 */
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
    /** 数据库数据源的创建时间。 */
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;
    /** 数据库数据源最近一次更新的时间。 */
    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updateTime;
}
