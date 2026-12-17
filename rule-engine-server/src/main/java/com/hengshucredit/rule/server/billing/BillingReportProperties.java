package com.hengshucredit.rule.server.billing;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** 同库后台增量汇总每个副本固定一条专用连接。配置超出保护范围时阻止误启动。 */
@ConfigurationProperties(prefix = "rule-engine.billing.report")
public record BillingReportProperties(
        @DefaultValue("2000") int pollMs,
        @DefaultValue("500") int batchSize,
        @DefaultValue("10") int maxBatches,
        @DefaultValue("10") int timeoutSeconds,
        @DefaultValue("80") int pauseActivePercent,
        @DefaultValue("5000") int backlogWarning,
        @DefaultValue("60000") int maxRetryMs) {

    public BillingReportProperties {
        range("poll-ms", pollMs, 500, 60000);
        range("batch-size", batchSize, 1, 1000);
        range("max-batches", maxBatches, 1, 20);
        range("timeout-seconds", timeoutSeconds, 1, 30);
        range("pause-active-percent", pauseActivePercent, 1, 100);
        range("backlog-warning", backlogWarning, 1, 20000);
        range("max-retry-ms", maxRetryMs, pollMs, 600000);
    }

    long retryDelay(int failures) {
        return Math.min(maxRetryMs, (long) pollMs << Math.min(failures, 16));
    }

    private static void range(String name, int value, int min, int max) {
        if (value < min || value > max)
            throw new IllegalArgumentException("rule-engine.billing.report." + name + " 应在 " + min + " 至 " + max + " 之间");
    }
}
