package com.hengshucredit.rule.model.dto;

import com.hengshucredit.rule.model.entity.RuleVariable;
import lombok.Data;

import java.util.Map;

/** 用编辑中的变量配置和测试参数预览来源取值。可在保存前核对输入映射和返回结果。 */
@Data
public class VariableSourcePreviewRequest {
    /** 当前编辑的变量及其来源配置。 */
    private RuleVariable variable;
    /** 解析该来源需要的测试输入，以原始字段名为键。 */
    private Map<String, Object> params;
}
