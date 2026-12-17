package com.hengshucredit.rule.server.health;

import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 将 ONNX 模型预热状态映射为 Spring 健康指标，全部准备完成后才报告就绪。
 */
@Component
public class OnnxWarmupHealthIndicator implements HealthIndicator {

    private final OnnxWarmupStatus status;

    /**
     * 将 ONNX 预热进度接入应用健康检查。
     *
     * @param status 本节点 ONNX 模型预热状态
     */
    public OnnxWarmupHealthIndicator(OnnxWarmupStatus status) {
        this.status = status;
    }

    /**
     * 仅在 ONNX 预热完成且就绪时报告可用。
     *
     * @return 附带预热统计的 UP 或 OUT_OF_SERVICE 状态
     */
    @Override
    public Health health() {
        Map<String, Object> details = status.details();
        Health.Builder builder = status.getState() == OnnxWarmupState.READY
                ? Health.up() : Health.outOfService();
        return builder.withDetails(details).build();
    }
}
