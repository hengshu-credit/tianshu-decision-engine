package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/** 单个外数接口的请求、鉴权、响应处理和调用策略。按数据源主键取得上级配置，调用时再应用接口级覆盖。 */
@Data
@TableName(value = "rule_external_api_config", autoResultMap = true)
public class RuleExternalApiConfig {
    /** 外数接口主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 外数数据源 ID。 */
    private Long datasourceId;
    /** 接口编码。 */
    private String apiCode;
    /** 接口名称。 */
    private String apiName;
    /** 本次请求使用的 HTTP 方法。 */
    private String requestMethod;
    /** 接口相对或完整地址。 */
    private String endpointUrl;
    /** 请求Content-Type，空表示不主动设置。 */
    private String contentType;
    /** 调用模式，SYNC=同步调用，ASYNC=异步提交后等待结果。 */
    private String requestMode;
    /** 请求数据对象 ID。 */
    private Long requestObjectId;
    /** 响应数据对象 ID。 */
    private Long responseObjectId;
    /** 请求头配置 JSON，通过专用类型处理器加密保存。 */
    @TableField(typeHandler = com.hengshucredit.rule.model.security.EncryptedJsonCredentialTypeHandler.class)
    private String headerConfig;
    /** 查询参数配置 JSON。 */
    private String queryConfig;
    /** 入参映射配置 JSON。 */
    private String requestMapping;
    /** 响应映射配置 JSON。 */
    private String responseMapping;
    /** V2 请求字段、响应分支、多步协议及测试样例；旧配置为空时沿用原协议。 */
    @TableField(updateStrategy = com.baomidou.mybatisplus.annotation.FieldStrategy.ALWAYS)
    private String executionConfig;
    /** 链路步骤只计入父调用，避免重复生成账单。 */
    @TableField(exist = false)
    private boolean billingSuppressed;
    /** 运行时分配的一次逻辑调用标识，用于关联重试和赋值记录。 */
    @TableField(exist = false)
    private String executionCallId;
    /** 请求体模板。 */
    private String bodyTemplate;
    /** 请求发送前 QLExpress 处理脚本。 */
    private String requestScript;
    /** 响应映射前 QLExpress 处理脚本。 */
    private String responseScript;
    /** API 请求/响应诊断报文留存策略 JSON；仅影响分析副本，不改变规则执行结果。 */
    private String payloadCaptureConfig;
    /** 接口级鉴权方式，INHERIT 继承数据源配置，NONE 表示无需鉴权。 */
    private String authMode;
    /** 接口鉴权及取令牌配置 JSON，持久化时加密。 */
    @TableField(typeHandler = com.hengshucredit.rule.model.security.EncryptedJsonCredentialTypeHandler.class)
    private String authApiConfig;
    /** 接口令牌缓存秒数。 */
    private Integer tokenCacheSeconds;
    /** 接口响应缓存秒数，0 表示不缓存。 */
    private Integer responseCacheSeconds;
    /** 缓存键组件配置 JSON，组件按顺序且必须全部有值。 */
    private String cacheKeyConfig;
    /** 请求成功响应条件树 JSON。 */
    private String successCondition;
    /** 响应异常判断条件树；命中后按 exceptionStrategy 处理。 */
    private String exceptionCondition;
    /** 调用超时时间毫秒。 */
    private Integer timeoutMs;
    /** 异步提交后轮询/回调等待预算；为空时使用服务端默认 30 秒。 */
    private Integer asyncTimeoutMs;
    /** 该 API 最大连接数。 */
    private Integer maxConnections;
    /** 单路由最大连接数。 */
    private Integer maxConnectionsPerRoute;
    /** 从 HTTP 连接池获取连接的等待上限，单位为毫秒。 */
    private Integer connectionRequestTimeoutMs;
    /** 建立上游连接的超时时间，单位为毫秒。 */
    private Integer connectTimeoutMs;
    /** 读取上游响应的超时时间，单位为毫秒。 */
    private Integer readTimeoutMs;
    /** 空闲连接清理秒数。 */
    private Integer idleConnectionTimeoutSeconds;
    /** 连接最大存活秒数。 */
    private Integer connectionTtlSeconds;
    /** API 每秒请求数限制。 */
    private BigDecimal qpsLimit;
    /** API 突发容量。 */
    private Integer burstCapacity;
    /** API 最大并发数。 */
    private Integer maxConcurrent;
    /** 等待并发许可的毫秒数。 */
    private Integer concurrentWaitTimeoutMs;
    /** 令牌提前刷新秒数。 */
    private Integer tokenRefreshAheadSeconds;
    /** 遇到未授权响应时是否强制刷新令牌，0=否，1=是。 */
    private Integer tokenRefreshOnUnauthorized;
    /** 令牌鉴权失败条件，空值按 HTTP 401 或403 判断。 */
    private String tokenFailureCondition;
    /** 是否记录令牌动作日志，0=否，1=是。 */
    private Integer tokenLogEnabled;
    /** 重试次数。 */
    private Integer retryCount;
    /** 是否允许对 POST/PUT/PATCH/DELETE 等非幂等方法自动重试。 */
    private Integer retryNonIdempotent;
    /** 重试间隔毫秒。 */
    private Integer retryIntervalMs;
    /** 允许重试的 HTTP 状态码列表，逗号分隔，默认 502=网关错误、503=服务不可用、504=网关超时。 */
    private String retryStatusCodes;
    /** 连接异常时是否重试，0=否，1=是。 */
    private Integer retryOnConnectionError;
    /** 请求超时时是否重试，0=否，1=是。 */
    private Integer retryOnTimeout;
    /** 业务响应重试条件树 JSON。 */
    private String retryCondition;
    /** 重试退避倍数。 */
    private BigDecimal retryBackoffMultiplier;
    /** 退避后两次重试的最大间隔，单位为毫秒。 */
    private Integer retryMaxIntervalMs;
    /** 是否启用熔断，0=否，1=是。 */
    private Integer circuitBreakerEnabled;
    /** 熔断失败率百分比。 */
    private Integer circuitFailureRate;
    /** 熔断最小调用数。 */
    private Integer circuitMinCalls;
    /** 熔断滑动窗口大小。 */
    private Integer circuitWindowSize;
    /** 熔断打开秒数。 */
    private Integer circuitOpenSeconds;
    /** 半开探测调用数。 */
    private Integer circuitHalfOpenCalls;
    /** 异常处理策略，FAIL_FAST=立即失败，RETURN_DEFAULT=返回默认值，IGNORE=忽略异常，USE_CACHE=使用可用缓存。 */
    private String exceptionStrategy;
    /** 兜底返回值 JSON。 */
    private String fallbackValue;
    /** 响应缓存最大条数。 */
    private Integer responseCacheMaxSize;
    /** 单条响应缓存最大字节数。 */
    private Integer responseCacheMaxBytes;
    /** 是否启用 Redis 二级响应缓存，0=否，1=是。 */
    private Integer responseCacheRedisEnabled;
    /** 允许使用过期缓存的秒数。 */
    private Integer staleCacheSeconds;
    /** 异步结果获取方式，POLL=轮询，CALLBACK=回调。 */
    private String asyncResultMode;
    /** 异步轮询配置 JSON。 */
    private String asyncPollConfig;
    /** 异步回调配置 JSON，持久化时加密。 */
    @TableField(typeHandler = com.hengshucredit.rule.model.security.EncryptedJsonCredentialTypeHandler.class)
    private String asyncCallbackConfig;
    /** 异步回调地址。 */
    private String asyncCallbackUrl;
    /** 异步结果提取路径。 */
    private String asyncResultPath;
    /** 计费项目编码。 */
    private String billingItemCode;
    /** 计费条件 JSON，空表示正常计费。 */
    private String billingCondition;
    /** 单次调用价格。 */
    private BigDecimal unitPrice;
    /** 外数接口的业务说明。 */
    private String description;
    /** API 调用测试样例 JSON。 */
    private String testSampleParams;
    /** 资源状态，-1 表示已逻辑删除，0 表示停用，1 表示启用。 */
    private Integer status;
    /** 查询时补充的所属数据源名称。 */
    @TableField(exist = false)
    private String datasourceName;
    /** 查询时补充的所属数据源编码。 */
    @TableField(exist = false)
    private String datasourceCode;
    /** 从所属数据源取得的项目主键，用于判断访问范围。 */
    @TableField(exist = false)
    private Long ownerProjectId;
    /** 所属数据源的全局或项目作用域。 */
    @TableField(exist = false)
    private String ownerScope;
    /** 外数接口的创建时间。 */
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;
    /** 外数接口最近一次更新的时间。 */
    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updateTime;
}
