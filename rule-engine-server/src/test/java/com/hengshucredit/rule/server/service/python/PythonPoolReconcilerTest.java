package com.hengshucredit.rule.server.service.python;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.google.protobuf.ByteString;
import com.hengshucredit.rule.server.python.protocol.Document;
import com.hengshucredit.rule.server.python.protocol.PythonRuntimeGrpc;
import com.hengshucredit.rule.server.python.protocol.RetireDraftRequest;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import com.hengshucredit.rule.server.service.RuleModelService;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.stub.StreamObserver;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Path;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

public class PythonPoolReconcilerTest {
    private final String digest = "d".repeat(64);
    private final AtomicInteger calls = new AtomicInteger();
    private JdbcTemplate jdbc;
    private PythonRuntimeClient client;
    private PythonPoolReconciler reconciler;
    private Server grpc;
    private JSONObject original;

    @Before public void setUp() throws Exception {
        grpc = ServerBuilder.forPort(0).addService(new PythonRuntimeGrpc.PythonRuntimeImplBase() {
            @Override public void retireDrafts(RetireDraftRequest req, StreamObserver<Document> response) {
                assertEquals("11", req.getProjectId());
                assertEquals(digest, req.getWithdrawn(0).getExecutionDigest());
                calls.incrementAndGet();
                response.onNext(Document.newBuilder().setJson(ByteString.copyFromUtf8(
                        JSON.toJSONString(Map.of("versions", Map.of(digest, "RETIRED"))))).build());
                response.onCompleted();
            }
        }).build().start();
        client = new PythonRuntimeClient("127.0.0.1:" + grpc.getPort(), "a".repeat(32), "b".repeat(32),
                "local-test-key", Path.of("."), "", false, 4, 3);
        jdbc = new JdbcTemplate(new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID()
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""));
        jdbc.execute("CREATE TABLE governed_resource(id BIGINT,project_id BIGINT,resource_type VARCHAR,resource_id BIGINT)");
        jdbc.execute("CREATE TABLE governance_approval_request(id BIGINT,project_id BIGINT,actor_user_id BIGINT,resource_id BIGINT,resource_type VARCHAR,"
                + "status VARCHAR,draft_snapshot_json CLOB,submitted_snapshot_json CLOB)");
        jdbc.execute("CREATE TABLE rule_model(id BIGINT,project_id BIGINT,model_format VARCHAR,model_file_name VARCHAR,model_digest VARCHAR,model_config CLOB)");
        jdbc.execute("CREATE TABLE rule_model_version(model_id BIGINT,model_format VARCHAR,model_file_name VARCHAR,model_digest VARCHAR,model_config CLOB,execution_snapshot_json CLOB)");
        jdbc.execute("CREATE TABLE governed_resource_version(governed_resource_id BIGINT,snapshot_json CLOB)");
        jdbc.execute("CREATE TABLE rule_python_model_rollout(model_id BIGINT,execution_digest VARCHAR,state VARCHAR)");
        jdbc.update("INSERT INTO governed_resource VALUES(1,11,'MODEL',17)");
        var cfg = new JSONObject(new LinkedHashMap<>(Map.of("executionVersion", "1", "executionDigest", digest,
                "envDigest", "e".repeat(64), "environmentVersionId", "old-env", "baseProfileDigest", "f".repeat(64),
                "packageDigest", "a".repeat(64))));
        cfg.put("signature", client.mac(List.of("tianshu.python.binding.v1", "11", "17", cfg)));
        original = new JSONObject(new LinkedHashMap<>(Map.of("id", 17, "projectId", 11, "modelFormat", "PYTHON_PACKAGE",
                "modelDigest", "a".repeat(64), "modelConfig", cfg.toJSONString())));
        jdbc.update("INSERT INTO governance_approval_request VALUES(77,11,1,17,'MODEL','CANCELLED',?,NULL)", original.toJSONString());
        var access = new ConsoleProjectAccess() {
            @Override public Scope current() {
                return new Scope(1L, Set.of(11L), Set.of("model:python-code", "model:approve", "approval:approve",
                        "account:manage", "role:manage"), true, true, Map.of());
            }
        };
        var models = new RuleModelService();
        ReflectionTestUtils.setField(models, "modelProjects", access);
        reconciler = new PythonPoolReconciler(jdbc, client, access, models, 0);
    }

    @After public void close() throws Exception {
        client.close();
        grpc.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
    }

    @Test public void retiresOnlyWithdrawnSignedExactVersionOverRealGrpc() {
        var result = reconciler.retire(17L, 77L, new PythonPoolReconciler.Request(digest));
        assertEquals("RETIRED", result.getData().get(0).get("state"));
        assertEquals(1, calls.get());
        assertThrows(IllegalArgumentException.class,
                () -> reconciler.retire(17L, 77L, new PythonPoolReconciler.Request("e".repeat(64))));
        jdbc.update("UPDATE governance_approval_request SET status='PENDING' WHERE id=77");
        assertThrows(IllegalArgumentException.class,
                () -> reconciler.retire(17L, 77L, new PythonPoolReconciler.Request(digest)));
        assertEquals(1, calls.get());
    }

    @Test public void preservesRetainedSnapshotAndApprovalAndRolloutReferences() {
        String cfg = original.getString("modelConfig");
        jdbc.update("INSERT INTO rule_model_version VALUES(17,'PYTHON_PACKAGE','score.py',?,?,?)",
                original.getString("modelDigest"), cfg, JSON.toJSONString(Map.of("model", original)));
        blocked();
        jdbc.update("DELETE FROM rule_model_version");
        jdbc.update("INSERT INTO governed_resource_version VALUES(1,?)", original.toJSONString());
        blocked();
        jdbc.update("DELETE FROM governed_resource_version");
        jdbc.update("INSERT INTO governance_approval_request VALUES(78,11,1,17,'MODEL','EDITING',?,NULL)", original.toJSONString());
        blocked();
        jdbc.update("DELETE FROM governance_approval_request WHERE id=78");
        jdbc.update("INSERT INTO rule_python_model_rollout VALUES(17,?,'READY')", digest);
        blocked();
        jdbc.update("DELETE FROM rule_python_model_rollout");
        jdbc.update("INSERT INTO rule_model VALUES(17,11,'PYTHON_PACKAGE','score.py',?,?)",
                original.getString("modelDigest"), cfg);
        blocked();
    }

    @Test public void ambiguousHistoryAndTamperedBindingCannotReleaseCapacity() {
        jdbc.update("INSERT INTO governed_resource_version VALUES(1,'{}')");
        blocked();
        jdbc.update("DELETE FROM governed_resource_version");
        var cfg = JSON.parseObject(original.getString("modelConfig"));
        cfg.put("envDigest", "bad");
        original.put("modelConfig", cfg.toJSONString());
        jdbc.update("UPDATE governance_approval_request SET draft_snapshot_json=?", original.toJSONString());
        blocked();
    }

    private void blocked() {
        assertThrows(IllegalArgumentException.class,
                () -> reconciler.retire(17L, 77L, new PythonPoolReconciler.Request(digest)));
        assertEquals(0, calls.get());
    }
}
