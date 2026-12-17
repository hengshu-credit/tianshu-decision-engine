package com.hengshucredit.rule.model.dto;

import lombok.Data;

/**
 * 一次后台任务的状态快照。时间字段为 Unix 毫秒，尚未发生的阶段为 0。
 * <p>按 taskId 查询 PENDING 或 RUNNING 的任务。FAILED 时读 errorMessage，
 * SUCCEEDED 时读 result 中的编译结论和预检报告。
 */
@Data
public class RuleDesignerCompileTaskResponse {
    /** 轮询编译进度或保存时复用结果的任务标识。 */
    private String taskId;
    /** 后台任务阶段，SUCCEEDED 仅表示任务完成，编译是否通过见 result。 */
    private String status;
    /** 正常完成后可读取的编译结果及预检报告。 */
    private RuleDesignerCompileResponse result;
    /** 后台任务本身失败时的原因。 */
    private String errorMessage;
    /** 任务提交时的 Unix 毫秒时间戳。 */
    private long submittedAt;
    /** 开始处理时的 Unix 毫秒时间戳，尚未开始为 0。 */
    private long startedAt;
    /** 任务结束时的 Unix 毫秒时间戳，尚未结束为 0。 */
    private long completedAt;
}
