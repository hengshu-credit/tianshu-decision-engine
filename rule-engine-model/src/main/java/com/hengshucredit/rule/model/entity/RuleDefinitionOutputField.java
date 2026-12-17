package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.*;
import lombok.Data;
import java.time.LocalDateTime;

/** 规则的一个输出字段。通过 refType 区分变量、对象和模型等来源，按对应资源表解释 varId。 */
@Data
@TableName("rule_definition_output_field")
public class RuleDefinitionOutputField {
    /** 规则输出字段配置主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 所属规则 ID。 */
    private Long definitionId;

    /** 引用资源的主键，必须与 refType 一起解析。 */
    private Long varId;

    /** 标识 varId 所属的资源类型，区分变量、常量、对象字段和模型。 */
    private String refType;

    /** 字段名称（输出变量名）。 */
    private String fieldName;

    /** 字段中文名称。 */
    private String fieldLabel;

    /** 脚本中的引用名，原样保留配置，不自动转换命名格式。 */
    private String scriptName;

    /** 字段类型：STRING/NUMBER/INTEGER/DOUBLE */
    private String fieldType;

    /** 转换方法：NONE/RENAME/SCALE/OHE */
    private String transformType;

    /** 转换参数。 */
    private String transformParams;

    /** 有效值列表（JSON数组，分类变量） */
    private String validValues;

    /** 排序序号。 */
    private Integer sortOrder;
    /** 规则输出字段配置状态，0 表示停用，1 表示启用。 */
    private Integer status;

    /** 规则输出字段配置的创建时间。 */
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;
}
