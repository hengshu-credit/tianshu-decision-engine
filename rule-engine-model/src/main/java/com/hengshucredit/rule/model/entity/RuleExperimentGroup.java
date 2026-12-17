package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/** 实验中的一条候选路由。组类型决定参与的阶段，规则主键与版本选择共同确定命中后的执行内容。 */
@Data
@TableName("rule_experiment_group")
public class RuleExperimentGroup {
    /** 实验组主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 实验 ID。 */
    private Long experimentId;
    /** 实验内标识该分组的编码。 */
    private String groupCode;
    /** 路由配置和执行明细中展示的组名。 */
    private String groupName;
    /** 实验组类型，CHAMPION=冠军组，CHALLENGER=挑战组，TEST=测试组。 */
    private String groupType;
    /** 执行规则定义 ID。 */
    private Long ruleId;
    /** 规则版本选择，LATEST=最新发布版本，FIXED=指定业务版本。 */
    private String versionMode;
    /** 规则业务版本绑定 ID。 */
    private Long versionBindingId;
    /** 执行规则编码。 */
    private String ruleCode;
    /** 比例分流权重。 */
    private BigDecimal trafficRatio;
    /** 条件分流返回值。 */
    private String conditionValue;
    /** 条件分流命中表达式。 */
    private String conditionExpression;
    /** 可视化条件配置 JSON。 */
    private String conditionConfig;
    /** 测试组是否实际调用外数接口，0=否，1=是。 */
    private Integer invokeExternalSource;
    /** 实验组状态，0 表示停用，1 表示启用。 */
    private Integer status;
    /** 实验内各组的排列顺序。 */
    private Integer sortOrder;

    /** 实验组的创建时间。 */
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;

    /** 实验组最近一次更新的时间。 */
    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updateTime;
}
