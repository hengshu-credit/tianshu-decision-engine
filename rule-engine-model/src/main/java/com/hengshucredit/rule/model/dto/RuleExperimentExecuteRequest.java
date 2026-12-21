package com.hengshucredit.rule.model.dto;

import lombok.Data;

import java.time.LocalDateTime;
import java.util.Map;

/** 指定分流实验的请求参数。路由可使用请求键保持分组一致，选取历史配置时同时传入版本主键。 */
@Data
public class RuleExperimentExecuteRequest {
    /** 实验路由和分组规则共用的业务输入。 */
    private Map<String, Object> params;
    /** 本次请求的分流键，可按实验配置从参数中解析。 */
    private String requestKey;
    /** 传入各分组的请求发生时间。 */
    private LocalDateTime requestTime;
    /** 用于标记实验调用来源的应用名。 */
    private String clientAppName;
    /** HTTP 执行选项，缺省为 ORIGINAL_ONLY，独立于 params 和实验业务键。 */
    private String externalRecoveryMode;
    /** 实验配置选择方式，LATEST 使用最新配置，FIXED 指定历史版本。 */
    private String versionMode;
    /** FIXED 模式下指定的实验配置版本主键。 */
    private Long versionId;
}
