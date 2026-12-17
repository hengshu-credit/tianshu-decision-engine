package com.hengshucredit.rule.model.dto;

import lombok.Data;
import java.util.List;

/** 表达式试算返回的业务值和执行信息。由 {@link com.hengshucredit.rule.model.ApiResponse} 提取执行状态，业务结果为 false 仍可能执行成功。 */
@Data
public class RuleExecuteResult implements com.hengshucredit.rule.model.PlatformOutcome {
    /** 表达式计算得到的业务值，允许为布尔值或结构化结果。 */
    private Object result;
    /** 表达式是否成功完成计算。 */
    private boolean success;
    /** 试算失败时的具体说明。 */
    private String errorMessage;
    /** 本次试算耗时，单位为毫秒。 */
    private Long executeTimeMs;
    /** 已采集的计算轨迹，便于定位表达式步骤。 */
    private List<Object> traces;

    /**
     * 读取试算对应的平台码。
     *
     * @return 执行成功或规则失败的六位标准码
     */
    public String getCode() { return platformStatus().code(); }
    /**
     * 读取试算状态的固定提示。
     *
     * @return 平台字典中与本次状态对应的中文描述
     */
    public String getMessage() { return platformStatus().message(); }
    /**
     * 读取试算失败的具体原因。
     *
     * @return 本次错误说明，成功时为 null
     */
    public String getDetail() { return platformDetail(); }
    /**
     * 按试算是否完成选择统一响应状态，不解析业务返回值。
     *
     * @return 试算成功时为 SUCCESS，失败时为 RESULT_ERROR
     */
    @Override public com.hengshucredit.rule.model.PlatformCode platformStatus() {
        return success ? com.hengshucredit.rule.model.PlatformCode.SUCCESS : com.hengshucredit.rule.model.PlatformCode.RESULT_ERROR;
    }
    /**
     * 将试算错误提供给统一响应的详情字段。
     *
     * @return 失败时的错误信息，成功时为 null
     */
    @Override public String platformDetail() { return success ? null : errorMessage; }
}
