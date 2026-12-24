package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.*;
import lombok.Data;
import java.time.LocalDateTime;

/** 结构化数据的对象定义。按对象主键加载子字段和来源，脚本引用名留空时读取原始对象编码。 */
@Data
@TableName("rule_data_object")
public class RuleDataObject {
    /** 数据对象主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 仅安装脚本和内置目录可以指定系统来源；更新保留数据库原标记。 */
    @TableField(updateStrategy = FieldStrategy.NEVER)
    private Boolean builtIn;

    /** 所属项目ID，0表示全局 */
    private Long projectId;
    /** 作用域：GLOBAL-全局，PROJECT-项目级 */
    private String scope;
    /** 对象编码（Java 类名/JSON 键名）。 */
    private String objectCode;
    /** 对象中文名称。 */
    private String objectLabel;

    @com.baomidou.mybatisplus.annotation.TableField(updateStrategy = com.baomidou.mybatisplus.annotation.FieldStrategy.ALWAYS)
    private String description;
    /** 脚本中的对象引用名，未指定时使用原样的对象编码。 */
    private String scriptName;
    /**
     * 读取构造脚本引用时使用的名称。回退取值仅作用于读取，不回写字段。
     *
     * @return 显式配置的脚本名，空白或未配置时返回原始对象编码
     */
    public String getScriptName() {
        return scriptName == null || scriptName.isBlank() ? objectCode : scriptName;
    }

    /** 对象用途，INPUT=输入，OUTPUT=输出，INOUT=输入及输出。 */
    private String objectType;
    /** 数据对象整体绑定的测试生成规则主键，空值使用自动匹配。 */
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
    /** 仅引用型叶子字段可按需取值；默认关闭。 */
    private Boolean lazyLoadReferences;
    /** 来源类型，JAVA=实体类导入，JSON=结构导入，DDL=建表语句导入，API=外数接口，DB=数据库，MANUAL=手工维护。 */
    private String sourceType;
    /** 导入时保存的原始定义，使用外数或数据库来源时承载对应来源配置。 */
    private String sourceContent;
    /** 父对象 ID（嵌套对象）。 */
    private Long parentObjectId;
    /** 资源状态，-1 表示已逻辑删除，0 表示停用，1 表示启用。 */
    private Integer status;
    /** 数据对象的创建时间。 */
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;
    /** 数据对象最近一次更新的时间。 */
    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updateTime;
}
