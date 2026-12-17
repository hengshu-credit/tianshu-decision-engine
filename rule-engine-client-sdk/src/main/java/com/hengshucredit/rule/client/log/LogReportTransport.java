package com.hengshucredit.rule.client.log;

/**
 * 本机执行日志的传输方式。HTTP 为默认通道，选择 Kafka 时需要相应上报器。
 */
public enum LogReportTransport {
    HTTP,
    KAFKA
}
