package com.hengshucredit.rule.server.governance;

import com.hengshucredit.rule.model.entity.GovernanceApprovalRequest;
import com.hengshucredit.rule.model.entity.RuleModel;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.artifact.Sha256Digests;
import com.hengshucredit.rule.server.security.ConsolePermissionService;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import com.hengshucredit.rule.server.service.PythonRuntimeFixture;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.*;

public class PythonModelRolloutsTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    @Test public void failedWarmupKeepsOriginalDecisionAndRetryRevalidatesFrozenCandidateAndReviewer() throws Exception {
        JdbcTemplate db = new JdbcTemplate(new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", ""));
        db.execute("CREATE TABLE governance_approval_request (id BIGINT PRIMARY KEY)");
        db.update("INSERT INTO governance_approval_request VALUES (19)");
        String ddl = new ClassPathResource("sql/schema.sql").getContentAsString(StandardCharsets.UTF_8);
        String create = ddl.substring(ddl.indexOf("CREATE TABLE IF NOT EXISTS `rule_python_model_rollout`"));
        db.execute(create.substring(0,create.indexOf("ENGINE=InnoDB")));
        var request = new GovernanceApprovalRequest();
        var grants = new AtomicBoolean(true);
        var projects = new ConsoleProjectAccess();
        ReflectionTestUtils.setField(projects, "permissions", new ConsolePermissionService() {
            @Override public ConsoleProjectAccess.Scope scope(Long userId) {
                return new ConsoleProjectAccess.Scope(userId, Set.of(7L),
                        grants.get() ? Set.of("approval:approve","model:approve") : Set.of());
            }
        });
        var rollouts = new PythonModelRollouts();
        try (var mockRuntime = new PythonRuntimeFixture(temp.getRoot().toPath())) {
            var model = new RuleModel(); model.setId(5L); model.setProjectId(7L); model.setScope("PROJECT");
            model.setModelFormat("PYTHON_PACKAGE"); byte[] content = {1,2,3};
            model.setModelDigest(Sha256Digests.bytes(content));
            model.setModelConfig(CanonicalJson.write(mockRuntime.client.prepare(model, "main.py", content, PythonRuntimeFixture.controls())));
            request.setId(19L); request.setResourceId(5L); request.setResourceType("MODEL"); request.setStatus("PENDING");
            request.setProjectId(7L); request.setBaseVersionId(4L); request.setSubmittedSnapshotJson(CanonicalJson.write(model));
            request.setSnapshotDigest(Sha256Digests.text(request.getSubmittedSnapshotJson()));
            var snapshot = ResourceSnapshot.ofJson(request.getSubmittedSnapshotJson());
            var applied = new AtomicBoolean();
            var approvals = new GovernanceApprovalService() {
                @Override protected GovernanceApprovalRequest requireRequest(Long id) { return request; }
                @Override public void finishPythonRollout(long id, String token) {
                    var decision = rollouts.lockReady(request, token);
                    rollouts.complete(decision, () -> {
                        PythonModelRollouts.requireReadyDecision(model);
                        assertEquals(Long.valueOf(28L), projects.current().userId());
                        assertEquals("reviewer", decision.reviewer());
                        assertEquals("approved score", decision.comment());
                        applied.set(true); return null;
                    });
                    rollouts.finished(id,true);
                }
            };
            ReflectionTestUtils.setField(rollouts, "jdbc", db);
            ReflectionTestUtils.setField(rollouts, "projects", projects);
            ReflectionTestUtils.setField(rollouts, "approvals", approvals);
            ReflectionTestUtils.setField(rollouts, "runtime", mockRuntime.client);
            var phases = new java.util.ArrayList<String>();
            var manager = new org.springframework.jdbc.datasource.DataSourceTransactionManager(db.getDataSource());
            var protection = new com.hengshucredit.rule.server.service.python.PythonResidencyService(db, mockRuntime.client, manager) {
                @Override public void protectProduction(RuleModel candidate) {
                    assertEquals(model.getId(), candidate.getId());
                    assertFalse(applied.get());
                    phases.add("protect");
                }
                @Override public void refresh() {
                    assertTrue(applied.get());
                    phases.add("switched");
                }
            };
            ReflectionTestUtils.setField(rollouts, "residency", protection);
            assertTrue(projects.withRecordedReviewer(28, () -> rollouts.enqueue(request,"reviewer","approved score",snapshot)));
            assertFalse(projects.withRecordedReviewer(31, () -> rollouts.enqueue(request,"second","replacement comment",snapshot)));
            mockRuntime.ready = false;
            rollouts.runOne();
            assertFalse(applied.get());
            assertEquals("FAILED", rollouts.status(19,5).get("state"));
            assertEquals(java.util.List.of("protect"), phases);
            assertEquals("PENDING", request.getStatus());
            mockRuntime.ready = true;
            assertTrue(projects.withRecordedReviewer(28, () -> rollouts.enqueue(request,"renamed","new comment",snapshot)));
            rollouts.runOne();
            assertTrue(applied.get());
            assertEquals("COMPLETED", rollouts.status(19,5).get("state"));
            assertEquals(java.util.List.of("protect", "protect", "switched"), phases);
            assertThrows(IllegalStateException.class, () -> PythonModelRollouts.requireReadyDecision(model));
            request.setId(20L); applied.set(false);
            db.update("INSERT INTO governance_approval_request VALUES (20)");
            projects.withRecordedReviewer(28, () -> rollouts.enqueue(request,"reviewer","approved score",snapshot));
            grants.set(false); rollouts.runOne();
            assertFalse(applied.get());
            assertEquals("INVALID", rollouts.status(20,5).get("state"));
            grants.set(true);
            assertThrows(IllegalStateException.class, () -> projects.withRecordedReviewer(28,
                    () -> rollouts.enqueue(request,"reviewer","retry invalidated approval",snapshot)));
        } finally { rollouts.close(); db.execute("DROP ALL OBJECTS"); }
    }
}
