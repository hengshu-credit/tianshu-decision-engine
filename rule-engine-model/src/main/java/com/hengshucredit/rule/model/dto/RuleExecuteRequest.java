package com.hengshucredit.rule.model.dto;

import lombok.Data;
import java.util.Map;

/** 按规则编码组织业务入参和追踪选项。需要解析 HTTP 外层请求时参见 {@link com.hengshucredit.rule.model.RuleExecutionRequest}。 */
@Data
public class RuleExecuteRequest {
    /** 要调用的规则编码。 */
    private String ruleCode;
    /** 按规则原始输入字段名组织的业务参数。 */
    private Map<String, Object> params;
    /** 本次执行是否采集追踪信息。 */
    private boolean traceEnabled;
}
