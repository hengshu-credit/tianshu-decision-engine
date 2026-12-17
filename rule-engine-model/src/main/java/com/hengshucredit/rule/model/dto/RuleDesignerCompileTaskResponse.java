package com.hengshucredit.rule.model.dto;

import lombok.Data;

/**
 * 一次后台任务的状态快照。时间字段为 Unix 毫秒，尚未发生的阶段为 0。
 * <p>按 taskId 查询 PENDING 或 RUNNING 的任务。FAILED 时读 errorMessage，
 * SUCCEEDED 时读 result 中的编译结论和预检报告。
 */
@Data
public class RuleDesignerCompileTaskResponse {
    private String taskId;
    private String status;
    private RuleDesignerCompileResponse result;
    private String errorMessage;
    private long submittedAt;
    private long startedAt;
    private long completedAt;
}
