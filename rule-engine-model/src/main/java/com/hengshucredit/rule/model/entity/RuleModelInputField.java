package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.*;
import lombok.Data;
import java.math.BigDecimal;
import java.time.LocalDateTime;

/** 模型输入特征到引擎取值表达式的映射。按模型原始字段名提供输入，源值为空时可使用默认表达式。 */
@Data
@TableName("rule_model_input_field")
public class RuleModelInputField {
    /** 模型输入字段配置主键。 */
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

    /** 字段名称（原始名称） */
    private String fieldName;
    /** 字段中文名称。 */
    private String fieldLabel;
    /** 脚本引用名称，原样保留用户配置，不自动转换大小写或命名格式。 */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String scriptName;

    /** 数据类型：STRING/NUMBER/INTEGER/DOUBLE/BOOLEAN/DATE */
    private String fieldType;

    /** 数据用途类型：CONTINUOUS-连续/CATEGORICAL-类别/ORDINAL-有序 */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String dataType;

    /** 该模型特征缺失时使用的固定默认值。 */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String defaultValue;

    /** 统一 Operand JSON：模型字段从哪个引擎字段/路径取值 */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String sourceOperand;

    /** 统一 Operand JSON：源值为空时使用的阈值、路径或引用 */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String defaultOperand;

    /** 有效值列表（JSON数组） */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String validValues;

    /** 模型内部特征名称（如XGBoost的f0） */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String featureName;

    /** 预处理类型：NONE/NORMALIZE/DISCRETIZE/MAPVALUES/MINMAX */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String transformType;
    /** 预处理参数。 */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String transformParams;

    /** 特征重要性得分。 */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private BigDecimal importanceScore;
    /** 排序序号。 */
    private Integer sortOrder;
    /** 模型输入字段配置状态，0 表示停用，1 表示启用。 */
    private Integer status;

    /** 模型输入字段配置的创建时间。 */
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;
}
