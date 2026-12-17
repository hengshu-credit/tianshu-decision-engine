package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.server.mapper.RuleExecutionLogMapper;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.DependsOn;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/** 为尚无统计或格式较旧的执行日志补齐规则集投影，使用持久状态与行锁协调多个节点。 */
@Service
@DependsOn("schemaSyncService")
public class RuleSetStatisticsBackfill {
    private static final Logger log = LoggerFactory.getLogger(RuleSetStatisticsBackfill.class);
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final RuleSetStatisticsStore statistics;
    private final AtomicBoolean running = new AtomicBoolean();
    private final ExecutorService worker = Executors.newSingleThreadExecutor(action -> {
        Thread thread = new Thread(action, "rule-set-statistics-backfill");
        thread.setDaemon(true); return thread;
    });

    /**
     * 为分批领取和写入统计准备独立事务。
     *
     * @param jdbc 查询和写入业务库的JDBC模板
     * @param transactions 管理读写事务的事务管理器
     */
    public RuleSetStatisticsBackfill(JdbcTemplate jdbc, PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        statistics = new RuleSetStatisticsStore(jdbc);
        transaction = new TransactionTemplate(transactions);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    /** 在后台限制单轮处理时间，避免重入，失败后保留未提交记录供下一轮重试。 */
    @Scheduled(fixedDelay = 2000, initialDelay = 2000)
    public void schedule() {
        if (worker.isShutdown() || !running.compareAndSet(false, true)) return;
        try {
            worker.execute(() -> {
                try {
                    long started = System.nanoTime();
                    for (int batch = 0; batch < 50 && !Thread.currentThread().isInterrupted(); batch++) {
                        if (batch > 0 && System.nanoTime() - started >= java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(200)) break;
                        if (processBatch() == 0) break;
                    }
                } catch (Exception failure) { log.error("规则集统计历史补齐失败，未提交记录将在下轮重试", failure); }
                finally { running.set(false); }
            });
        } catch (RuntimeException failure) {
            running.set(false);
            if (!worker.isShutdown()) throw failure;
        }
    }

    /**
     * 跳过其他任务已加锁的行，每批最多处理十条，保存统计摘要并推进搜索同步修订。
     *
     * @return 本批实际读取并处理的日志数
     */
    int processBatch() {
        Integer changed = transaction.execute(status -> {
            var rows = jdbc.query("SELECT id,create_time," + RuleExecutionLogMapper.RESTORED_TRACE + " AS trace_info FROM rule_execution_log "
                            + "WHERE rule_set_stats_version IS NULL OR rule_set_stats_version<2 ORDER BY rule_set_stats_version,id,create_time LIMIT 10 FOR UPDATE SKIP LOCKED",
                    (result, row) -> new Source(result.getLong("id"), result.getObject("create_time",LocalDateTime.class), result.getString("trace_info")));
            for (Source row : rows) {
                RuleSetTraceSummary summary = RuleSetTraceSummary.fromTrace(row.trace());
                statistics.persist(row.id(), row.time(), summary.json(), summary.status());
                jdbc.update("UPDATE rule_execution_log SET rule_set_stats_status=?,rule_set_stats_version=2,"
                        + "es_revision=es_revision+1,es_due_at=CURRENT_TIMESTAMP(6),es_attempts=0 "
                        + "WHERE id=? AND create_time=? AND (rule_set_stats_version IS NULL OR rule_set_stats_version<2)", summary.status(), row.id(), row.time());
            }
            return rows.size();
        });
        return changed == null ? 0 : changed;
    }

    /** 应用关闭时停止历史补齐工作线程。 */
    @PreDestroy public void close() { worker.shutdownNow(); }

    /**
     * 仅保存提取统计所需的日志身份与追踪内容。
     *
     * @param id 日志主键
     * @param time 用于定位分区的创建时刻
     * @param trace 还原后的执行追踪
     */
    private record Source(long id, LocalDateTime time, String trace) { }
}
