package com.hengshucredit.rule.server.health;

import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 根据生产规则预热结果报告当前服务副本的可用性，并附带本轮预热摘要。
 */
@Component("ruleWarmup")
public class RuleWarmupHealthIndicator implements HealthIndicator {
    private final RuleWarmupStatus status;

    /**
     * 将生产规则预热状态接入应用健康检查。
     *
     * @param status 本节点规则预热状态
     */
    public RuleWarmupHealthIndicator(RuleWarmupStatus status) {
        this.status = status;
    }

    /**
     * 根据规则准备阶段决定本副本是否可对外服务。
     *
     * @return 仅 READY 时为 UP，并包含本轮统计
     */
    @Override
    public Health health() {
        Map<String, Object> details = status.details();
        Health.Builder builder = status.getState() == RuleWarmupState.READY
                ? Health.up() : Health.outOfService();
        return builder.withDetails(details).build();
    }
}
