package com.hengshucredit.rule.server.consumer;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;

/** 固定结果标签，不将项目、trace 或消息正文写入指标。 */
public class KafkaLogMetrics {
    private final MeterRegistry registry;

    /**
     * 绑定日志消费计数器的注册表。
     *
     * @param registry 应用指标注册入口
     */
    public KafkaLogMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    /**
     * 对指定消费结果累计一条记录。
     *
     * @param outcome 处理结论标签，如 accepted、retry 或 duplicate
     */
    public void increment(String outcome) {
        Counter.builder("rule.engine.kafka.log.records").tag("outcome", outcome).register(registry).increment();
    }
}
