package com.hengshucredit.rule.client.config;

import lombok.Data;

/**
 * 旧式客户端配置对象，保存服务地址、缓存容量和日志批量发送选项。新客户端通过 RuleEngineClient 的构建器装配。
 */
@Data
public class ClientConfig {
    private String serverUrl;
    private String appName = "default";
    private String redisHost;
    private int l1CacheMaxSize = 1000;
    private int httpTimeoutMs = 3000;
    private int logBatchSize = 50;
    private int logFlushIntervalMs = 5000;
    private boolean logReportEnabled = true;
}
