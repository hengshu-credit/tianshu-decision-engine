package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.*;
import lombok.Data;

import java.time.LocalDateTime;

/** 数据对象下的字段定义，与 {@link RuleVariable} 分表存储。通过父字段主键还原层级，用引用模式区分复用结构和实际取值。 */
@Data
@TableName("rule_data_object_field")
public class RuleDataObjectField {
    /** 对象字段主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 所属项目ID，0表示全局 */
    private Long projectId;
    /** 作用域：GLOBAL-全局，PROJECT-项目级 */
    private String scope;
    /** 所属数据对象 ID。 */
    private Long objectId;
    /** 原始对象字段名，保留输入的大小写和命名格式。 */
    private String varCode;
    /** 字段中文名称。 */
    private String varLabel;
    /** 脚本引用名称，原样保留用户配置，不自动转换大小写或命名格式。 */
    private String scriptName;
    /** 取值的数据类型，决定标量转换和对象、列表等结构的解析方式。 */
    private String varType;
    /** 对象子字段绑定的测试生成规则主键，空值使用自动匹配。 */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private Long mockRuleId;
    /** 测试输入生成方式，可自动生成、取固定值、指定 Mock 规则、绑定用例或关闭生成。 */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String exampleMode;
    /** 绑定测试用例的资源类型、用例主键与输入值 JSON Pointer 路径。 */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String exampleCaseBinding;
    /** 测试输入使用的固定示例值，保留配置文本和数字精度。 */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String exampleValue;
    /** API 响应或数据库首行结果中的字段取值路径。为空时使用字段编码。 */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String sourcePath;
    /** 对象子字段独立覆盖 API 开放入参的配置。 */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String sourceConfig;
    /** 是否显式记录字段结果供历史统计，0=否，1=是。 */
    private Boolean recordResult;
    /** 所引用对象的编码快照，实际关联使用 refObjectId。 */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String refObjectCode;
    /** 引用的数据对象主键，按 rule_data_object.id 关联。 */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private Long refObjectId;
    /** 字段值直接引用的变量 ID（指向 rule_variable.id） */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private Long refVariableId;
    /** VALUE：缺失时引用取值；STRUCTURE：仅复用定义，不解析来源。旧配置默认 VALUE。 */
    private String referenceMode;
    /** 发布快照中的有效对象取值策略，不作为字段表列持久化。 */
    @TableField(exist = false)
    private Boolean lazyReference;
    /** 制品运行时携带的对象来源快照，不落库。 */
    @TableField(exist = false)
    private String objectSourceType;
    /** 制品中附带的所属对象来源配置，供运行时解析。 */
    @TableField(exist = false)
    private String objectSourceContent;
    /** 运行时快照中的对象脚本名，供组装嵌套字段路径。 */
    @TableField(exist = false)
    private String objectScriptName;
    /** 运行时快照中的原始对象编码。 */
    @TableField(exist = false)
    private String objectCode;

    /**
     * 判断解析字段时是否需要从关联变量取值。仅复用结构的字段跳过变量取值。
     *
     * @return 已绑定变量且引用模式不是 STRUCTURE 时为 true，旧配置默认按值引用
     */
    public boolean referencesValue() {
        return refVariableId != null && !"STRUCTURE".equals(referenceMode);
    }
    /** 泛型类型（LIST 类型字段的元素类型，如 OBJECT / STRING / NUMBER） */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String genericType;
    /** 同一对象内的父字段主键，顶层字段留空。 */
    private Long parentFieldId;
    /** 排序序号。 */
    private Integer sortOrder;
    /** 对象字段状态，0 表示停用，1 表示启用。 */
    private Integer status;
    /** 对象字段的创建时间。 */
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;
    /** 对象字段最近一次更新的时间。 */
    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updateTime;
}
