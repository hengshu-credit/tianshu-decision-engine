package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** 外数、数据库、名单、文件和模型共用的调用记录。区分逻辑调用与上游尝试，原始报文只供受控查询。 */
@Data
@TableName("rule_runtime_call_log")
public class RuleRuntimeCallLog implements AccountOwnedRecord {
    /** 服务端记录的控制台账户 ID，历史归属不明时可为空。 */
    @com.baomidou.mybatisplus.annotation.TableField(fill = com.baomidou.mybatisplus.annotation.FieldFill.INSERT, updateStrategy = com.baomidou.mybatisplus.annotation.FieldStrategy.NEVER)
    private Long actorUserId;
    /** 运行时调用日志主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 全局唯一追踪 ID。 */
    private String traceId;
    /** 一次逻辑外数调用的稳定关联 ID；重试 attempt 共用。 */
    private String callId;
    /** 发起调用的规则追踪 ID。 */
    private String ruleTraceId;
    /** 根请求追踪 ID。 */
    private String rootTraceId;
    /** 本次逻辑调用的受管 API 字段结果快照，重试尝试日志不参与统计。 */
    private String historyFields;
    /** 调用模块，DATASOURCE=外数接口，DATABASE=数据库，SFTP=远程文件，LIST=名单，MODEL=模型。 */
    private String moduleType;
    /** 模块内的操作类型，外数接口用 API_INVOKE 表示逻辑调用，API_ATTEMPT 表示单次尝试。 */
    private String actionType;
    /** 项目 ID。 */
    private Long projectId;
    /** 项目编码。 */
    private String projectCode;
    /** 外数数据源 ID。 */
    private Long datasourceId;
    /** 调用方请求 ID。 */
    private String requestId;
    /** 目标配置 ID。 */
    private Long targetRefId;
    /** 目标编码。 */
    private String targetCode;
    /** 目标名称。 */
    private String targetName;
    /** 模型执行归因字段；其它模块保持为空。 */
    private Integer modelVersion;
    /** 模型文件摘要。 */
    private String modelDigest;
    /** 本次调用使用的冻结模型格式，历史未知值留空。 */
    private String modelFormat;
    /** 本次调用的 Python 不可变执行版本摘要。 */
    private String modelExecutionDigest;
    /** 本次调用的 Python 依赖环境内容摘要。 */
    private String modelEnvDigest;
    /** 模型配置摘要。 */
    private String configurationDigest;
    /** 配置的模型执行设备，CPU=处理器，CUDA=显卡加速。 */
    private String configuredProvider;
    /** 实际模型执行设备，CPU=处理器，CUDA=显卡加速，显卡失败时可能回退处理器。 */
    private String effectiveProvider;
    /** 模型执行状态，SUCCESS=成功，ERROR=错误，TIMEOUT=超时，THROTTLED=并发容量限制。 */
    private String executionStatus;
    /** 执行是否成功，0=否，1=是。 */
    private Integer success;
    /** 是否满足接口响应成功条件，0=否，1=是，空值表示未知或不适用。 */
    private Integer requestSuccess;
    /** 是否满足计费查得条件，0=否，1=是，空值表示未知或不适用。 */
    private Integer found;
    /** 是否实际向外部服务发起请求，0=否，1=是，空值表示未知或不适用。 */
    private Integer providerRequest;
    /** 响应缓存的命中、未命中、禁用、键不全、过期复用或刷新状态。 */
    private String cacheStatus;
    /** 脱敏后的缓存键摘要。 */
    private String cacheKey;
    /** 本次实际上游请求序号。 */
    private Integer attemptNo;
    /** 熔断状态，CLOSED=关闭，OPEN=熔断，HALF_OPEN=半开探测，DISABLED=未启用。 */
    private String circuitState;
    /** 本次取令牌的缓存层级、并发复用或刷新结果。 */
    private String tokenCacheStatus;
    /** HTTP 请求方法或 SQL、SFTP 等模块操作标识。 */
    private String requestMethod;
    /** 请求地址。 */
    private String requestUrl;
    /** 请求头 JSON（敏感值脱敏）。 */
    private String requestHeaders;
    /** 请求入参 JSON。 */
    private String requestParams;
    /** 请求体 JSON 或文本。 */
    private String requestBody;
    /** 原始请求体，不做字段脱敏；仅通过受控 payload 查询接口返回。 */
    private String rawRequestBody;
    /** 原始请求留存策略的来源、解密和字段排除结果。 */
    private String rawRequestMetadata;
    /** 供应商实际收到的原始请求体，永远不被解密/裁剪副本覆盖。 */
    private String originalRequestBody;
    /** 外数调用阶段链路JSON，仅保存脱敏后的分析副本。 */
    private String traceSteps;
    /** 响应状态码。 */
    private Integer responseStatus;
    /** 响应内容 JSON 或文本。 */
    private String responseBody;
    /** 上游原始响应体，不是 response script 或映射后的 body。 */
    private String rawResponseBody;
    /** 原始响应留存策略的来源、解密和字段排除结果。 */
    private String rawResponseMetadata;
    /** 供应商实际返回的原始响应体，永远不被解密/裁剪副本覆盖。 */
    private String originalResponseBody;
    /** 大报文逐字节相同后可共用一份受控原文；标志只由数据库投递确认语句写入。 */
    @TableField(insertStrategy = com.baomidou.mybatisplus.annotation.FieldStrategy.NEVER,
            updateStrategy = com.baomidou.mybatisplus.annotation.FieldStrategy.NEVER)
    @lombok.Getter(lombok.AccessLevel.NONE)
    @com.alibaba.fastjson.annotation.JSONField(serialize = false, deserialize = false)
    private int esBodyAliases;

    /**
     * 读取实际发送的请求原文。仅在原文列为空且别名标记的最低位为 1 时复用留存请求体。
     *
     * @return 可用的供应商请求原文，未留存时可为空
     */
    public String getOriginalRequestBody() {
        return originalRequestBody == null && (esBodyAliases & 1) != 0 ? rawRequestBody : originalRequestBody;
    }

    /**
     * 读取实际收到的响应原文。仅在原文列为空且别名标记的第二位为 1 时复用留存响应体。
     *
     * @return 可用的供应商响应原文，未留存时可为空
     */
    public String getOriginalResponseBody() {
        return originalResponseBody == null && (esBodyAliases & 2) != 0 ? rawResponseBody : originalResponseBody;
    }
    /** 异常类型。 */
    private String errorType;
    /** 运行时调用日志中保存的失败原因。 */
    private String errorMessage;
    /** 该次模块调用耗时，单位为毫秒。 */
    private Long costTimeMs;
    /** 发生时间。 */
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;
}
