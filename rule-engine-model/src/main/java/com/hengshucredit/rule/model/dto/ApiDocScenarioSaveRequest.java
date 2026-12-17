package com.hengshucredit.rule.model.dto;

import lombok.Data;

/** 新增或修改规则测试场景。请求和响应均提交完整对象文本，服务端按响应内容提取平台码及业务码。 */
@Data
public class ApiDocScenarioSaveRequest {
    /** 同一规则下唯一的场景名称。 */
    private String scenarioName;
    /** 本场景覆盖的业务条件和预期行为。 */
    private String description;
    /** 完整请求对象的 JSON 原文。 */
    private String requestJson;
    /** 完整响应对象的 JSON 原文。 */
    private String responseJson;
    /** 版本化预期配置；更新时未提供则保留已有配置，显式 NONE 表示不校验。 */
    private String expectationJson;
    /** 响应来源，MANUAL 表示手填，EXECUTED 表示来自执行记录。 */
    private String responseSource;
    /** 从响应中提取业务码的字段路径。 */
    private String businessCodePath;
    /** 文档收录标记，1 为收录，默认 0。 */
    private Integer includeInDoc;
    /** 场景在规则下的展示顺序。 */
    private Integer sortOrder;
    /** 场景启用标记，1 为启用，0 为停用。 */
    private Integer status;
}
