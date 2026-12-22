package com.hengshucredit.rule.server.ruletest;

import com.hengshucredit.rule.model.dto.RuleTestExecutionIdentity;
import com.hengshucredit.rule.model.dto.RuleTestSchema;
import com.hengshucredit.rule.model.entity.RuleExperiment;
import com.hengshucredit.rule.server.security.ConsoleAccessDeniedException;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import com.hengshucredit.rule.server.security.ConsoleResourceAccess;
import com.hengshucredit.rule.server.service.ModelFileStore;
import org.junit.Test;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

public class ExperimentPreviewTest {
    @Test public void newConfigurationUsesOnlyOfflineSingleAndRejectsChangedGroupsOrBadInput() {
        var projects = new ConsoleProjectAccess() {
            @Override public Scope current() { return new Scope(12L, Set.of(7L), Set.of("experiment:create", "rule:view")); }
        };
        var resources = new ConsoleResourceAccess(projects, null, null) {
            @Override public void require(String type, Long id, String action) {
                assertEquals("EXPERIMENT", type);
                assertEquals("edit", action);
                throw new ConsoleAccessDeniedException("未授权的原实验");
            }
        };
        var access = new TestRunAccess(projects, resources, null, null);
        RuleExperiment form = new RuleExperiment();
        form.setProjectId(7L);
        var data = new TestRunDataService() {
            @Override RuleTestSchema previewExperiment(RuleExperiment preview) {
                assertSame(form, preview);
                assertTrue(ModelFileStore.isLocalOnly());
                assertTrue(TestRunQueues.isolated());
                var identity = new RuleTestExecutionIdentity();
                identity.setModelDigest("current");
                identity.setSourceType("PREVIEW");
                var schema = new RuleTestSchema();
                schema.setExecutionIdentity(identity);
                return prepare(schema, true, true);
            }
        };
        var calls = new AtomicInteger();
        var engine = new TestRunEngine(null, null, null, null, null, null, null, null) {
            @Override Map<String,Object> previewExperiment(RuleExperiment preview, TestRunRequest input, RuleTestSchema schema) {
                assertSame(form, preview);
                assertTrue(ModelFileStore.isLocalOnly());
                assertTrue(TestRunQueues.isolated());
                assertTrue(input.offline());
                assertFalse(input.batch());
                assertNull(input.targetId());
                assertEquals(Long.valueOf(7), input.projectId());
                calls.incrementAndGet();
                return Map.of("groupCode", "champion");
            }
        };
        try (var queues = new TestRunQueues(projects)) {
            var service = new TestRunService(null, access, data, engine, projects, null, queues, null, null, null);
            var identity = service.previewSchema(form).getExecutionIdentity();
            Map<String,Object> params = Map.of("create_time", "2026-01-02 12:34:56", "trace_id", "preview", "__route_random", 0);
            var command = new TestRunController.ExperimentPreview(form, identity.getModelDigest(), params);
            assertEquals("champion", service.previewExperiment(command).get("groupCode"));
            assertThrows(IllegalArgumentException.class, () -> service.previewExperiment(
                    new TestRunController.ExperimentPreview(form, "old", params)));
            assertThrows(IllegalArgumentException.class, () -> service.previewExperiment(
                    new TestRunController.ExperimentPreview(form, "current", Map.of("trace_id", "missing-time"))));
            form.setId(93L);
            assertThrows(ConsoleAccessDeniedException.class, () -> service.previewSchema(form));
            assertThrows(ConsoleAccessDeniedException.class, () -> service.previewExperiment(command));
            assertEquals(1, calls.get());
        }
    }
}
