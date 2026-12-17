package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.*;
import lombok.Data;

/** 变量的一个可选值。按变量主键加载并排序，业务取值使用原始值，界面显示对应标签。 */
@Data
@TableName("rule_variable_option")
public class RuleVariableOption {
    /** 变量枚举选项主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 所属变量 ID。 */
    private Long variableId;
    /** 实际用于比较或传参的候选值。 */
    private String optionValue;
    /** 选择该值时向用户展示的说明。 */
    private String optionLabel;
    /** 排序序号。 */
    private Integer sortOrder;
}
