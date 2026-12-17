package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.*;
import lombok.Data;
import java.time.LocalDateTime;

/** 规则的一个输入字段。按引用类型与主键解析来源，再应用缺失处理、字段校验和转换配置。 */
@Data
@TableName("rule_definition_input_field")
public class RuleDefinitionInputField {
    /** 规则输入字段配置主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 所属规则 ID。 */
    private Long definitionId;

    /** 引用资源的主键，必须与 refType 一起解析。 */
    private Long varId;

    /** 标识 varId 所属的资源类型，区分变量、常量、对象字段和模型。 */
    private String refType;

    /** 字段名称（原始名称） */
    private String fieldName;

    /** 字段中文名称。 */
    private String fieldLabel;

    /** 脚本中的引用名，原样保留配置，不自动转换命名格式。 */
    private String scriptName;

    /** 数据类型：STRING/NUMBER/INTEGER/DOUBLE/BOOLEAN/DATE */
    private String fieldType;

    /** 缺失值处理策略 */
    private String missingValue;

    /** 按缺失值策略为该规则输入提供的默认值。 */
    private String defaultValue;

    /** 从变量元数据取得的测试示例值，不写入规则输入字段表。 */
    @TableField(exist = false)
    private String exampleValue;

    /** 有效值列表（JSON数组） */
    private String validValues;

    /** 转换类型：NONE/NORMALIZE/DISCRETIZE/MAPVALUES/MINMAX */
    private String transformType;

    /** 转换参数。 */
    private String transformParams;

    /** 关联的字段校验规则 ID 列表（JSON 数组）。 */
    private String validationRuleIds;

    /** 是否由当前规则显式覆盖子规则校验：0-继承，1-当前规则覆盖（含显式清空）。 */
    private Integer validationOverride;

    /** 排序序号。 */
    private Integer sortOrder;
    /** 规则输入字段配置状态，0 表示停用，1 表示启用。 */
    private Integer status;

    /** 规则输入字段配置的创建时间。 */
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;
}
