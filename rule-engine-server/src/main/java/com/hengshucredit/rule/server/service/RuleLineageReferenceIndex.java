package com.hengshucredit.rule.server.service;

import com.alibaba.fastjson.JSON;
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

import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** 派生引用键只缩小候选；项目授权、版本绑定和引用类型始终在读取来源时核对。 */
@Service
@DependsOn("schemaSyncService")
public class RuleLineageReferenceIndex {
    private static final Logger log = LoggerFactory.getLogger(RuleLineageReferenceIndex.class);
    private static final List<String> SOURCES = List.of("rule_definition_content", "rule_revision", "rule_published", "rule_definition_version");
    private static final int MAX_KEYS = 256;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "rule-lineage-index");
        thread.setDaemon(true);
        return thread;
    });
    private final AtomicBoolean running = new AtomicBoolean();
    private volatile long nextPoll = System.nanoTime();
    private int idleSeconds = 1;

    /**
     * 创建读已提交的事务模板，用于按来源表分批处理血缘索引。
     *
     * @param jdbc 执行主键查询与索引回写的 JDBC 工具
     * @param manager 为每张来源表划分事务的管理器
     */
    public RuleLineageReferenceIndex(JdbcTemplate jdbc, PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        transaction = new TransactionTemplate(manager);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    /**
     * 将引用主键映射到负数桶，避免与精确主键和解析失败标记混淆。
     *
     * @param id 原始正整数资源主键
     * @return 用于超大引用集合预筛选的桶编号
     */
    static long bucket(long id) { return -1L - id % MAX_KEYS; }

    /**
     * 从模型提取去重主键。超过索引容量后改存分桶值，查询端仍需解析原文判断精确引用。
     *
     * @param json 待建立索引的模型原文
     * @return 主键或分桶集合，原文无法解析时保留零标记
     */
    static Set<Long> keys(String json) {
        Set<Long> ids = new TreeSet<>();
        if (json == null || json.isBlank()) return ids;
        try {
            for (var ref : OperandDependencyCollector.collectReferences(JSON.parse(json))) {
                if (ref.getRefId() != null && ref.getRefId() > 0) ids.add(ref.getRefId());
            }
        } catch (RuntimeException unreadable) {
            return Set.of(0L);
        }
        if (ids.size() <= MAX_KEYS) return ids;
        // 限定 MySQL 每条记录的多值索引长度；大集合按桶取候选，读时仍精确解析 ID。
        Set<Long> buckets = new TreeSet<>();
        ids.forEach(id -> buckets.add(bucket(id)));
        return buckets;
    }

    /** 定时提交后台回填作业，防止重复调度。单轮按时间预算处理，无待更新行时延长轮询间隔。 */
    @Scheduled(fixedDelay = 1000, initialDelay = 2000)
    public void schedule() {
        if (worker.isShutdown() || System.nanoTime() - nextPoll < 0 || !running.compareAndSet(false, true)) return;
        try {
            worker.execute(() -> {
                try {
                    long start = System.nanoTime();
                    do {
                        if (processBatch() == 0) {
                            nextPoll = System.nanoTime() + TimeUnit.SECONDS.toNanos(idleSeconds);
                            idleSeconds = Math.min(30, idleSeconds * 2);
                            break;
                        }
                        idleSeconds = 1;
                    } while (!Thread.currentThread().isInterrupted() && System.nanoTime() - start < TimeUnit.SECONDS.toNanos(1));
                } catch (RuntimeException failure) {
                    log.error("血缘索引回填失败，将按待更新标记重试", failure);
                } finally { running.set(false); }
            });
        } catch (java.util.concurrent.RejectedExecutionException stopped) {
            running.set(false);
            if (!worker.isShutdown()) throw stopped;
        }
    }

    /**
     * 在每张来源表中锁定至多 32 个待处理行并跳过已锁记录，原子更新派生引用数组及摘要。
     *
     * @return 本批跨来源表处理的记录数
     */
    int processBatch() {
        int processed = 0;
        for (String table : SOURCES) {
            Integer rows = transaction.execute(status -> {
                var batch = jdbc.query("SELECT id,definition_id,model_json FROM " + table +
                                " WHERE lineage_index_pending=1 ORDER BY id LIMIT 32 FOR UPDATE SKIP LOCKED",
                        (rs, n) -> new Body(rs.getLong(1), rs.getLong(2), rs.getString(3)));
                String preserveTime = Set.of("rule_definition_content", "rule_revision").contains(table) ? ",update_time=update_time" : "";
                for (var row : batch) {
                    String ids = JSON.toJSONString(keys(row.json));
                    // 摘要前缀与 schema.sql 四个生成列同步；提取规则变化时同时升版以回填旧记录。
                    // 单行原子提交，摘要覆盖派生数组；原文并发修改后生成列立即重新标脏。
                    jdbc.update("UPDATE " + table + " SET lineage_ref_ids=CAST(? AS JSON), "
                            + "lineage_indexed_digest=UNHEX(SHA2(CONCAT('v1:',COALESCE(model_json,''),0x00,"
                            + "CAST(CAST(? AS JSON) AS CHAR CHARACTER SET utf8mb4)),256))" + preserveTime
                            + " WHERE id=? AND definition_id=?", ids, ids, row.id, row.owner);
                }
                return batch.size();
            });
            if (rows != null) processed += rows;
        }
        return processed;
    }

    /** 服务关闭时停止索引调度执行器并请求中断现有工作。 */
    @PreDestroy public void close() { worker.shutdownNow(); }

    /**
     * 血缘索引回填所需的最小读取内容，更新时同时核对行主键和所属规则。
     *
     * @param id 来源表的物理主键
     * @param owner 所属规则定义主键
     * @param json 需要提取引用的模型 JSON
     */
    private record Body(long id, long owner, String json) {}
}
