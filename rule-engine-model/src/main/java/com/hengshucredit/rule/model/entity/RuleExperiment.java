package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;
import java.util.List;

/** 按比例或条件路由的分流实验。按实验主键加载分组，生产路由和测试路由分别配置。 */
@Data
@TableName("rule_experiment")
public class RuleExperiment {
    /** 分流实验主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 所属项目 ID。 */
    private Long projectId;
    /** 所属项目编码。 */
    private String projectCode;
    /** 实验编码。 */
    private String experimentCode;
    /** 实验名称。 */
    private String experimentName;
    /** 分流实验的业务说明。 */
    private String description;
    /** 生产分流方式，RATIO=按比例权重，CONDITION=按条件。 */
    private String routingMode;
    /** 生产分流异常策略，FALLBACK 执行兜底组，PAUSE 保留订单等待修复后恢复。 */
    private String routingErrorPolicy;
    /** 测试组分流方式，RATIO=按比例权重，CONDITION=按条件。 */
    private String testRoutingMode;
    /** 条件分流规则编码。 */
    private String conditionRuleCode;
    /** 请求唯一键路径或组合表达式 JSON。 */
    private String requestKeyPath;
    /** 输入字段校验绑定：稳定字段键（refType:refId 或 PATH:path）到规则 ID 数组。 */
    private String inputValidationConfig;
    /** 测试组是否互斥，0=否，1=是。 */
    private Integer testExclusive;
    /** 资源状态，-1 表示已逻辑删除，0 表示停用，1 表示启用。 */
    private Integer status;

    /** 分流实验的创建时间。 */
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;

    /** 分流实验最近一次更新的时间。 */
    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updateTime;

    /** 读取实验详情时组装的生产组和测试组，分组配置独立持久化。 */
    @TableField(exist = false)
    private List<RuleExperimentGroup> groups;
}
