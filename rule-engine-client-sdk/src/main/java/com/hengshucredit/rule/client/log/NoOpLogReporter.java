package com.hengshucredit.rule.client.log;

import com.hengshucredit.rule.model.entity.RuleExecutionLog;
import java.util.List;

/**
 * 关闭日志或委托服务端执行时使用的空实现，避免本机重复发送执行记录。
 */
public class NoOpLogReporter implements ExecutionLogReporter {
    /**
     * 在禁用上报或使用服务端执行时忽略本机日志。
     *
     * @param logs 无需由本机发送的执行记录
     */
    @Override
    public void report(List<RuleExecutionLog> logs) {
        // intentionally empty
    }
}
