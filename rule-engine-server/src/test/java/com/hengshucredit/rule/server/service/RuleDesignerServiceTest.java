package com.hengshucredit.rule.server.service;

import com.alibaba.fastjson.JSON;
import com.hengshucredit.rule.core.compiler.CompileResult;
import com.hengshucredit.rule.core.compiler.ScriptPassthroughCompiler;
import com.hengshucredit.rule.model.dto.*;
import com.hengshucredit.rule.model.entity.*;
import com.hengshucredit.rule.server.common.RuleGovernanceException;
import com.hengshucredit.rule.server.artifact.Sha256Digests;
import org.junit.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.util.ReflectionTestUtils;
import java.lang.reflect.Proxy;
import java.util.*;
import static org.junit.Assert.*;

public class RuleDesignerServiceTest {
    @Test public void foreignNamespaceIsRejectedBeforeCompileOrDraftWrite() {
        for (boolean save : new boolean[]{false, true}) {
            Fixture service = new Fixture(); service.namespaceRejected = true;
            try {
                assertEquals("REFERENCE_NAMESPACE_MIGRATION_REQUIRED", assertThrows(RuleGovernanceException.class,
                        () -> { if (save) service.save(30L, request("foreign")); else service.compile(30L, compileRequest("foreign")); }).getCode());
                assertEquals(0, service.previewCalls); assertEquals(0, service.saves); assertTrue(service.revisions.isEmpty());
            } finally { service.closeCompileExecutor(); }
        }
    }

    @Test public void foreignNamespaceIsRejectedBeforeSchedulingBackgroundCompile() {
        Fixture service = new Fixture(); service.namespaceRejected = true;
        try {
            assertEquals("REFERENCE_NAMESPACE_MIGRATION_REQUIRED", assertThrows(RuleGovernanceException.class,
                    () -> service.submitCompile(30L, compileRequest("foreign"))).getCode());
            assertEquals(0, service.previewCalls);
        } finally { service.closeCompileExecutor(); }
    }

    @Test
    public void compileCanRunInBackgroundAndExposeCompletedResult() throws Exception {
        Fixture service = new Fixture();
        try {
            RuleDesignerCompileTaskResponse submitted = service.submitCompile(30L, compileRequest("r1"));
            assertNotNull(submitted.getTaskId());
            assertTrue(List.of("PENDING", "RUNNING", "SUCCEEDED").contains(submitted.getStatus()));

            RuleDesignerCompileTaskResponse completed = submitted;
            long deadline = System.currentTimeMillis() + 2000;
            while (System.currentTimeMillis() < deadline
                    && !List.of("SUCCEEDED", "FAILED").contains(completed.getStatus())) {
                Thread.sleep(10);
                completed = service.getCompileTask(30L, submitted.getTaskId());
            }
            assertEquals("SUCCEEDED", completed.getStatus());
            assertTrue(completed.getResult().isCompileSuccess());
            assertEquals("return 42;", completed.getResult().getCompiledScript());
        } finally {
            service.closeCompileExecutor();
        }
    }

    @Test
    public void taskLookupDoesNotRevealWhetherAnotherRuleOwnsTheTask() {
        Fixture service = new Fixture();
        try {
            String taskId = service.submitCompile(30L, compileRequest("r1")).getTaskId();
            assertEquals(taskId, service.getCompileTask(30L, taskId).getTaskId());
            RuleGovernanceException foreign = assertThrows(RuleGovernanceException.class,
                    () -> service.getCompileTask(31L, taskId));
            RuleGovernanceException missing = assertThrows(RuleGovernanceException.class,
                    () -> service.getCompileTask(31L, "missing"));
            assertEquals(404, foreign.getHttpStatus());
            assertEquals("COMPILE_TASK_NOT_FOUND", foreign.getCode());
            assertEquals(foreign.getHttpStatus(), missing.getHttpStatus());
            assertEquals(foreign.getCode(), missing.getCode());
            assertEquals(foreign.getMessage(), missing.getMessage());
        } finally {
            service.closeCompileExecutor();
        }
    }

    @Test
    public void remoteTaskRetainsItsOwnerResultAndModelDigest() {
        Fixture reader = new Fixture();
        RuleDesignerDraftRequest save = request("remote-save");
        save.setCompileTaskId("remote-task");
        String payload = JSON.toJSONString(Map.of(
                "definitionId", 30L, "status", "SUCCEEDED", "modelDigest", Sha256Digests.text(save.getModelJson()),
                "submittedAt", 100L, "startedAt", 110L, "completedAt", 130L,
                "result", Map.of("compileSuccess", true, "compiledScript", "return 42;",
                        "compiledType", "QLEXPRESS", "preflightReport", new RulePreflightReport())));
        ReflectionTestUtils.setField(reader, "compileTaskRedis", new StringRedisTemplate() {
            @Override
            @SuppressWarnings("unchecked")
            public ValueOperations<String, String> opsForValue() {
                return (ValueOperations<String, String>) Proxy.newProxyInstance(ValueOperations.class.getClassLoader(),
                        new Class<?>[]{ValueOperations.class}, (proxy, method, args) -> {
                            assertEquals("get", method.getName());
                            assertEquals("rule:designer:compile:remote-task", args[0]);
                            return payload;
                        });
            }
        });
        try {
            RuleDesignerCompileTaskResponse task = reader.getCompileTask(30L, "remote-task");
            assertEquals("remote-task", task.getTaskId());
            assertEquals("SUCCEEDED", task.getStatus());
            assertEquals("return 42;", task.getResult().getCompiledScript());
            assertEquals(100L, task.getSubmittedAt());
            assertEquals(110L, task.getStartedAt());
            assertEquals(130L, task.getCompletedAt());
            assertEquals("COMPILE_TASK_NOT_FOUND", assertThrows(RuleGovernanceException.class,
                    () -> reader.getCompileTask(31L, "remote-task")).getCode());
            assertEquals("COMPILE_TASK_STALE", assertThrows(RuleGovernanceException.class,
                    () -> reader.save(31L, save)).getCode());
            save.setModelJson("{\"script\":\"return 43;\"}");
            assertEquals("COMPILE_TASK_STALE", assertThrows(RuleGovernanceException.class,
                    () -> reader.save(30L, save)).getCode());
            assertEquals(0, reader.saves);
            save.setModelJson("{\"script\":\"return 42;\"}");
            assertTrue(reader.save(30L, save).isCompileSuccess());
            assertEquals(0, reader.previewCalls);
            assertEquals(1, reader.saves);
        } finally {
            reader.closeCompileExecutor();
        }
    }

    @Test
    public void saveReusesMatchingCompletedCompileTask() throws Exception {
        Fixture service = new Fixture();
        try {
            RuleDesignerCompileTaskResponse submitted = service.submitCompile(30L, compileRequest("r1"));
            RuleDesignerCompileTaskResponse completed = submitted;
            long deadline = System.currentTimeMillis() + 2000;
            while (System.currentTimeMillis() < deadline
                    && !"SUCCEEDED".equals(completed.getStatus())) {
                Thread.sleep(10);
                completed = service.getCompileTask(30L, submitted.getTaskId());
            }
            assertEquals("SUCCEEDED", completed.getStatus());

            RuleDesignerDraftRequest save = request("reuse");
            save.setCompileTaskId(submitted.getTaskId());
            RuleDraftSaveResponse response = service.save(30L, save);
            assertTrue(response.isCompileSuccess());
            assertEquals(1, service.saves);
        } finally {
            service.closeCompileExecutor();
        }
    }

    @Test
    public void pureCompileReturnsScriptAndPreflightWithoutWrites() {
        Fixture service = new Fixture();
        service.governanceFailure = true;
        RuleDesignerCompileResponse result = service.compile(30L, request("r1"));
        assertTrue(result.isCompileSuccess());
        assertEquals("return 42;", result.getCompiledScript());
        assertFalse(result.getPreflightReport().isValid());
        assertTrue(service.revisions.isEmpty());
        assertTrue(service.operations.isEmpty());
        assertEquals(0, service.saves);
    }

    @Test
    public void newCreatesIndependentDraftAndRetryReturnsOriginalSnapshot() {
        Fixture service = new Fixture();
        RuleDesignerDraftRequest firstRequest = request("r1");
        RuleDraftSaveResponse first = service.save(30L, firstRequest);
        RuleDraftSaveResponse second = service.save(30L, request("r2"));
        assertNotEquals(first.getRevision().getId(), second.getRevision().getId());
        assertEquals(2, service.revisions.size());
        assertEquals(first, service.save(30L, firstRequest));
        assertEquals(2, service.saves);
        firstRequest.setModelJson("{\"script\":\"return 99;\"}");
        assertEquals("REQUEST_ID_REUSED", assertThrows(RuleGovernanceException.class,
                () -> service.save(30L, firstRequest)).getCode());
    }

    @Test
    public void overwriteChangesOnlySelectedDraftAndRejectsStaleLock() {
        Fixture service = new Fixture();
        RuleRevision first = service.save(30L, request("r1")).getRevision();
        RuleRevision second = service.save(30L, request("r2")).getRevision();
        RuleDesignerDraftRequest overwrite = request("r3");
        overwrite.setSaveMode("OVERWRITE");
        overwrite.setRevisionId(first.getId());
        overwrite.setLockVersion(first.getLockVersion());
        overwrite.setModelJson("{\"script\":\"return 99;\"}");
        RuleRevision updated = service.save(30L, overwrite).getRevision();
        assertEquals(first.getId(), updated.getId());
        assertEquals(Integer.valueOf(first.getLockVersion() + 1), updated.getLockVersion());
        assertEquals("{\"script\":\"return 42;\"}", service.revisions.get(second.getId()).getModelJson());
        assertEquals(2, service.revisions.size());
        overwrite.setRequestId("stale");
        assertEquals("DRAFT_LOCK_CONFLICT", assertThrows(RuleGovernanceException.class,
                () -> service.save(30L, overwrite)).getCode());
    }

    @Test
    public void unfinishedConfigurationCanBeSavedButPreflightStillBlocksPublication() {
        Fixture service = new Fixture();
        RuleDesignerDraftRequest invalid = request("invalid");
        invalid.setModelJson("{\"script\":\"return {\"}");
        assertFalse(service.compile(30L, invalid).isCompileSuccess());
        RuleDraftSaveResponse unfinished = service.save(30L, invalid);
        assertFalse(unfinished.isCompileSuccess());
        assertEquals("DRAFT", unfinished.getRevision().getState());
        assertEquals(invalid.getModelJson(), unfinished.getRevision().getModelJson());
        assertEquals("COMPILE_FAILED", unfinished.getIssues().get(0).getCode());
        assertEquals(1, unfinished.getIssues().size());
        assertFalse(service.compile(30L, invalid).getPreflightReport().isValid());
        assertEquals(unfinished, service.save(30L, invalid));
        assertEquals(1, service.saves);
        service.governanceFailure = true;
        RuleDraftSaveResponse saved = service.save(30L, request("valid"));
        assertTrue(saved.isCompileSuccess());
        assertEquals("DRAFT", saved.getRevision().getState());
        assertEquals("DEPENDENCY_NOT_FOUND", saved.getIssues().get(0).getCode());
    }

    private static RuleDesignerDraftRequest request(String key) {
        RuleDesignerDraftRequest request = new RuleDesignerDraftRequest();
        request.setSaveMode("NEW");
        request.setRequestId(key);
        request.setModelJson("{\"script\":\"return 42;\"}");
        return request;
    }

    private static RuleDesignerCompileRequest compileRequest(String key) {
        RuleDesignerCompileRequest request = new RuleDesignerCompileRequest();
        request.setModelJson("{\"script\":\"return 42;\"}");
        return request;
    }

    private static class Fixture extends RuleDesignerService {
        boolean namespaceRejected;
        int previewCalls;
        protected void requireLocalNamespace(RuleRevision revision) {
            if (namespaceRejected) throw new RuleGovernanceException(409, "REFERENCE_NAMESPACE_MIGRATION_REQUIRED", "请使用离线配置迁移", List.of());
        }
        final Map<Long, RuleRevision> revisions = new LinkedHashMap<>();
        final Map<String, RuleDesignerSaveOperation> operations = new HashMap<>();
        boolean governanceFailure;
        int saves;
        @Override protected void lockDefinition(Long id) { }
        @Override protected String actor() { return "editor"; }
        @Override protected RuleDesignerSaveOperation findOperation(Long id, String key) { return operations.get(key); }
        @Override protected void insertOperation(RuleDesignerSaveOperation operation) { operations.put(operation.getRequestId(), operation); }
        Fixture() {
            // 通过实际草稿准备入口验证入队、同步编译和保存前的来源检查。
            var lifecycle = new RuleLifecycleService() {
                @Override protected RuleDefinition loadDefinition(Long id) {
                    var definition = new RuleDefinition(); definition.setId(id); return definition;
                }
                @Override protected RuleDefinitionContent loadContent(Long id) { return null; }
                @Override protected void requireLocalWorkspace(RuleDefinition definition, RuleDefinitionContent content) {
                    assertNull(content);
                }
                @Override protected void requireLocalNamespace(RuleDefinition definition, RuleRevision revision) {
                    Fixture.this.requireLocalNamespace(revision);
                }
            };
            org.springframework.test.util.ReflectionTestUtils.setField(this, "lifecycleService", lifecycle);
        }
        @Override protected RulePreflightReport preview(RuleRevision revision) {
            previewCalls++;
            CompileResult result = new ScriptPassthroughCompiler().compile(revision.getModelJson());
            RulePreflightReport report = new RulePreflightReport();
            if (result.isSuccess()) {
                report.setCompiledScript(result.getCompiledScript());
                report.setCompiledType(result.getCompiledType());
            } else report.getErrors().add(RuleValidationIssue.error("COMPILE_FAILED", "$", result.getErrorMessage()));
            if (governanceFailure) report.getErrors().add(RuleValidationIssue.error("DEPENDENCY_NOT_FOUND", "$", "missing"));
            report.setValid(report.getErrors().isEmpty());
            return report;
        }
        @Override protected void insertDraft(RuleRevision revision) {
            revision.setId((long) revisions.size() + 1);
            revisions.put(revision.getId(), copy(revision));
        }
        @Override protected RuleRevision editable(Long id, Long revisionId) {
            RuleRevision revision = revisions.get(revisionId);
            if (revision == null || !id.equals(revision.getDefinitionId()) || !"DRAFT".equals(revision.getState()))
                throw new RuleGovernanceException(409, "FROZEN_REVISION_WRITE_REJECTED", "frozen", List.of());
            return copy(revision);
        }
        @Override protected RuleDraftSaveResponse saveDraft(RuleDraftSaveRequest request) {
            RuleRevision revision = copy(revisions.get(request.getRevisionId()));
            revision.setModelJson(request.getModelJson());
            revision.setLockVersion(request.getLockVersion() + 1);
            revisions.put(revision.getId(), copy(revision));
            saves++;
            RuleDraftSaveResponse response = new RuleDraftSaveResponse();
            response.setRevision(revision);
            response.setDesignVersion(saves);
            CompileResult compiled = new ScriptPassthroughCompiler().compile(request.getModelJson());
            response.setCompileSuccess(compiled.isSuccess());
            response.setCompileMessage(compiled.getErrorMessage());
            if (!compiled.isSuccess()) response.setIssues(List.of(
                    RuleValidationIssue.error("COMPILE_FAILED", "$.script", compiled.getErrorMessage())));
            return response;
        }
        @Override protected RuleDraftSaveResponse saveDraft(RuleDraftSaveRequest request,
                                                             CompileResult precompiled) {
            return saveDraft(request);
        }
        @Override protected void recordSave(RuleRevision revision, String mode) { }
        private RuleRevision copy(RuleRevision revision) { return JSON.parseObject(JSON.toJSONString(revision), RuleRevision.class); }
    }
}
