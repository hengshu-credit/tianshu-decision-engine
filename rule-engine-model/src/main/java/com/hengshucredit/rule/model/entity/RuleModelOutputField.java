package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.*;
import lombok.Data;
import java.time.LocalDateTime;

/** 模型输出到引擎字段或路径的映射。按类型与主键解析目标，分类概率输出还需对应类别标签。 */
@Data
@TableName("rule_model_output_field")
public class RuleModelOutputField {
    /** 模型输出字段配置主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 所属模型 ID。 */
    private Long modelId;

    /** 引用资源的主键，必须与 refType 一起解析。 */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private Long varId;

    /** 标识 varId 所属的资源类型，区分变量、常量、对象字段和模型。 */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String refType;

    /** 字段名称（输出变量名）。 */
    private String fieldName;
    /** 字段中文名称。 */
    private String fieldLabel;

    /** 脚本中的引用名（对应变量，用于关联引擎变量） */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String scriptName;

    /** 字段类型：STRING/NUMBER/INTEGER/DOUBLE/PROBABILITY/VECTOR */
    private String fieldType;
    /** 是否显式记录字段结果供历史统计，0=否，1=是。 */
    private Boolean recordResult;

    /** 对应的目标变量名。 */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String targetField;

    /** 统一 Operand JSON：模型输出写入的引擎字段/路径 */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String targetOperand;
    /** 模型内部输出特征名。 */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String featureName;

    /** 函数转换 Operand；顶层必须是 FUNCTION */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String transformOperand;

    /** 是否概率输出：0-否，1-是 */
    private Integer isProbability;

    /** 类别标签（概率输出时指定） */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String category;

    /** 排序序号。 */
    private Integer sortOrder;

    /** 模型输出字段配置的创建时间。 */
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;
}
