package com.hengshucredit.rule.server.billing;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.DependsOn;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

/** 已结算订单本身是持久队列。汇总、去重键和完成标记同事务生效，迟到的旧订单仍能被领取。 */
@Service
@DependsOn("schemaSyncService")
@ConditionalOnProperty(name = "rule-engine.billing.report.enabled", havingValue = "true", matchIfMissing = true)
@EnableConfigurationProperties(BillingReportProperties.class)
public class BillingReportWorker implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(BillingReportWorker.class);
    static final List<String> SETTLED = List.of("CHARGED", "DUE", "FREE", "UNBILLED");
    static final String CLAIM = """
            SELECT id FROM rule_billing_order FORCE INDEX (idx_order_report)
            WHERE report_pending=1 AND status=:status ORDER BY id LIMIT :batch FOR UPDATE SKIP LOCKED
            """;
    static final String BACKLOG = """
            SELECT COUNT(*) FROM (
              SELECT id FROM rule_billing_order FORCE INDEX (idx_order_report)
              WHERE report_pending=1 AND status IN (:settled) LIMIT :cap
            ) AS ready
            """;
    private int nextStatus;
    private static final String METRIC = "rule.engine.billing.report.";
    private final BillingReportProperties settings;
    private final HikariDataSource primary;
    private final HikariDataSource pool;
    private final NamedParameterJdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final Timer batchTime;
    private final Counter processed, failures, paused;
    private volatile int backlog, consecutiveFailures;
    private volatile long lastSuccess, retryAfter;
    private volatile boolean busy;
    private final AtomicBoolean running = new AtomicBoolean();
    private final ExecutorService worker = Executors.newSingleThreadExecutor(action -> {
        var thread = new Thread(action, "billing-customer-hour");
        thread.setDaemon(true);
        return thread;
    });

    /**
     * 初始化计费报表工作进程所需的协作组件。
     *
     * @param dataSource 数据源
     * @param settings 计费报表配置项
     * @param meters 指标注册表
     * @throws SQLException 初始化增量汇总连接失败
     */
    public BillingReportWorker(DataSource dataSource, BillingReportProperties settings, MeterRegistry meters) throws SQLException {
        this.settings = settings;
        primary = dataSource.unwrap(HikariDataSource.class);
        // 沿用名单异步写池的独立连接模式，禁止低优先级任务排队占用在线请求的连接。
        var config = new HikariConfig();
        primary.copyStateTo(config);
        config.setPoolName("billing-report");
        config.setMaximumPoolSize(1);
        config.setMinimumIdle(0);
        config.setConnectionTimeout(1000);
        config.setValidationTimeout(500);
        config.setInitializationFailTimeout(-1);
        config.setRegisterMbeans(false);
        if (config.getConnectionInitSql() == null) {
            // MySQL 自身限制锁等待时间，避免驱动取消语句时仍在等待汇总行或元数据锁。
            config.setConnectionInitSql("SET SESSION innodb_lock_wait_timeout=" + settings.timeoutSeconds()
                    + ", SESSION lock_wait_timeout=" + settings.timeoutSeconds());
        }
        pool = new HikariDataSource(config);
        var template = new JdbcTemplate(pool);
        template.setQueryTimeout(settings.timeoutSeconds());
        jdbc = new NamedParameterJdbcTemplate(template);
        transaction = new TransactionTemplate(new DataSourceTransactionManager(pool));
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        transaction.setTimeout(settings.timeoutSeconds());
        batchTime = meters.timer(METRIC + "batch");
        processed = meters.counter(METRIC + "processed");
        failures = meters.counter(METRIC + "failures");
        paused = meters.counter(METRIC + "pauses");
        meters.gauge(METRIC + "backlog.capped", this, w -> w.backlog);
        meters.gauge(METRIC + "failure.streak", this, w -> w.consecutiveFailures);
        meters.gauge(METRIC + "last.success.seconds", this, w -> w.lastSuccess);
        meters.gauge(METRIC + "primary.busy", this, w -> w.busy ? 1 : 0);
    }

    /** 安排下一轮汇总调度。由调度器按配置周期触发。 */
    @Scheduled(initialDelay = 3000, fixedDelayString = "${rule-engine.billing.report.poll-ms:2000}")
    public void schedule() {
        if (worker.isShutdown() || !running.compareAndSet(false, true)) return;
        try {
            worker.execute(() -> {
                try { poll(System.currentTimeMillis()); }
                finally { running.set(false); }
            });
        } catch (RejectedExecutionException rejected) {
            running.set(false);
            if (!worker.isShutdown()) throw rejected;
        }
    }

    /**
     * 读取需要汇总的计费任务。调用入口见 {@code schedule}。
     *
     * @param now 判断时效所使用的当前时间
     */
    void poll(long now) {
        if (now < retryAfter || worker.isShutdown() || underPressure()) return;
        try {
            // 只扫描覆盖索引的有限前缀，严禁在高积压时反复做全队列 COUNT。
            sampleBacklog();
            if (backlog > 0) {
                for (int i = 0; i < settings.maxBatches() && !worker.isShutdown(); i++) {
                    if (underPressure()) return;
                    int count = batchTime.record(this::consume);
                    processed.increment(count);
                    if (count < settings.batchSize()) break;
                }
                if (!worker.isShutdown() && !underPressure()) sampleBacklog();
            }
            lastSuccess = System.currentTimeMillis() / 1000;
            if (consecutiveFailures > 0) LOG.info("客户小时汇总已恢复");
            consecutiveFailures = 0;
            retryAfter = 0;
        } catch (RuntimeException failure) {
            failures.increment();
            long delay = settings.retryDelay(++consecutiveFailures);
            retryAfter = System.currentTimeMillis() + delay;
            LOG.error("客户小时汇总连续失败 {} 次，{} 毫秒后重试，已提交批次保留", consecutiveFailures, delay, failure);
        }
    }

    /** 采集待处理记录的积压情况。供 {@code poll} 使用。 */
    private void sampleBacklog() {
        int cap = settings.backlogWarning();
        int count = jdbc.queryForObject(BACKLOG, Map.of("cap", cap, "settled", SETTLED), Integer.class);
        if (count == cap && backlog < cap) LOG.warn("客户小时汇总待处理订单至少 {} 条", cap);
        if (count < cap && backlog == cap) LOG.info("客户小时汇总积压已低于告警阈值，剩余 {} 条", count);
        backlog = count;
    }

    /**
     * 判断当前负载是否需要推迟汇总。供 {@code poll} 使用。
     *
     * @return 当前负载是否需要推迟汇总
     */
    private boolean underPressure() {
        var bean = primary.getHikariPoolMXBean();
        boolean pressure = bean != null && (bean.getThreadsAwaitingConnection() > 0
                || bean.getActiveConnections() * 100L >= primary.getMaximumPoolSize() * (long) settings.pauseActivePercent());
        if (pressure) {
            paused.increment();
            if (!busy) LOG.warn("在线数据库连接池繁忙，暂停客户小时汇总");
        } else if (busy) LOG.info("在线数据库连接池压力下降，恢复客户小时汇总");
        busy = pressure;
        return pressure;
    }

    /** 关闭后台汇总占用的资源。 */
    @Override @PreDestroy public void close() {
        worker.shutdownNow();
        pool.close();
    }

    /**
     * 在独立连接中处理待汇总的计费记录。
     *
     * @return 受影响的记录数
     * @throws IllegalStateException 客户订单汇总数量不一致
     */
    int consume() {
        return transaction.execute(tx -> {
            // 固定前两列等值，避免多状态排序在积压时变成整索引扫描。轮转起始状态以免高流量挤占其他结算结果。
            var ids = new ArrayList<Long>(settings.batchSize());
            int start = nextStatus;
            nextStatus = (nextStatus + 1) % SETTLED.size();
            for (int i = 0; i < SETTLED.size() && ids.size() < settings.batchSize(); i++) {
                String status = SETTLED.get((start + i) % SETTLED.size());
                ids.addAll(jdbc.queryForList(CLAIM, Map.of("batch", settings.batchSize() - ids.size(), "status", status), Long.class));
            }
            if (ids.isEmpty()) return 0;
            var batch = Map.of("ids", ids);
            jdbc.update("""
                    INSERT INTO rule_billing_hour
                      (hour_start,auth_id,project_id,product_type,product_id,settlement,plan_id,plan_version,policy_id,
                       status,plan_code,plan_name,standard,calls,identified_calls,hits,paid,amount,lowest,highest)
                    SELECT * FROM (
                      SELECT DATE_FORMAT(occur_time,'%Y-%m-%d %H:00:00') AS bucket,auth_id,project_id,product_type,
                             product_id,settlement,plan_id,plan_version,policy_id,status,
                             COALESCE(MAX(price_json->>'$.plan.code'),'') AS code_snapshot,
                             COALESCE(MAX(price_json->>'$.plan.name'),'') AS name_snapshot,
                             COALESCE(MAX(price_json->>'$.plan.standard'),'') AS standard_snapshot,
                             COUNT(*) AS add_calls,COUNT(NULLIF(subject_hash,'')) AS add_identified,
                             SUM(IF(hit=1,1,0)) AS add_hits,SUM(amount>0) AS add_paid,
                             SUM(amount) AS add_amount,MIN(IF(amount>0,amount,NULL)) AS add_min,
                             MAX(IF(amount>0,amount,NULL)) AS add_max
                      FROM rule_billing_order FORCE INDEX (PRIMARY) WHERE id IN (:ids)
                      GROUP BY bucket,auth_id,project_id,product_type,product_id,settlement,plan_id,plan_version,policy_id,status
                    ) AS delta
                    ON DUPLICATE KEY UPDATE calls=calls+add_calls,identified_calls=identified_calls+add_identified,
                      hits=hits+add_hits,paid=paid+add_paid,amount=amount+add_amount,
                      lowest=COALESCE(LEAST(lowest,add_min),lowest,add_min),
                      highest=COALESCE(GREATEST(highest,add_max),highest,add_max)
                    """, batch);
            jdbc.update("""
                    INSERT INTO rule_billing_hour_key (hour_id,kind,key_hash)
                    SELECT h.id,k.flag,UNHEX(SHA2(IF(k.flag='R',o.request_no,o.subject_hash),256))
                    FROM rule_billing_order o FORCE INDEX (PRIMARY)
                    STRAIGHT_JOIN rule_billing_hour h FORCE INDEX (uk_billing_hour)
                      ON h.auth_id=o.auth_id AND h.project_id=o.project_id
                      AND h.product_type=o.product_type AND h.product_id=o.product_id AND h.settlement=o.settlement
                      AND h.hour_start=DATE_FORMAT(o.occur_time,'%Y-%m-%d %H:00:00')
                      AND h.plan_id=o.plan_id AND h.plan_version=o.plan_version AND h.policy_id=o.policy_id AND h.status=o.status
                    CROSS JOIN (SELECT 'R' AS flag UNION ALL SELECT 'S') k
                    WHERE o.id IN (:ids) AND (k.flag='R' OR NULLIF(o.subject_hash,'') IS NOT NULL)
                    ON DUPLICATE KEY UPDATE hour_id=rule_billing_hour_key.hour_id
                    """, batch);
            int done = jdbc.update("UPDATE rule_billing_order FORCE INDEX (PRIMARY) SET report_pending=0 WHERE id IN (:ids) AND report_pending=1", batch);
            if (done != ids.size()) throw new IllegalStateException("客户订单汇总数量不一致");
            return done;
        });
    }
}
