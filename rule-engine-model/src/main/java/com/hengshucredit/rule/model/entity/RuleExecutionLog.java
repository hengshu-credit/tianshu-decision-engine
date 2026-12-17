package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.*;
import lombok.Data;
import java.time.LocalDateTime;

/** 规则一次执行尝试的日志。按根追踪号和尝试序号还原恢复过程，按执行时的项目、修订与制品核对归属。 */
@Data
@TableName("rule_execution_log")
public class RuleExecutionLog implements AccountOwnedRecord {
    /** 服务端记录的控制台账户 ID，历史归属不明时可为空。 */
    @com.baomidou.mybatisplus.annotation.TableField(fill = com.baomidou.mybatisplus.annotation.FieldFill.INSERT, updateStrategy = com.baomidou.mybatisplus.annotation.FieldStrategy.NEVER)
    private Long actorUserId;
    /** 规则执行日志主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 全局唯一追踪 ID。 */
    private String traceId;
    /** 根规则 ID 快照。 */
    private Long rootRuleId;
    /** 执行项目 ID 快照。 */
    private Long executionProjectId;
    /** 根请求开始时间。 */
    private LocalDateTime startedAt;
    /** 按执行时字段 ID 保存的请求入参和显式开启记录的结果，不按名称回填旧日志。 */
    private String historyFields;
    /** 规则编码。 */
    private String ruleCode;
    /** 项目编码。 */
    private String projectCode;
    /** 此次执行实际选用的规则业务版本号。 */
    private Integer ruleVersion;
    /** 规则修订标识。 */
    private Long revisionId;
    /** 决策制品的 SHA-256 摘要。 */
    private String artifactDigest;
    /** 逻辑执行恢复尝试次数。 */
    private Integer attemptNo;
    /** 规则的设计器类型，用于选择对应的编译器和展示方式。 */
    private String modelType;
    /** 执行来源，SERVER=服务端执行，CLIENT=客户端本地执行。 */
    private String source;
    /** 客户端应用名称。 */
    private String clientAppName;
    /** 客户端 IP。 */
    private String clientIp;
    /** 鉴权配置 ID。 */
    private Long authId;
    /** 鉴权配置编码快照。 */
    private String authCode;
    /** 调用时采用的鉴权类型，区分长期凭据、临时令牌和全局签名。 */
    private String authType;
    /** 临时令牌 ID。 */
    private Long tokenId;
    /** 临时令牌编码快照。 */
    private String tokenCode;
    /** 鉴权阶段，DIRECT=长期凭据直接认证，VALID=临时令牌有效期，GRACE=临时令牌宽限期。 */
    private String authPhase;
    /** 输入参数（JSON）。 */
    private String inputParams;
    /** 输出结果（JSON）。 */
    private String outputResult;
    /** 表达式追踪树（JSON）。 */
    private String traceInfo;
    /** 摘要列表中标识是否存在可读取的追踪正文。 */
    @TableField(exist = false)
    private Boolean traceAvailable;
    /** 从轨迹中提取的规则集统计摘要，随查询结果传递。 */
    @TableField(exist = false)
    private String ruleSetStatsJson;
    /** 统计提取状态，READY=已生成，NO_TRACE=无追踪，INVALID=追踪无效，TRUNCATED=追踪已截断，空值表示待提取。 */
    private String ruleSetStatsStatus;
    /** 统计提取格式版本，NULL 待补齐。 */
    private Integer ruleSetStatsVersion;
    /** 执行是否成功，0=否，1=是。 */
    private Integer success;
    /** 规则执行日志中保存的失败原因。 */
    private String errorMessage;
    /** 本次执行尝试的耗时，单位为毫秒。 */
    private Long executeTimeMs;
    /** 执行时间。 */
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;
}
