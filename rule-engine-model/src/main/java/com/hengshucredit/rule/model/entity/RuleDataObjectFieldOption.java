package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

/** 对象字段的独立枚举项，与 {@link RuleVariableOption} 分表存储。取值按字段主键和选项值确定，标签供展示。 */
@Data
@TableName("rule_data_object_field_option")
public class RuleDataObjectFieldOption {
    /** 对象字段选项主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 所属对象字段 ID。 */
    private Long fieldId;
    /** 实际用于比较或传参的候选值。 */
    private String optionValue;
    /** 选择该值时向用户展示的说明。 */
    private String optionLabel;
    /** 排序序号。 */
    private Integer sortOrder;
}
