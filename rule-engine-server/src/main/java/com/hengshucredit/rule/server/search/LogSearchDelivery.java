package com.hengshucredit.rule.server.search;

import com.hengshucredit.rule.server.mapper.RuleExecutionLogMapper;
import org.springframework.beans.factory.annotation.Value;
import com.hengshucredit.rule.model.entity.RuleExecutionLog;
import com.hengshucredit.rule.model.entity.RuleRuntimeCallLog;

import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.DependsOn;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.BeanPropertyRowMapper;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;

/**
 * 后台领取数据库中待同步的执行和调用日志，分批写入并按修订与尝试次数确认，失败记录延后重试。
 */
@Service
@DependsOn("schemaSyncService")
@ConditionalOnProperty(name = "rule-engine.search.enabled", havingValue = "true")
public class LogSearchDelivery {
    private static final Logger LOG = LoggerFactory.getLogger(LogSearchDelivery.class);
    private static final BeanPropertyRowMapper<RuleExecutionLog> EXECUTION =
            BeanPropertyRowMapper.newInstance(RuleExecutionLog.class);
    private static final BeanPropertyRowMapper<RuleRuntimeCallLog> CALL =
            BeanPropertyRowMapper.newInstance(RuleRuntimeCallLog.class);
    private static final int BULK_BYTES = 5 * 1024 * 1024;
    private static final String SCHEMA_LOCK = "SHA2(CONCAT('tianshu.es.schema:', DATABASE()),256)";

    /**
     * 日志索引投递来源，限定待办查询和结果回写可操作的原始业务表。
     */
    private enum Source {
        EXECUTIONS("rule_execution_log"),
        CALLS("rule_runtime_call_log");
        final String table;

        /**
         * 为待投递的日志类别指定持久化队列表。
         *
         * @param table 存放对应日志及投递状态的业务表
         */
        Source(String table) {
            this.table = table;
        }
    }

    /**
     * 当前工作线程领取的一次投递，用于防止迟到确认覆盖新一轮尝试。
     *
     * @param ref 具体日志记录和修订
     * @param attempt 本次投递的尝试序号
     */
    private record Claim(ElasticLogClient.Ref ref, int attempt) {}

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final ElasticLogClient client;
    private final LogSearchDocuments documents;
    private final LogOrderProjection orders;
    private final AtomicBoolean busy = new AtomicBoolean();
    private final ExecutorService worker =
            Executors.newSingleThreadExecutor(
                    task -> {
                        Thread thread = new Thread(task, "log-search-delivery");
                        thread.setDaemon(true);
                        return thread;
                    });

    @Value("${rule-engine.search.compact-logs:false}")
    private boolean compactLogs;

    private final KibanaDiscoverSetup kibana;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private PythonLifecycleDelivery pythonLifecycle;

    private final LongAdder delivered = new LongAdder();
    private final LongAdder failures = new LongAdder();
    /**
     * 日志映射的核验阶段，控制索引投递是否可以开始及何时重试。
     */
    private enum SchemaStatus { PENDING, CHECKING, WAITING_FOR_LOCK, RETRYING, READY }
    private volatile SchemaStatus schemaStatus = SchemaStatus.PENDING;
    private volatile String lastError;
    private long nextSchemaAttempt;

    /**
     * 以读已提交事务领取日志，接入索引、订单关联及 Kibana 状态采集。
     *
     * @param jdbc 查询日志原始记录的数据库入口
     * @param manager 投递批次事务管理器
     * @param client Elasticsearch日志客户端
     * @param documents 日志索引文档与正文转换器
     * @param kibana Discover 配置状态来源
     */
    public LogSearchDelivery(
            JdbcTemplate jdbc,
            PlatformTransactionManager manager,
            ElasticLogClient client,
            LogSearchDocuments documents,
            KibanaDiscoverSetup kibana) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(manager);
        this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.client = client;
        this.documents = documents;
        this.orders = new LogOrderProjection(jdbc);
        this.kibana = kibana;
    }

    /**
     * 定时检查索引就绪状态、补齐订单信息并逐类投递日志，上一轮未结束时跳过。
     */
    @EventListener(ApplicationReadyEvent.class)
    @Scheduled(fixedDelayString = "${rule-engine.search.poll-ms:500}", initialDelay = 1000)
    public void schedule() {
        if (worker.isShutdown() || !busy.compareAndSet(false, true)) return;
        worker.execute(
                () -> {
                    try {
                        if (schemaStatus != SchemaStatus.READY && !ensureSchema()) return;
                        try {
                            orders.prepare(transaction);
                        } catch (RuntimeException failure) {
                            failed(failure);
                        }
                        for (Source source : Source.values()) deliver(source);
                    } catch (RuntimeException failure) {
                        failed(failure);
                    } finally {
                        busy.set(false);
                    }
                });
    }

    /**
     * 在同一 MySQL 会话持有命名锁时核对 ES 结构，释放失败则终止该连接。
     *
     * @return 结构已确认可以写入时为 true
     */
    private boolean ensureSchema() {
        if (System.currentTimeMillis() < nextSchemaAttempt) return false;
        schemaStatus = SchemaStatus.CHECKING;
        try {
            // The same physical MySQL session must acquire and release the lock.
            boolean verified = Boolean.TRUE.equals(jdbc.execute((ConnectionCallback<Boolean>) connection -> {
                if (!schemaLock(connection, "SELECT GET_LOCK(" + SCHEMA_LOCK + ", 0)")) return false;
                try {
                    client.templates();
                    return true;
                } finally {
                    try {
                        if (!schemaLock(connection, "SELECT RELEASE_LOCK(" + SCHEMA_LOCK + ")"))
                            throw new SQLException("ES 结构核对锁已丢失");
                    } catch (SQLException failure) {
                        // A pool must never return a session that may still own the named lock.
                        try { connection.abort(Runnable::run); }
                        catch (SQLException abort) { failure.addSuppressed(abort); }
                        throw failure;
                    }
                }
            }));
            if (!verified) {
                schemaStatus = SchemaStatus.WAITING_FOR_LOCK;
                nextSchemaAttempt = System.currentTimeMillis() + 1000;
                return false;
            }
            lastError = null;
            schemaStatus = SchemaStatus.READY;
            LOG.info("Elasticsearch 日志索引结构核对完成");
            return true;
        } catch (RuntimeException failure) {
            schemaStatus = SchemaStatus.RETRYING;
            nextSchemaAttempt = System.currentTimeMillis() + 10000;
            throw failure;
        }
    }

    /**
     * 在指定物理连接上执行命名锁取得或释放语句。
     *
     * @param connection 持有或申请命名锁的连接
     * @param sql 锁操作查询语句
     * @return 数据库明确返回成功时为 true
     * @throws SQLException 查询失败或锁结果缺失
     */
    private static boolean schemaLock(Connection connection, String sql) throws SQLException {
        try (var statement = connection.prepareStatement(sql);
                var result = statement.executeQuery()) {
            if (!result.next() || result.getObject(1) == null) throw new SQLException("ES 结构核对锁不可用");
            return result.getInt(1) == 1;
        }
    }

    /**
     * 事务内跳过已锁记录领取至多一百项，事务外按字节预算组批，单条失败单独重排。
     *
     * @param source 模拟接口来源标识
     */
    private void deliver(Source source) {
        List<Claim> claims =
                transaction.execute(
                        status -> {
                            var rows =
                                    jdbc.query(
                                            "SELECT id,create_time,es_revision,es_attempts FROM "
                                                    + source.table
                                                    + " WHERE es_due_at <= CURRENT_TIMESTAMP(6)"
                                                    + (source == Source.EXECUTIONS
                                                            ? " AND rule_set_stats_version>=2"
                                                            : "")
                                                    + " ORDER BY es_due_at,id LIMIT 100 FOR UPDATE"
                                                    + " SKIP LOCKED",
                                            (rs, i) ->
                                                    new Claim(
                                                            new ElasticLogClient.Ref(
                                                                    rs.getLong(1),
                                                                    rs.getObject(
                                                                            2, LocalDateTime.class),
                                                                    rs.getLong(3)),
                                                            rs.getInt(4) + 1));
                            jdbc.batchUpdate(
                                    "UPDATE "
                                            + source.table
                                            + " SET es_attempts=?,es_due_at=TIMESTAMPADD(SECOND,60,CURRENT_TIMESTAMP(6))"
                                            + " WHERE id=? AND create_time=?",
                                    rows,
                                    100,
                                    (ps, row) -> {
                                        ps.setInt(1, row.attempt());
                                        ps.setLong(2, row.ref().id());
                                        ps.setObject(3, row.ref().time());
                                    });
                            return rows;
                        });
        if (claims == null || claims.isEmpty()) return;
        List<Claim> pending = new ArrayList<>();
        List<ElasticLogClient.Document> docs = new ArrayList<>();
        StringBuilder bulk = new StringBuilder();
        int bytes = 0;
        for (Claim claim : claims) {
            try {
                var group = load(source, claim.ref());
                if (group.isEmpty())
                    continue; // superseded while this worker was preparing the previous batch
                StringBuilder lines = new StringBuilder();
                for (var doc : group) lines.append(client.bulkLine(doc));
                int size = lines.toString().getBytes(StandardCharsets.UTF_8).length;
                if (!docs.isEmpty() && bytes + (long) size > BULK_BYTES) {
                    flush(source, pending, docs, bulk);
                    bytes = 0;
                }
                docs.addAll(group);
                pending.add(claim);
                bulk.append(lines);
                bytes += size;
            } catch (RuntimeException failure) {
                finish(source, claim, false);
                failed(failure);
            }
        }
        if (!docs.isEmpty()) flush(source, pending, docs, bulk);
    }

    /**
     * 按原始身份和修订重新读取已领取记录，同时补入订单和实验信息。
     *
     * @param source 模拟接口来源标识
     * @param ref MySQL原始记录的主键、时间和修订号
     * @return 本次应发送的文档组，记录已变化时为空
     */
    private List<ElasticLogClient.Document> load(Source source, ElasticLogClient.Ref ref) {
        var time = ref.time();
        if (source == Source.CALLS) {
            /**
             * 从模块调用记录读取的索引文档和根订单定位信息。
             *
             * @param doc 已生成的调用文档
             * @param root 关联根执行追踪号
             * @param project 调用所属项目主键
             */
            record Call(ElasticLogClient.Document doc, String root, Long project) {}
            var rows = jdbc.query(
                    "SELECT * FROM rule_runtime_call_log WHERE id=? AND create_time=? AND"
                            + " es_revision=?",
                    (rs, i) -> {
                        var call = CALL.mapRow(rs, i);
                        return new Call(documents.call(ref, call), rs.getString("es_order_trace_id"), call.getProjectId());
                    },
                    ref.id(),
                    time,
                    ref.revision());
            if (rows.isEmpty()) return List.of();
            var call = rows.get(0);
            orders.call(call.doc().source(), call.root(), call.project());
            return List.of(call.doc());
        }
        /**
         * 从一次执行生成的文档组及订单关联信息，整组确认后才将原记录标为完成。
         *
         * @param docs 执行正文、历史字段及步骤文档
         * @param trace 执行追踪号
         * @param project 实际执行项目主键
         * @param source 执行请求来源
         * @param order 已解析的业务单号
         */
        record Execution(List<ElasticLogClient.Document> docs, String trace, Long project, String source, String order) {}
        var rows =
                jdbc.query(
                        "SELECT l.*,"
                                + RuleExecutionLogMapper
                                        .RESTORED_TRACE
                                + " AS stored_trace,s.rule_set_stats_json, EXISTS(SELECT 1 FROM"
                                + " rule_execution_log_current c WHERE c.id=l.id AND"
                                + " c.create_time=l.create_time) AS is_current FROM"
                                + " rule_execution_log l LEFT JOIN rule_execution_statistics s ON"
                                + " s.id=l.id AND s.create_time=l.create_time WHERE l.id=? AND"
                                + " l.create_time=? AND l.es_revision=?",
                        (rs, i) -> {
                            RuleExecutionLog execution = EXECUTION.mapRow(rs, i);
                            execution.setRuleSetStatsJson(null);
                            execution.setTraceInfo(rs.getString("stored_trace"));
                            var docs = documents.execution(
                                    ref,
                                    execution,
                                    rs.getString("rule_set_stats_json"),
                                    rs.getBoolean("is_current"));
                            return new Execution(docs, execution.getTraceId(), execution.getExecutionProjectId(),
                                    execution.getSource(), rs.getString("es_order_no"));
                        },
                        ref.id(),
                        time,
                        ref.revision());
        if (rows.isEmpty()) return List.of();
        var execution = rows.get(0);
        orders.execution(execution.docs().get(0).source(), execution.trace(), execution.project(), execution.source(), execution.order());
        return execution.docs();
    }

    /**
     * 按原始记录汇总各索引项的确认结果，只有整组成功才完成投递，最后清空批次缓冲。
     *
     * @param source 模拟接口来源标识
     * @param claims 与文档对应的领取记录
     * @param docs 按请求次序排列的待写文档
     * @param bulk 批量发送的行格式正文
     */
    private void flush(
            Source source,
            List<Claim> claims,
            List<ElasticLogClient.Document> docs,
            StringBuilder bulk) {
        try {
            var accepted = client.bulk(bulk.toString(), docs);
            int i = 0;
            for (var claim : claims) {
                boolean ok = true;
                while (i < docs.size() && docs.get(i).ref().equals(claim.ref()))
                    ok &= accepted.get(i++);
                finish(source, claim, ok);
                if (!ok) failed(new IllegalStateException("ES 未确认全部索引项"));
            }
        } catch (RuntimeException failure) {
            failed(failure);
            for (var claim : claims) finish(source, claim, false);
        } finally {
            docs.clear();
            claims.clear();
            bulk.setLength(0);
        }
    }

    /**
     * 按修订及尝试次数条件更新投递状态，失败时延后重试，成功后按开关压缩重复内容。
     *
     * @param source 模拟接口来源标识
     * @param claim 包含记录身份及尝试次数的领取信息
     * @param success 该条日志的全部索引项是否已确认
     */
    private void finish(Source source, Claim claim, boolean success) {
        String due =
                success
                        ? "NULL"
                        : "TIMESTAMPADD(SECOND, LEAST(300,POW(2,LEAST(es_attempts,8))) +"
                                + " FLOOR(RAND()*3), CURRENT_TIMESTAMP(6))";
        String archive = "";
        if (success && compactLogs) {
            if (source == Source.EXECUTIONS) {
                archive =
                        ",es_trace_archive=CASE WHEN OCTET_LENGTH(trace_info)>=4096 THEN"
                                + " COMPRESS(trace_info) ELSE es_trace_archive"
                                + " END,trace_info=IF(es_trace_archive IS NULL,trace_info,NULL)";
            } else {
                archive =
                        ",es_body_aliases=es_body_aliases |"
                            + " IF(OCTET_LENGTH(original_request_body)>=4096 AND"
                            + " CAST(original_request_body AS BINARY)=CAST(raw_request_body AS"
                            + " BINARY),1,0) | IF(OCTET_LENGTH(original_response_body)>=4096 AND"
                            + " CAST(original_response_body AS BINARY)=CAST(raw_response_body AS"
                            + " BINARY),2,0),original_request_body=IF((es_body_aliases &"
                            + " 1)=1,NULL,original_request_body),original_response_body=IF((es_body_aliases"
                            + " & 2)=2,NULL,original_response_body)";
            }
        }
        int changed =
                jdbc.update(
                        "UPDATE "
                                + source.table
                                + " SET es_due_at="
                                + due
                                + archive
                                + " WHERE id=? AND create_time=?"
                                + " AND es_revision=? AND es_attempts=? AND es_due_at IS NOT NULL",
                        claim.ref().id(),
                        claim.ref().time(),
                        claim.ref().revision(),
                        claim.attempt());
        if (success && changed == 1) delivered.increment();
    }

    /**
     * 累计投递失败并过滤异常内容，映射冲突时安排重新核验。
     *
     * @param error 本轮处理异常
     */
    private void failed(RuntimeException error) {
        failures.increment();
        if (error instanceof ElasticLogSchema.SchemaException && schemaStatus == SchemaStatus.READY) {
            schemaStatus = SchemaStatus.RETRYING;
            nextSchemaAttempt = System.currentTimeMillis() + 10000;
        }
        // ES item errors can contain user values. Only expose a status or an exception category.
        String reason =
                error instanceof ElasticLogSchema.SchemaException
                        || error.getMessage() != null && error.getMessage().matches("ES HTTP [0-9]{3}")
                        ? error.getMessage()
                        : error.getClass().getSimpleName();
        if (!reason.equals(lastError)) LOG.warn("日志检索投递暂未确认，将重试 ({})", reason);
        lastError = reason;
    }

    /**
     * 汇总读取回退、投递结果、结构状态及各类积压记录数量。
     *
     * @return 供运行监控使用的当前指标
     */
    public Map<String, Object> metrics() {
        Map<String, Object> result = new LinkedHashMap<>(client.readMetrics());
        kibana.addMetrics(result);
        if (pythonLifecycle != null) result.put("pythonLifecycle", pythonLifecycle.metrics());
        result.put("delivered", delivered.sum());
        result.put("failures", failures.sum());
        result.put("lastError", lastError);
        SchemaStatus status = schemaStatus;
        result.put("schemaStatus", status.name());
        result.put("schemaReady", status == SchemaStatus.READY);
        result.put("orderProjectionPending", jdbc.queryForObject(
                "SELECT (SELECT COUNT(*) FROM rule_execution_log WHERE es_order_checked=0)"
                        + "+(SELECT COUNT(*) FROM rule_experiment_execution_log WHERE es_order_checked=0)", Long.class));
        for (Source source : Source.values())
            result.put(
                    source.table + "_pending",
                    jdbc.queryForObject(
                            "SELECT COUNT(*) FROM " + source.table + " WHERE es_due_at IS NOT NULL",
                            Long.class));
        return result;
    }

    /**
     * 停止接收新的投递批次并中断当前后台任务。
     */
    @PreDestroy
    public void close() {
        worker.shutdownNow();
    }
}
