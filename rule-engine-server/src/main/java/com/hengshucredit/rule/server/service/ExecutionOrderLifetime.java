package com.hengshucredit.rule.server.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** 接单时间使用数据库时钟。续租、重新领取和服务重启均不能延长自动处理期限。 */
@Component
final class ExecutionOrderLifetime {
    static final int DEFAULT_SECONDS = 86400;
    static final ExecutionOrderLifetime DEFAULT = new ExecutionOrderLifetime(DEFAULT_SECONDS);
    static final String RECLAIMABLE = " AND status NOT IN ('FAILED_FINAL','OUTCOME_UNKNOWN')";
    static final String STOPPED_PARENT = "EXISTS (SELECT 1 FROM rule_experiment_execution_state parent WHERE "
            + "parent.experiment_trace_id=JSON_UNQUOTE(JSON_EXTRACT(rule_execution_state.dispatch_json,'$.parentExperimentTrace')) "
            + "AND parent.status IN ('FAILED_FINAL','OUTCOME_UNKNOWN'))";
    private final int seconds;
    private final int receiptRetentionSeconds;

    /**
     * 使用默认配置完成执行订单生命周期的初始化。
     *
     * @param seconds 时间长度，单位为秒
     */
    ExecutionOrderLifetime(int seconds) { this(seconds, 691200); }

    /**
     * 初始化执行订单生命周期的运行参数。
     *
     * @param seconds 时间长度，单位为秒
     * @param receiptRetentionSeconds 回执保留，单位为秒
     */
    @org.springframework.beans.factory.annotation.Autowired
    ExecutionOrderLifetime(@Value("${rule-engine.execution-recovery.max-age-seconds:86400}") int seconds,
                           @Value("${rule-engine.execution-recovery.http-receipt-retention-seconds:691200}") int receiptRetentionSeconds) {
        if (seconds < 1) throw new IllegalArgumentException("订单最长自动处理时间必须大于零");
        if (receiptRetentionSeconds < 691200) throw new IllegalArgumentException("HTTP 回执至少保留八天，以覆盖客户端七天投递期限");
        this.seconds = seconds;
        this.receiptRetentionSeconds = receiptRetentionSeconds;
    }

    /**
     * 构造按接单时间限制自动恢复期限的条件。
     *
     * @return 按数据库时钟计算截止时间的SQL表达式
     */
    String cutoff() { return "TIMESTAMPADD(SECOND,-" + seconds + ",NOW(6))"; }
    /**
     * 确定HTTP回执应保留到何时。
     *
     * @return 回执保留截止时间表达式
     */
    String receiptDeadline() { return "TIMESTAMPADD(SECOND," + receiptRetentionSeconds + ",NOW(6))"; }
    /**
     * 为已绑定订单的回执计算续期条件。调用入口见 {@code RuleExecutionStateService.finish}。
     *
     * @return 延长已关联回执保留期限的SQL片段
     */
    String renewBoundReceipt() {
        return "http_receipt_until=IF(http_receipt_until IS NULL,NULL,GREATEST(http_receipt_until," + receiptDeadline() + "))";
    }

    // 历史同步执行没有接单上下文，仍按原租约及手工恢复契约处理。
    /**
     * 检查订单是否仍处于允许自动处理的时间窗。
     *
     * @return 限制自动恢复窗口的SQL条件
     */
    String withinWindow() { return " AND (dispatch_json IS NULL OR create_time>" + cutoff() + ")"; }

    /**
     * 判断订单租约是否仍有效。
     *
     * @return 筛选有效租约的SQL条件
     */
    String liveLease() { return " AND status='RUNNING' AND lease_until>NOW(6)" + withinWindow(); }
}
