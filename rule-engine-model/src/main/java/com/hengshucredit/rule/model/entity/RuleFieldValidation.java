package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** 可复用的字段校验规则。输入字段按校验主键绑定，校验器按类型解释配置值，失败时返回配置的提示。 */
@Data
@TableName("rule_field_validation")
public class RuleFieldValidation {
    /** 字段校验规则主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 所属项目 ID，0 表示全局。 */
    private Long projectId;
    /** 作用范围，GLOBAL=全局，PROJECT=项目级。 */
    private String scope;
    /** 校验编码。 */
    private String validationCode;
    /** 校验名称。 */
    private String validationName;
    /** 校验器类型，决定按必填、正则、数值、长度或集合约束解释校验值。 */
    private String validationType;
    /** 所选校验器使用的阈值、正则表达式或候选集合。 */
    private String validationValue;
    /** 校验失败提示。 */
    private String errorMessage;
    /** 字段校验规则的业务说明。 */
    private String description;
    /** 资源状态，-1 表示已逻辑删除，0 表示停用，1 表示启用。 */
    private Integer status;

    /** 查询时补充的所属项目名称，展示用，不写入本表。 */
    @TableField(exist = false)
    private String projectName;

    /** 由服务端标记是否属于内置校验项。 */
    @TableField(exist = false)
    private Boolean builtIn;

    /** 字段校验规则的创建时间。 */
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;

    /** 字段校验规则最近一次更新的时间。 */
    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updateTime;
}
