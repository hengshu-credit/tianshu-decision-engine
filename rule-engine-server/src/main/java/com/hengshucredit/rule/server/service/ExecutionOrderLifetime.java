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

    ExecutionOrderLifetime(int seconds) { this(seconds, 691200); }

    @org.springframework.beans.factory.annotation.Autowired
    ExecutionOrderLifetime(@Value("${rule-engine.execution-recovery.max-age-seconds:86400}") int seconds,
                           @Value("${rule-engine.execution-recovery.http-receipt-retention-seconds:691200}") int receiptRetentionSeconds) {
        if (seconds < 1) throw new IllegalArgumentException("订单最长自动处理时间必须大于零");
        if (receiptRetentionSeconds < 691200) throw new IllegalArgumentException("HTTP 回执至少保留八天，以覆盖客户端七天投递期限");
        this.seconds = seconds;
        this.receiptRetentionSeconds = receiptRetentionSeconds;
    }

    String cutoff() { return "TIMESTAMPADD(SECOND,-" + seconds + ",NOW(6))"; }
    String receiptDeadline() { return "TIMESTAMPADD(SECOND," + receiptRetentionSeconds + ",NOW(6))"; }
    String renewBoundReceipt() {
        return "http_receipt_until=IF(http_receipt_until IS NULL,NULL,GREATEST(http_receipt_until," + receiptDeadline() + "))";
    }

    // 历史同步执行没有接单上下文，仍按原租约及手工恢复契约处理。
    String withinWindow() { return " AND (dispatch_json IS NULL OR create_time>" + cutoff() + ")"; }

    String liveLease() { return " AND status='RUNNING' AND lease_until>NOW(6)" + withinWindow(); }
}
