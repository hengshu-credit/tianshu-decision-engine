package com.hengshucredit.rule.client.log;

import com.hengshucredit.rule.model.entity.RuleExecutionLog;
import java.util.List;

/**
 * SDK 本机执行日志的上报契约，提供批次接收和可选的启动、关闭操作。
 */
public interface ExecutionLogReporter extends AutoCloseable {
    /**
     * 在客户端开始上报前初始化资源，无需准备的实现可沿用空操作。
     */
    default void start() {
        // Most external reporters are managed by their owning container.
    }

    /**
     * 将本次收集的执行记录交给具体上报通道。
     *
     * @param logs 待上报的规则执行日志批次
     */
    void report(List<RuleExecutionLog> logs);

    /**
     * 在客户端关闭时释放上报资源，无资源的实现可沿用空操作。
     */
    @Override
    default void close() {
        // Most external reporters do not own resources. HTTP overrides this to flush its queue.
    }
}
