package com.hengshucredit.rule.server.service.python;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.hengshucredit.rule.model.entity.RuleModel;
import com.hengshucredit.rule.server.model.ModelFileFormat;
import com.hengshucredit.rule.server.python.protocol.ModelKey;
import com.hengshucredit.rule.server.python.protocol.Residency;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/** 从 MySQL 一致性快照确定生产环境应常驻的 Python 版本。沿制品和模型的引用索引遍历，只向运行时同步已核验的执行身份。 */
@Service
public class PythonResidencyService {
    private static final Logger LOG = LoggerFactory.getLogger(PythonResidencyService.class);
    private final JdbcTemplate jdbc;
    private final PythonRuntimeClient runtime;
    private final TransactionTemplate snapshot;
    private final AtomicBoolean running = new AtomicBoolean();
    private final java.util.concurrent.ExecutorService worker = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "python-online-versions");
        thread.setDaemon(true);
        return thread;
    });
    // Frozen model packages can carry further fixed model references. Read the index, never their package BLOB.
    private static final String FIELDS = """
            SELECT v.model_id, m.project_id, v.version, v.model_format, v.model_digest,
                   CASE WHEN v.model_format='PYTHON_PACKAGE' THEN v.model_config END AS python_config,
                   CASE WHEN JSON_VALID(v.runtime_constraints_json)
                        THEN JSON_EXTRACT(v.runtime_constraints_json,'$.pythonModelRefs') END AS model_refs
            FROM rule_model_version v JOIN rule_model m ON m.id=v.model_id
            """;

    /**
     * 创建独立的可重复读事务，避免把调用方尚未提交的草稿计入在线版本。
     *
     * @param jdbc 查询和写入业务库的JDBC模板
     * @param runtime 调用受管Python运行时的客户端
     * @param transactions 管理读写事务的事务管理器
     */
    public PythonResidencyService(JdbcTemplate jdbc, PythonRuntimeClient runtime, PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.runtime = runtime;
        snapshot = new TransactionTemplate(transactions);
        snapshot.setReadOnly(true);
        snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        snapshot.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /**
     * 按模型和版本去重，分别跟踪本地和导入引用。
     *
     * @param id 模型主键
     * @param version 模型内部版本号
     * @param imported 是否来自导入制品，决定是否沿用固定版本
     */
    private record Version(long id, int version, boolean imported) {}
    /**
     * 表示待解析的引用，导入制品保留冻结版本，本地引用可依据治理锚点追踪业务版本。
     *
     * @param model 模型主键
     * @param version 模型内部版本号
     * @param anchor 可选的治理版本记录主键
     * @param imported 是否来自导入制品，决定是否沿用固定版本
     */
    private record Ref(long model, int version, Long anchor, boolean imported) {}

    /** 运行时启用时同步采集在线清单并发送至各节点，供准备候选模型前保护在用版本。 */
    public void refresh() {
        if (runtime.enabled()) runtime.syncResidency(snapshot.execute(transaction -> capture()));
    }

    /**
     * 先保护当前已提交的生产版本及固定引用，再确认各节点已装载同一模型的在用版本。
     * 在审批写事务之外执行，原版本无法恢复时不得切换。
     *
     * @param model 待接管流量的候选模型
     */
    public void protectProduction(RuleModel model) {
        ModelKey candidate = runtime.boundKey(model);
        Residency online = snapshot.execute(transaction -> capture());
        runtime.syncResidency(online);
        for (ModelKey current : online.getModelsList()) {
            if (current.getModelId().equals(candidate.getModelId()) && !current.equals(candidate)) {
                runtime.requireReady(current);
            }
        }
    }

    /** 定时任务或持锁中的调用者触发后台核对，已有任务进行时跳过本轮，失败时保留上次确认的清单。 */
    @Scheduled(fixedDelayString = "${rule-engine.python-runtime.residency-poll-ms:15000}", initialDelay = 1000)
    public void poll() {
        if (!runtime.enabled() || !running.compareAndSet(false, true)) return;
        worker.execute(() -> {
            try { refresh(); }
            catch (RuntimeException error) { LOG.warn("同步 Python 在线版本清单失败，保留上次已确认清单", error); }
            finally { running.set(false); }
        });
    }

    /**
     * 在同一读快照收集已发布模型、在线规则和固定绑定制品的引用，并递归展开嵌套模型。
     *
     * @return 带数据库采集时间戳和去重执行身份的常驻清单
     */
    private Residency capture() {
        // An InnoDB read in this statement establishes the same MVCC snapshot as the collection timestamp.
        long stamp = jdbc.queryForObject("""
                SELECT CAST(UNIX_TIMESTAMP(CURRENT_TIMESTAMP(6))*1000000 AS SIGNED),
                       (SELECT id FROM rule_model ORDER BY id LIMIT 1)
                """, (row, index) -> row.getLong(1));
        Set<ModelKey> online = new LinkedHashSet<>();
        var seen = new HashSet<Version>();
        var pending = new ArrayDeque<Ref>();
        jdbc.query(FIELDS + " WHERE m.status=1 AND m.published_version=v.version", (RowCallbackHandler) row ->
                addVersion(row, false, seen, online, pending));
        jdbc.query("""
                WITH online_artifact AS (
                    SELECT artifact_id FROM rule_published WHERE status=1 AND artifact_id IS NOT NULL
                    UNION
                    SELECT v.artifact_id FROM rule_version_binding b JOIN rule_definition_version v ON v.id=b.snapshot_id
                    WHERE b.status=1 AND v.artifact_id IS NOT NULL
                )
                SELECT JSON_EXTRACT(c.metadata_json,'$.pythonModelRefs'), a.definition_id
                FROM online_artifact p JOIN decision_artifact a ON a.id=p.artifact_id
                JOIN decision_artifact_component c ON c.artifact_id=a.id
                WHERE c.component_type IN ('MODEL','RESOURCE_VERSION')
                  AND JSON_CONTAINS_PATH(c.metadata_json,'one','$.pythonModelRefs')
                """, (RowCallbackHandler) row -> enqueue(row.getString(1), row.getLong(2) <= 0, pending));
        var resolved = new HashSet<Ref>();
        while (!pending.isEmpty()) {
            Ref ref = pending.removeFirst();
            if (!resolved.add(ref)) continue;
            Integer number = ref.version;
            if (!ref.imported && ref.anchor != null) number = businessHead(ref);
            if (number == null || seen.contains(new Version(ref.model, number, ref.imported))) continue;
            jdbc.query(FIELDS + " WHERE v.model_id=? AND v.version=?", (RowCallbackHandler) row ->
                    addVersion(row, ref.imported, seen, online, pending), ref.model, number);
        }
        return Residency.newBuilder().setAsOfMicros(stamp).addAllModels(online).build();
    }

    /**
     * 根据本地治理锚点追踪同一业务版本的最新记录。
     *
     * @param ref 包含模型主键和业务版本锚点的引用
     * @return 该业务版本的发布版本号，已删除、失效或缺失时为空
     */
    private Integer businessHead(Ref ref) {
        var heads = jdbc.query("""
                SELECT h.deleted,h.effective_status,JSON_UNQUOTE(JSON_EXTRACT(h.snapshot_json,'$.publishedVersion'))
                FROM governed_resource_version a JOIN governed_resource_version h
                  ON h.governed_resource_id=a.governed_resource_id
                  AND COALESCE(h.business_version,h.version_no)=COALESCE(a.business_version,a.version_no)
                WHERE a.id=? AND a.resource_type='MODEL' AND a.resource_id=? ORDER BY h.version_no DESC LIMIT 1
                """, (row, n) -> row.getBoolean(1) || !Set.of("ACTIVE","ENABLED","PUBLISHED","1").contains(row.getString(2))
                ? null : row.getObject(3, Integer.class), ref.anchor, ref.model);
        return heads.isEmpty() ? null : heads.get(0);
    }

    /**
     * 对未处理过的模型版本校验 Python 签名并加入在线集合，再将其内部引用加入待办队列。
     *
     * @param row 含模型身份和嵌套引用的版本行
     * @param imported 是否来自导入制品，决定是否沿用固定版本
     * @param seen 已处理版本集合
     * @param online 要同步到各节点的执行身份集合
     * @param pending 待解析的模型引用队列
     * @throws SQLException 读取目标模型版本失败
     */
    private void addVersion(ResultSet row, boolean imported, Set<Version> seen, Set<ModelKey> online,
                            ArrayDeque<Ref> pending) throws SQLException {
        long id = row.getLong("model_id");
        if (!seen.add(new Version(id, row.getInt("version"), imported))) return;
        if (ModelFileFormat.PYTHON.equals(row.getString("model_format"))) {
            RuleModel model = new RuleModel();
            model.setId(id);
            model.setProjectId(row.getObject("project_id", Long.class));
            model.setModelDigest(row.getString("model_digest"));
            model.setModelConfig(row.getString("python_config"));
            online.add(runtime.boundKey(model));
        }
        enqueue(row.getString("model_refs"), imported, pending);
    }

    /**
     * 将制品或模型的引用索引解析为待处理项，保留来源与业务锚点。
     *
     * @param json 可为空的模型引用JSON数组
     * @param imported 是否来自导入制品，决定是否沿用固定版本
     * @param pending 待解析的模型引用队列
     */
    private static void enqueue(String json, boolean imported, ArrayDeque<Ref> pending) {
        if (json == null) return;
        for (JSONObject row : JSON.parseArray(json, JSONObject.class))
            pending.add(new Ref(row.getLong("modelId"), row.getInteger("version"), row.getLong("businessAnchor"), imported));
    }

    /** 服务销毁时停止后台同步线程，避免继续向运行时发起核对。 */
    @PreDestroy void close() { worker.shutdownNow(); }
}
