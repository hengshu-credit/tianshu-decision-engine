package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.*;
import lombok.Data;
import java.time.LocalDateTime;

/** 引擎变量和常量的定义。按主键引用，运行时按来源解析取值，系统常量身份以数据库标记为准。 */
@Data
@TableName("rule_variable")
public class RuleVariable {
    /** 引擎变量主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 仅安装脚本和内置目录可以指定系统来源；更新保留数据库原标记。 */
    @TableField(updateStrategy = FieldStrategy.NEVER)
    private Boolean builtIn;

    /** 所属项目ID，0表示全局 */
    private Long projectId;
    /** 作用域：GLOBAL-全局，PROJECT-项目级 */
    private String scope;
    /** 变量编码。 */
    private String varCode;
    /** 变量中文名称。 */
    private String varLabel;
    /** 脚本中的引用名，原样保留配置，不自动转换命名格式。 */
    private String scriptName;
    /** 取值的数据类型，决定标量转换和对象、列表等结构的解析方式。 */
    private String varType;
    /** 变量绑定的测试生成规则主键，空值使用自动匹配。 */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private Long mockRuleId;
    /** 测试输入生成方式，可自动生成、取固定值、指定 Mock 规则、绑定用例或关闭生成。 */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String exampleMode;
    /** 绑定测试用例的资源类型、用例主键与输入值 JSON Pointer 路径。 */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String exampleCaseBinding;
    /** 取值来源，区分请求输入、常量、计算、衍生和外部数据等路径。 */
    private String varSource;
    /** 由系统初始化脚本标记；业务写入不能修改此身份。 */
    @TableField(insertStrategy = FieldStrategy.NEVER, updateStrategy = FieldStrategy.NEVER)
    private Boolean systemConstant;
    /** API/DB 等外部来源的绑定配置JSON */
    private String sourceConfig;
    /** 显式记录运行结果，供后续进件的历史衍生统计使用。 */
    private Boolean recordResult;
    /** 默认值（常量必填，可为较长 JSON）。 */
    private String defaultValue;
    /** 取值范围描述。 */
    private String valueRange;
    /** 测试输入的固定示例值，支持结构化对象和数组。 */
    private String exampleValue;
    /** 变量说明。 */
    private String description;
    /** 排序序号。 */
    private Integer sortOrder;
    /** 资源状态，-1 表示已逻辑删除，0 表示停用，1 表示启用。 */
    private Integer status;
    /** 所属项目名称（非DB字段，查询时由Service层填充） */
    @TableField(exist = false)
    private String projectName;
    /** 引擎变量的创建时间。 */
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;
    /** 引擎变量最近一次更新的时间。 */
    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updateTime;
}
