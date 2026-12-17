package com.hengshucredit.rule.model.dto;

import lombok.Data;

/** 批量校验中单条规则的结果。分别查看编译与试运行状态，通过规则主键定位要修复的定义。 */
@Data
public class RuleValidationResult {
    /** 被检查的规则定义主键。 */
    private Long definitionId;
    /** 批量校验时的规则编码。 */
    private String ruleCode;
    /** 便于定位异常的规则名称。 */
    private String ruleName;
    /** 决定编译方式的决策模型类型。 */
    private String modelType;
    /** 该规则是否成功编译。 */
    private boolean compileOk;
    /** 编译后的规则是否成功完成试运行。 */
    private boolean executeOk;
    /** 本条规则编译或试运行失败的原因。 */
    private String errorMsg;
}
