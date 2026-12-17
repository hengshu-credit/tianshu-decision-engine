package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** 供应商的访问地址与默认鉴权。下属外数接口按数据源主键关联，可继承或覆盖鉴权方式。 */
@Data
@TableName(value = "rule_external_datasource", autoResultMap = true)
public class RuleExternalDatasource {
    /** 外数数据源主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 所属项目 ID，0 表示全局。 */
    private Long projectId;
    /** 作用范围，GLOBAL=全局，PROJECT=项目级。 */
    private String scope;
    /** 外数数据源编码。 */
    private String datasourceCode;
    /** 外数数据源名称。 */
    private String datasourceName;
    /** 第三方服务提供方。 */
    private String providerName;
    /** 协议类型，HTTP=超文本传输，HTTPS=加密超文本传输，RULE_ENGINE=规则引擎接口。 */
    private String protocol;
    /** 基础地址。 */
    private String baseUrl;
    /** 下属接口选择继承时采用的默认鉴权方式。 */
    private String authType;
    /** 数据源级鉴权配置 JSON，经凭据处理器加密落库。 */
    @TableField(typeHandler = com.hengshucredit.rule.model.security.EncryptedJsonCredentialTypeHandler.class)
    private String authConfig;
    /** 令牌缓存秒数，0 表示不缓存。 */
    private Integer tokenCacheSeconds;
    /** 外数数据源的业务说明。 */
    private String description;
    /** 资源状态，-1 表示已逻辑删除，0 表示停用，1 表示启用。 */
    private Integer status;
    /** 查询时补充的所属项目名称，展示用，不写入本表。 */
    @TableField(exist = false)
    private String projectName;
    /** 外数数据源的创建时间。 */
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;
    /** 外数数据源最近一次更新的时间。 */
    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updateTime;
}
