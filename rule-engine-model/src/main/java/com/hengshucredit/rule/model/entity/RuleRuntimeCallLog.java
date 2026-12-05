package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("rule_runtime_call_log")
public class RuleRuntimeCallLog implements AccountOwnedRecord {
    @com.baomidou.mybatisplus.annotation.TableField(fill = com.baomidou.mybatisplus.annotation.FieldFill.INSERT, updateStrategy = com.baomidou.mybatisplus.annotation.FieldStrategy.NEVER)
    private Long actorUserId;
    @TableId(type = IdType.AUTO)
    private Long id;
    private String traceId;
    /** 一次逻辑外数调用的稳定关联 ID；重试 attempt 共用。 */
    private String callId;
    private String ruleTraceId;
    private String rootTraceId;
    /** 本次逻辑调用的受管 API 字段结果快照，重试尝试日志不参与统计。 */
    private String historyFields;
    private String moduleType;
    private String actionType;
    private Long projectId;
    private String projectCode;
    private Long datasourceId;
    private String requestId;
    private Long targetRefId;
    private String targetCode;
    private String targetName;
    /** 模型执行归因字段；其它模块保持为空。 */
    private Integer modelVersion;
    private String modelDigest;
    private String modelFormat;
    private String modelExecutionDigest;
    private String modelEnvDigest;
    private String configurationDigest;
    private String configuredProvider;
    private String effectiveProvider;
    private String executionStatus;
    private Integer success;
    private Integer requestSuccess;
    private Integer found;
    private Integer providerRequest;
    private String cacheStatus;
    private String cacheKey;
    private Integer attemptNo;
    private String circuitState;
    private String tokenCacheStatus;
    private String requestMethod;
    private String requestUrl;
    private String requestHeaders;
    private String requestParams;
    private String requestBody;
    /** 原始请求体，不做字段脱敏；仅通过受控 payload 查询接口返回。 */
    private String rawRequestBody;
    /** 原始请求留存策略的来源、解密和字段排除结果。 */
    private String rawRequestMetadata;
    /** 供应商实际收到的原始请求体，永远不被解密/裁剪副本覆盖。 */
    private String originalRequestBody;
    /** 外数调用阶段链路JSON，仅保存脱敏后的分析副本。 */
    private String traceSteps;
    private Integer responseStatus;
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

    public String getOriginalRequestBody() {
        return originalRequestBody == null && (esBodyAliases & 1) != 0 ? rawRequestBody : originalRequestBody;
    }

    public String getOriginalResponseBody() {
        return originalResponseBody == null && (esBodyAliases & 2) != 0 ? rawResponseBody : originalResponseBody;
    }
    private String errorType;
    private String errorMessage;
    private Long costTimeMs;
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;
}
