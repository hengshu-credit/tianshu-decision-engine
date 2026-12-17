package com.hengshucredit.rule.model.dto;

import lombok.Data;

import java.time.LocalDateTime;
import java.util.Map;

/** 按追踪号查询的跨节点幂等执行状态。先看轮询建议，再读取完成结果或尚在等待的中间步骤。 */
@Data
public class RuleExecutionStatus {
    /** 查询和恢复执行共用的根追踪号。 */
    private String traceId;
    /** 服务端记录的当前执行阶段。 */
    private String status;
    /** 调用方轮询指引：PENDING / SUCCEEDED / FAILED / REVIEW。 */
    private String pollingDisposition;
    /** 同一追踪号下当前尝试的序号。 */
    private int attemptNo;
    /** 本次运行采用的规则修订主键。 */
    private Long revisionId;
    /** 可核对实际执行内容的决策制品摘要。 */
    private String artifactDigest;
    /** 已取得的执行结果，尚未完成时可为空。 */
    private RuleResult result;
    /** 未完成时返回脱敏的来源/步骤中间状态；完成时可为空。 */
    private Map<String, Object> intermediate;
    /** 执行失败或等待人工核对的原因。 */
    private String errorMessage;
    /** 该执行状态记录的保留截止时间。 */
    private LocalDateTime expireTime;
}
