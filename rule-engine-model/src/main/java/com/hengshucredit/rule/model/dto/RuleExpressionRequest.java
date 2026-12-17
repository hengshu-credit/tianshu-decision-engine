package com.hengshucredit.rule.model.dto;

import lombok.Data;

import java.util.Map;

/** 表达式编译与测试请求；只作用于当前 Operand，不保存规则内容。 */
@Data
public class RuleExpressionRequest {
    /** 提供编译上下文的规则定义主键。 */
    private Long ruleId;
    /** 用于确定可引用资源范围的项目主键。 */
    private Long projectId;
    /** CURRENT 检查当前表达式直接引用，DEEP 继续解析依赖来源。 */
    private String resolutionMode;
    /** 要编译或试算的结构化表达式节点。 */
    private Map<String, Object> operand;
    /** 本次试算使用的字段值，按表达式引用路径提供。 */
    private Map<String, Object> params;
}
