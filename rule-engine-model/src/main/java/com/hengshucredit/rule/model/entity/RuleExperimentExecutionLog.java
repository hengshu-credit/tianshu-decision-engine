package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** 一次实验中某个生产组或测试组的执行记录。通过实验、外层请求和组规则的追踪号串联各阶段。 */
@Data
@TableName("rule_experiment_execution_log")
public class RuleExperimentExecutionLog implements AccountOwnedRecord {
    /** 服务端记录的控制台账户 ID，历史归属不明时可为空。 */
    @com.baomidou.mybatisplus.annotation.TableField(fill = com.baomidou.mybatisplus.annotation.FieldFill.INSERT, updateStrategy = com.baomidou.mybatisplus.annotation.FieldStrategy.NEVER)
    private Long actorUserId;
    /** 实验分组执行日志主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 本次分流实验追踪 ID。 */
    private String experimentTraceId;
    /** 外层规则根追踪 ID。 */
    private String rootTraceId;
    /** 实际执行组规则追踪 ID。 */
    private String childTraceId;
    /** 实验 ID。 */
    private Long experimentId;
    /** 本次实验执行时的项目标识，零为全局实验，历史归属未经确认时为空。 */
    private Long executionProjectId;
    /** 实验编码。 */
    private String experimentCode;
    /** 实验配置摘要。 */
    private String configDigest;
    /** 请求唯一键。 */
    private String requestKey;
    /** 实验执行阶段，PRODUCTION=生产组，TEST=测试组。 */
    private String stage;
    /** 实验组 ID。 */
    private Long groupId;
    /** 实验组编码。 */
    private String groupCode;
    /** 实验组名称。 */
    private String groupName;
    /** 实验组类型，CHAMPION=冠军组，CHALLENGER=挑战组，TEST=测试组。 */
    private String groupType;
    /** 执行规则编码。 */
    private String ruleCode;
    /** 分流原因。 */
    private String routeReason;
    /** 执行是否成功，0=否，1=是。 */
    private Integer success;
    /** 分流实验组解析后的完整输入参数 JSON。 */
    private String inputParams;
    /** 分流实验组的完整业务执行结果 JSON。 */
    private String outputResult;
    /** 执行轨迹。 */
    private String traceInfo;
    /** 实验分组执行日志中保存的失败原因。 */
    private String errorMessage;
    /** 执行耗时，单位毫秒。 */
    private Long executeTimeMs;

    /** 执行时间。 */
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;
}
