package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.*;
import lombok.Data;
import java.time.LocalDateTime;

/** 引擎可调用的函数定义。按实现类型选择脚本、Java 类或 Spring Bean，绑定原生方法时还需服务端校验。 */
@Data
@TableName("rule_function")
public class RuleFunction {
    /** 函数定义主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 仅安装脚本和内置目录可以指定系统来源；更新保留数据库原标记。 */
    @TableField(updateStrategy = FieldStrategy.NEVER)
    private Boolean builtIn;

    /** 所属项目ID，0表示全局 */
    private Long projectId;
    /** 作用域：GLOBAL-全局，PROJECT-项目级 */
    private String scope;
    /** 函数编码（QLExpress 中的函数名）。 */
    private String funcCode;
    /** 函数中文名称。 */
    private String funcName;
    /** 函数说明。 */
    private String description;
    /** 按调用顺序保存的参数定义 JSON，包含名称、类型和展示标签。 */
    private String paramsJson;
    /** 调用结果的声明类型，ANY 允许任意返回类型。 */
    private String returnType;
    /** 实现方式，SCRIPT-QLExpress 脚本/JAVA-Java 类/BEAN-Spring Bean。 */
    private String implType;
    /** QLExpress 实现脚本（SCRIPT 类型）。 */
    private String implScript;
    /** Java 实现类全限定名（JAVA 类型）。 */
    private String implClass;
    /** Java 类或 Spring Bean 上要绑定的目标方法，按配置签名解析。 */
    private String implMethod;
    /** Spring Bean 名称（BEAN 类型时指定） */
    private String implBeanName;
    /** 资源状态，-1 表示已逻辑删除，0 表示停用，1 表示启用。 */
    private Integer status;
    /** 所属项目名称（非DB字段，查询时由Service层填充） */
    @TableField(exist = false)
    private String projectName;
    /** 所属项目编码（非DB字段，客户端同步时用于项目级函数路由） */
    @TableField(exist = false)
    private String projectCode;
    /** 函数定义的创建时间。 */
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;
    /** 函数定义最近一次更新的时间。 */
    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updateTime;
}
