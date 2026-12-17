package com.hengshucredit.rule.server.billing;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 同库后台增量汇总每个副本固定一条专用连接。配置超出保护范围时阻止误启动。
 *
 * @param pollMs 轮询间隔，单位为毫秒
 * @param batchSize 每批处理的记录数
 * @param maxBatches 每轮最多处理的批次数
 * @param timeoutSeconds 单次操作超时秒数
 * @param pauseActivePercent 触发暂停的连接占用百分比
 * @param backlogWarning 积压告警阈值
 * @param maxRetryMs 重试等待毫秒上限，不能小于轮询间隔
 */
@ConfigurationProperties(prefix = "rule-engine.billing.report")
public record BillingReportProperties(
        @DefaultValue("2000") int pollMs,
        @DefaultValue("500") int batchSize,
        @DefaultValue("10") int maxBatches,
        @DefaultValue("10") int timeoutSeconds,
        @DefaultValue("80") int pauseActivePercent,
        @DefaultValue("5000") int backlogWarning,
        @DefaultValue("60000") int maxRetryMs) {

    /**
     * 检查轮询、批量大小和限流参数，配置超出允许范围时拒绝启动。
     *
     * @param pollMs 轮询间隔，单位为毫秒
     * @param batchSize 每批处理的记录数
     * @param maxBatches 每轮最多处理的批次数
     * @param timeoutSeconds 单次操作超时秒数
     * @param pauseActivePercent 触发暂停的连接占用百分比
     * @param backlogWarning 积压告警阈值
     * @param maxRetryMs 重试等待毫秒上限，不能小于轮询间隔
     */
    public BillingReportProperties {
        range("poll-ms", pollMs, 500, 60000);
        range("batch-size", batchSize, 1, 1000);
        range("max-batches", maxBatches, 1, 20);
        range("timeout-seconds", timeoutSeconds, 1, 30);
        range("pause-active-percent", pauseActivePercent, 1, 100);
        range("backlog-warning", backlogWarning, 1, 20000);
        range("max-retry-ms", maxRetryMs, pollMs, 600000);
    }

    /**
     * 计算下一次后台汇总前的等待时长。调用入口见 {@code BillingReportWorker.poll}。
     *
     * @param failures 已连续失败的次数
     * @return 下一次后台汇总前的等待时长
     */
    long retryDelay(int failures) {
        return Math.min(maxRetryMs, (long) pollMs << Math.min(failures, 16));
    }

    /**
     * 检查汇总任务配置是否落在支持范围内。
     *
     * @param name 配置名称
     * @param value 待处理的数值
     * @param min 最小
     * @param max 最大
     */
    private static void range(String name, int value, int min, int max) {
        if (value < min || value > max)
            throw new IllegalArgumentException("rule-engine.billing.report." + name + " 应在 " + min + " 至 " + max + " 之间");
    }
}
