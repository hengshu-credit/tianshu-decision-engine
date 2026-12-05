package com.hengshucredit.rule.server.service.python;

import com.hengshucredit.rule.model.entity.RuleModel;
import com.hengshucredit.rule.server.python.protocol.ModelKey;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.artifact.Sha256Digests;
import com.hengshucredit.rule.server.service.PythonRuntimeFixture;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.Set;
import java.util.Map;
import java.util.HashMap;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.junit.Assert.*;

public class PythonResidencyMySqlTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();
    @Test public void mysqlCollectsCurrentCallableFixedAndImportedVersionsAndReleasesUnreferencedHistory() throws Exception {
        Assume.assumeTrue(Boolean.getBoolean("schemaUpgrade.integration"));
        String host = "jdbc:mysql://127.0.0.1:" + System.getenv().getOrDefault("SCHEMA_TEST_MYSQL_PORT", "3306") + "/";
        String options = "?allowPublicKeyRetrieval=true&useSSL=false";
        String user = System.getenv().getOrDefault("SCHEMA_TEST_MYSQL_USER", "root");
        String password = System.getenv().getOrDefault("SCHEMA_TEST_MYSQL_PASSWORD", "");
        String database = "ts_residency_it_" + UUID.randomUUID().toString().replace("-", "");
        var admin = new JdbcTemplate(new DriverManagerDataSource(host + options, user, password));
        admin.execute("CREATE DATABASE " + database);
        try (var remote = new PythonRuntimeFixture(temporary.newFolder("runtime").toPath())) {
            var source = new DriverManagerDataSource(host + database + options, user, password);
            var db = new JdbcTemplate(source);
            db.execute("CREATE TABLE rule_model(id BIGINT PRIMARY KEY,project_id BIGINT,published_version INT,status INT)");
            db.execute("CREATE TABLE rule_model_version(model_id BIGINT, version INT,model_format VARCHAR(20),model_digest VARCHAR(64),model_config JSON,runtime_constraints_json JSON,PRIMARY KEY(model_id,version))");
            db.execute("CREATE TABLE rule_published(artifact_id BIGINT,status INT)");
            db.execute("CREATE TABLE rule_version_binding(snapshot_id BIGINT,status INT)");
            db.execute("CREATE TABLE rule_definition_version(id BIGINT,artifact_id BIGINT)");
            db.execute("CREATE TABLE decision_artifact(id BIGINT,definition_id BIGINT)");
            db.execute("CREATE TABLE decision_artifact_component(artifact_id BIGINT,component_type VARCHAR(20),metadata_json JSON)");
            db.execute("CREATE TABLE governed_resource_version(id BIGINT,governed_resource_id BIGINT,resource_type VARCHAR(20),resource_id BIGINT,business_version INT,version_no INT,effective_status VARCHAR(16),deleted TINYINT,snapshot_json JSON)");
            db.update("INSERT INTO rule_model VALUES (1,7,3,1),(2,7,NULL,0)");
            var names = new HashMap<String,String>();
            for (int version=1; version<=4; version++) {
                String nested = version == 2 ? "{\"pythonModelRefs\":[{\"modelId\":2,\"version\":7}]}" : "{}";
                insertVersion(db, remote, names, 1, version, "v"+version, nested);
            }
            insertVersion(db, remote, names, 2, 7, "nested", "{}");
            db.update("INSERT INTO rule_published VALUES(10,1)");
            db.update("INSERT INTO rule_version_binding VALUES(21,1)");
            db.update("INSERT INTO rule_definition_version VALUES(21,11)");
            db.update("INSERT INTO decision_artifact VALUES(10,100),(11,101)");
            db.update("INSERT INTO decision_artifact_component VALUES(10,'MODEL',?),(11,'RESOURCE_VERSION',?)",
                    "{\"pythonModelRefs\":[{\"modelId\":1,\"version\":1}]}",
                    "{\"pythonModelRefs\":[{\"modelId\":1,\"version\":1,\"businessAnchor\":31}]}");
            db.update("INSERT INTO governed_resource_version VALUES (31,4,'MODEL',1,1,1,'ACTIVE',0,?), (32,4,'MODEL',1,1,2,'ACTIVE',0,?)",
                    "{\"publishedVersion\":1}", "{\"publishedVersion\":2}");
            var residency = new PythonResidencyService(db,remote.client,new DataSourceTransactionManager(source));
            try {
                assertSnapshot(residency,remote,names,Set.of("v1","v2","v3","nested"));
                db.update("UPDATE rule_published SET status=0");
                db.update("UPDATE decision_artifact SET definition_id=0 WHERE id=11");
                assertSnapshot(residency,remote,names,Set.of("v1","v3"));
                db.update("UPDATE rule_version_binding SET status=0");
                db.update("UPDATE rule_model SET published_version=4 WHERE id=1");
                assertSnapshot(residency,remote,names,Set.of("v4"));
            } finally { residency.close(); }
        } finally { admin.execute("DROP DATABASE " + database); }
    }

    private void insertVersion(JdbcTemplate db, PythonRuntimeFixture remote, Map<String,String> names,
                               long id, int version, String label, String refs) {
        var model = new RuleModel();
        model.setId(id);
        model.setProjectId(7L);
        byte[] body = ("# version " + label).getBytes(StandardCharsets.UTF_8);
        var config = remote.client.prepare(model, "score.py",body,PythonRuntimeFixture.controls());
        names.put(config.getString("executionDigest"),label);
        db.update("INSERT INTO rule_model_version VALUES(?,?,'PYTHON_PACKAGE',?,?,?)",
                id,version,Sha256Digests.bytes(body),CanonicalJson.write(config),refs);
    }

    private void assertSnapshot(PythonResidencyService service, PythonRuntimeFixture remote, Map<String,String> names, Set<String> expected) {
        remote.residency = null;
        service.refresh();
        assertNotNull(remote.residency);
        assertTrue(remote.residency.getAsOfMicros() > 0);
        assertEquals(expected,remote.residency.getModelsList().stream()
                .map(ModelKey::getExecutionDigest).map(names::get).collect(Collectors.toSet()));
    }
}
