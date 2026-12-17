package com.hengshucredit.rule.model.dto;

import lombok.Data;

/** 在所选规则上运行测试场景。可通过场景主键加载已保存的报文和预期，本次显式提供的值优先。 */
@Data
public class ApiScenarioExecutionRequest {
    /** 要复用的已保存场景主键，临时试跑时可省略。 */
    private Long scenarioId;
    /** 本次测试的项目上下文，未指定时从请求报文读取。 */
    private Long projectId;
    /** 原始报文字符串避免客户端和JSON请求转换器先将大整数/小数舍入。 */
    private String requestJson;
    /** 本次覆盖使用的预期校验配置，未传时沿用场景配置。 */
    private String expectationJson;
    /** 本次比较的预期响应快照，省略时使用已保存响应。 */
    private String expectedResponseJson;
    /** 明确选择的规则测试来源，可指定修订或快照。 */
    private RuleTestExecutionSource executionSource;
}
