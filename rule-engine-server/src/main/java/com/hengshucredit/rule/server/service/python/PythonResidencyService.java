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

/** MySQL is authoritative for hot production versions. Only small identities and reference indexes cross the network. */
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

    public PythonResidencyService(JdbcTemplate jdbc, PythonRuntimeClient runtime, PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.runtime = runtime;
        snapshot = new TransactionTemplate(transactions);
        snapshot.setReadOnly(true);
        snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        snapshot.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    private record Version(long id, int version, boolean imported) {}
    private record Ref(long model, int version, Long anchor, boolean imported) {}

    public void refresh() {
        if (runtime.enabled()) runtime.syncResidency(snapshot.execute(transaction -> capture()));
    }

    @Scheduled(fixedDelayString = "${rule-engine.python-runtime.residency-poll-ms:15000}", initialDelay = 1000)
    public void poll() {
        if (!runtime.enabled() || !running.compareAndSet(false, true)) return;
        worker.execute(() -> {
            try { refresh(); }
            catch (RuntimeException error) { LOG.warn("同步 Python 在线版本清单失败，保留上次已确认清单", error); }
            finally { running.set(false); }
        });
    }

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

    private static void enqueue(String json, boolean imported, ArrayDeque<Ref> pending) {
        if (json == null) return;
        for (JSONObject row : JSON.parseArray(json, JSONObject.class))
            pending.add(new Ref(row.getLong("modelId"), row.getInteger("version"), row.getLong("businessAnchor"), imported));
    }

    @PreDestroy void close() { worker.shutdownNow(); }
}
