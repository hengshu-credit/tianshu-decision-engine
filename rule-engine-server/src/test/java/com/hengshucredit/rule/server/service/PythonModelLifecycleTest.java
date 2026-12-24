package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.model.entity.RuleModel;
import com.hengshucredit.rule.server.artifact.Sha256Digests;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import com.hengshucredit.rule.server.upload.UploadScanProperties;
import com.hengshucredit.rule.server.upload.UploadSecurity;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.LinkedHashMap;
import com.hengshucredit.rule.model.entity.RuleModelInputField;
import com.hengshucredit.rule.model.entity.RuleModelOutputField;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.controller.RuleModelController;
import com.hengshucredit.rule.server.governance.GovernanceApprovalService;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.Assert.*;

public class PythonModelLifecycleTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    @Test public void omittedWarmupCasesStillPrepareAndVerifyTheContractWithoutClaimingATestPass() throws Exception {
        try (var remote = new PythonRuntimeFixture(temporary.newFolder("optional").toPath())) {
            var model = new RuleModel();
            model.setId(42L); model.setProjectId(7L); model.setScope("PROJECT");
            byte[] bytes = "def score(data): return {'score': 7}".getBytes(StandardCharsets.UTF_8);
            model.setModelDigest(Sha256Digests.bytes(bytes));
            var controls = PythonRuntimeFixture.controls();
            controls.remove("warmupCases");
            var prepared = remote.client.prepare(model, "myscore.py", bytes, PythonModelContract.controls(controls));
            PythonModelContract.apply(model, prepared);
            PythonModelContract.verify(model);
            assertEquals("NOT_PROVIDED", com.alibaba.fastjson.JSON.parseObject(model.getValidationReportJson()).getString("sampleStatus"));
            assertTrue(remote.client.managementControls(model).getJSONArray("warmupCases").isEmpty());
            assertEquals("score", model.getOutputFields().get(0).getFieldName());
            controls.put("warmupCases", List.of(Map.of("input", Map.of())));
            assertThrows(IllegalArgumentException.class, () -> PythonModelContract.controls(controls));
            controls.put("warmupCases", List.of());
            controls.remove("entrypoint");
            assertThrows(IllegalArgumentException.class, () -> PythonModelContract.controls(controls));
        }
    }

    @Test public void initialWorkspaceKeepsExactWarmupNumbersInsideAJsonStringUntilItHasAModelId() {
        var original = PythonRuntimeFixture.controls();
        var value = new java.math.BigDecimal("0.123456789012345678901234567");
        original.put("warmupCases", List.of(Map.of("input", Map.of(), "expected", Map.of("numericResult", value))));
        Object pending = ReflectionTestUtils.invokeMethod(new RuleModelService(), "pendingPythonFile",
                CanonicalJson.write(original), "a".repeat(64), null);
        assertEquals("PYTHON", ReflectionTestUtils.getField(pending, "modelType"));
        Object metadata = ReflectionTestUtils.getField(pending, "modelConfig");
        var projection = com.alibaba.fastjson.JSON.parseObject(CanonicalJson.write(metadata));
        assertTrue(projection.get("pendingControlsJson") instanceof String);
        var restored = com.alibaba.fastjson.JSON.parseObject(projection.getString("pendingControlsJson"));
        assertEquals(value, restored.getJSONArray("warmupCases").getJSONObject(0).getJSONObject("expected").getBigDecimal("numericResult"));
    }

    @Test public void scannedPythonSourceCanBeReadOnlyThroughItsOwnerAndFrozenDigest() {
        var scanner = new UploadSecurity(new UploadScanProperties()) {
            @Override public Result scan(byte[] bytes) { return new Result("CLEAN", "OK"); }
        };
        try {
            var store = new ModelFileStore(temporary.getRoot().toString(), 1024, 0, scanner);
            byte[] source = "def score(data):\n    return {'score': 7}\n".getBytes(StandardCharsets.UTF_8);
            String reference = store.accept(7L, "myscore.py", source);
            String digest = Sha256Digests.bytes(source);
            assertEquals(digest, ModelFileStore.contentDigest(reference));
            assertArrayEquals(source, ModelFileStore.bytes(store, 7L, "myscore.py", "PYTHON_PACKAGE", reference, digest));
            assertThrows(IllegalArgumentException.class, () -> ModelFileStore.bytes(store, 8L, "myscore.py", "PYTHON_PACKAGE", reference, digest));
            assertThrows(IllegalArgumentException.class, () -> ModelFileStore.bytes(store, 7L, "other.onnx", "ONNX", reference, digest));
            assertThrows(IllegalArgumentException.class, () -> store.accept(7L, "fake.zip", source));
        } finally { scanner.close(); }
    }

    @Test public void disabledPythonExecutionRejectsFrozenModelsBeforeAnyNativeExecutor() {
        var model = new RuleModel();
        model.setId(8L);
        model.setModelFormat("PYTHON_PACKAGE");
        model.setModelContent("immutable model reference");
        model.setInputFields(List.of());
        model.setOutputFields(List.of());
        var failure = assertThrows(com.hengshucredit.rule.model.PlatformException.class,
                () -> new RuleModelService().executeSnapshot(model, Map.of(), Map.of()));
        assertEquals(com.hengshucredit.rule.model.PlatformCode.SERVICE_UNAVAILABLE, failure.platformStatus());
        assertTrue(failure.getDetail(), failure.getDetail().contains("Python Runtime"));
    }

    @Test public void projectOverrideCannotGrantTrustedPythonCodePrivileges() {
        String code = "model:python-code";
        var scoped = new ConsoleProjectAccess.Scope(10L, Set.of(7L), Set.of("model:upload"),
                false, true, Map.of(7L, Map.of(code, "ALLOW")));
        assertFalse(scoped.can(code, 7L));
        var partial = new ConsoleProjectAccess.Scope(10L, Set.of(), Set.of("model:upload", code), true, true, Map.of());
        assertFalse(partial.can(code, 7L));
        var trusted = new ConsoleProjectAccess.Scope(10L, Set.of(),
                Set.of("account:manage", "role:manage", code), true, true, Map.of());
        assertTrue(trusted.can(code, 7L));
    }

    @Test public void exactPythonInputsKeepMissingNullAndFalseIncludingManagedReferences() {
        RuleModelInputField absent = input("absent"), nil = input("nil"), zero = input("zero");
        RuleModelInputField blank = input("blank"), falsy = input("no"), nested = input("mapped"), missingRef = input("missingRef");
        nil.setDefaultValue("42");
        nested.setSourceOperand("{\"kind\":\"REFERENCE\",\"refType\":\"VARIABLE\",\"refId\":5,\"relativePath\":\".values[0]\"}");
        missingRef.setVarId(6L); missingRef.setRefType("VARIABLE");
        var input = new LinkedHashMap<String,Object>();
        input.put("nil",null); input.put("zero",0); input.put("blank",""); input.put("no",false);
        var refs = Map.<String,Object>of("VARIABLE:5", Map.of("values", java.util.Arrays.asList(null, "ignored")));
        Map<String,Object> actual = PythonModelInputs.bind(List.of(absent,nil,zero,blank,falsy,nested,missingRef), input, refs, null, null);
        var expected = new LinkedHashMap<>(input); expected.put("mapped",null);
        assertEquals(expected, actual);
    }

    @Test public void governedReplacementPreservesBoundFieldsAndExecutesExactSignedVersion() throws Exception {
        var scanner = new UploadSecurity(new UploadScanProperties()) {
            @Override public Result scan(byte[] bytes) { return new Result("CLEAN", "OK"); }
        };
        try (var remote = new PythonRuntimeFixture(temporary.newFolder("exchange").toPath())) {
            var service = new RuleModelService();
            ReflectionTestUtils.setField(service, "modelFiles", new ModelFileStore(temporary.newFolder("files").toString(), 4096, 0, scanner));
            ReflectionTestUtils.setField(service, "pythonRuntime", remote.client);
            ReflectionTestUtils.setField(service, "modelProjects", new ConsoleProjectAccess() {
                @Override public Scope current() { return new Scope(17L, Set.of(), Set.of("model:replace", "model:python-code", "account:manage", "role:manage"), true, true, Map.of()); }
            });
            var model = new RuleModel(); model.setId(42L); model.setProjectId(7L); model.setScope("PROJECT"); model.setModelCode("risk");
            var score = new RuleModelOutputField(); score.setId(123L); score.setFieldName("score"); score.setRecordResult(true);
            model.setOutputFields(List.of(score)); model.setInputFields(List.of());
            byte[] packageBytes = "def score(data): return {'score': 7}".getBytes(StandardCharsets.UTF_8);
            var controls = PythonRuntimeFixture.controls(); controls.put("signature", "untrusted"); controls.put("projectId", "8");
            service.preparePythonReplacement(model, "myscore.py", packageBytes, controls);
            assertEquals("PYTHON", model.getModelType());
            assertEquals("PASSED", com.alibaba.fastjson.JSON.parseObject(model.getValidationReportJson()).getString("sampleStatus"));
            assertEquals("42", remote.prepared.getModelId()); assertEquals("7", remote.prepared.getProjectId());
            assertFalse(remote.prepared.getConfigJson().toStringUtf8().contains("untrusted"));
            assertEquals(Long.valueOf(123),model.getOutputFields().get(0).getId());
            assertTrue(model.getOutputFields().get(0).getRecordResult());
            String firstConfig = model.getModelConfig();
            assertFalse(firstConfig.contains("warmupCases"));
            assertEquals(1, remote.client.managementControls(model).getJSONArray("warmupCases").size());
            service.preparePythonReplacement(model, "myscore.py", packageBytes, null);
            assertEquals(firstConfig, model.getModelConfig());
            var input = new LinkedHashMap<String,Object>(); input.put("age", null);
            var result = service.executeSnapshot(model, input, Map.of());
            assertEquals(Map.of("score", 7), result.get("outputs"));
            assertEquals("{\"age\":null}", remote.inferred.getInputJson().toStringUtf8());
            service.executeSnapshot(model, new BoundModelInputs(input, Map.of(), Map.of(), true, true), Map.of());
            assertEquals(1,remote.previewCalls.get());
            assertEquals(1,remote.inferenceCalls.get());
            remote.outcome = "TIMEOUT";
            assertThrows(RuntimeException.class, () -> service.executeSnapshot(model, Map.of(), Map.of()));
            model.setProjectId(8L);
            assertThrows(IllegalArgumentException.class, () -> service.verifyPythonBinding(model));
            model.setProjectId(7L);
            model.setInputSchemaJson("{}");
            assertThrows(IllegalArgumentException.class, () -> service.verifyPythonBinding(model));
        } finally { scanner.close(); }
    }

    private static RuleModelInputField input(String name) {
        var field = new RuleModelInputField(); field.setFieldName(name); return field;
    }

    @Test public void environmentMigrationReusesTheSignedFileAndPrivateCasesAndRejectsContractChanges() throws Exception {
        var scanner = new UploadSecurity(new UploadScanProperties()) {
            @Override public Result scan(byte[] bytes) { return new Result("CLEAN", "OK"); }
        };
        try (var remote = new PythonRuntimeFixture(temporary.newFolder("migration-exchange").toPath())) {
            var service = new RuleModelService();
            ReflectionTestUtils.setField(service,"modelFiles",new ModelFileStore(temporary.newFolder("migration-files").toString(),4096,0,scanner));
            ReflectionTestUtils.setField(service,"pythonRuntime",remote.client);
            ReflectionTestUtils.setField(service,"modelProjects",new ConsoleProjectAccess() {
                @Override public Scope current() {return new Scope(17L,Set.of(),Set.of("model:python-code","model:replace","account:manage","role:manage"),true,true,Map.of());}
            });
            var model=new RuleModel(); model.setId(18L); model.setProjectId(7L); model.setScope("PROJECT");
            model.setCurrentVersion(3); model.setPublishedVersion(3); model.setModelCode("arithmetic"); model.setModelName("合成算术");
            var out=new RuleModelOutputField(); out.setId(81L); out.setFieldName("score"); model.setOutputFields(List.of(out));
            service.preparePythonReplacement(model,"myscore.py",
                    "def score(data): return {'score': 7}".getBytes(StandardCharsets.UTF_8),PythonRuntimeFixture.controls());
            String oldConfig=model.getModelConfig(), fileDigest=model.getModelDigest();
            var candidate=com.alibaba.fastjson.JSON.parseObject(CanonicalJson.write(model),RuleModel.class);
            candidate.getInputFields().get(0).setStatus(null);
            String priorFields = CanonicalJson.write(candidate.getInputFields());
            service.preparePythonEnvironmentChange(candidate,"e".repeat(64));
            assertEquals("e".repeat(64),remote.prepared.getEnvironmentVersionId());
            assertEquals(fileDigest,remote.prepared.getPackageDigest());
            assertEquals(CanonicalJson.write(PythonRuntimeFixture.controls().get("warmupCases")),
                    CanonicalJson.write(com.alibaba.fastjson.JSON.parseObject(remote.prepared.getConfigJson().toStringUtf8()).get("warmupCases")));
            assertEquals(Long.valueOf(81),candidate.getOutputFields().get(0).getId());
            assertEquals(priorFields,CanonicalJson.write(candidate.getInputFields()));
            assertFalse(candidate.getModelConfig().contains("warmupCases"));
            assertEquals(oldConfig,model.getModelConfig());
            remote.differentContract=true;
            assertThrows(IllegalArgumentException.class,()->service.preparePythonEnvironmentChange(model,"e".repeat(64)));
            assertEquals(oldConfig,model.getModelConfig());
        } finally { scanner.close(); }
    }

    @Test public void twoPreviewPagesRunIndependentlyAndTheSameVersionWaitsForItsWorker() throws Exception {
        var directory = temporary.newFolder("two-previews").toPath();
        try (var node = new PythonRuntimeFixture(directory)) {
            RuleModel first = new RuleModel();
            first.setId(5L); first.setProjectId(7L); first.setScope("PROJECT");
            RuleModel other = new RuleModel();
            other.setId(6L); other.setProjectId(7L); other.setScope("PROJECT");
            for (var model : java.util.List.of(first,other)) {
                byte[] original = ("def calculate(data): return {'score': 7} # " + model.getId())
                        .getBytes(StandardCharsets.UTF_8);
                model.setModelDigest(Sha256Digests.bytes(original));
                model.setModelConfig(CanonicalJson.write(node.client.prepare(model, "main.py", original, PythonRuntimeFixture.controls())));
            }
            var entered = new java.util.concurrent.CountDownLatch(1);
            var release = new java.util.concurrent.CountDownLatch(1);
            var executor = java.util.concurrent.Executors.newFixedThreadPool(3);
            try {
                var running = executor.submit(() -> node.client.withPreview(first, selected -> {
                    entered.countDown();
                    try { assertTrue(release.await(8, java.util.concurrent.TimeUnit.SECONDS)); }
                    catch (InterruptedException failure) { throw new AssertionError(failure); }
                    return selected.infer(Map.of(), 1000);
                }));
                assertTrue(entered.await(4, java.util.concurrent.TimeUnit.SECONDS));
                var waiting = executor.submit(() -> node.client.withPreview(first, p -> p.infer(Map.of(), 1000)));
                var parallel = executor.submit(() -> node.client.withPreview(other, p -> p.infer(Map.of(), 1000)));
                assertEquals(7, parallel.get(4, java.util.concurrent.TimeUnit.SECONDS).get("score"));
                assertFalse(waiting.isDone());
                assertEquals(7, node.client.infer(first, Map.of(), 1000).get("score"));
                release.countDown();
                assertEquals(7, running.get(4, java.util.concurrent.TimeUnit.SECONDS).get("score"));
                assertEquals(7, waiting.get(4, java.util.concurrent.TimeUnit.SECONDS).get("score"));
                assertEquals(3, node.previewCalls.get());
                assertEquals(1, node.inferenceCalls.get());
            } finally { release.countDown(); executor.shutdownNow(); }
        }
    }

    @Test public void everyNodeMustBeReadyAndUncertainInferenceIsNeverResentToAnotherNode() throws Exception {
        var directory = temporary.newFolder("two-nodes").toPath();
        try (var first = new PythonRuntimeFixture(directory); var second = new PythonRuntimeFixture(directory)) {
            var model = new RuleModel(); model.setId(5L); model.setProjectId(7L); model.setScope("PROJECT");
            byte[] original = "def calculate(data): return {'score': 7}".getBytes(StandardCharsets.UTF_8);
            model.setModelDigest(Sha256Digests.bytes(original));
            model.setModelConfig(CanonicalJson.write(first.client.prepare(model,"main.py",original,PythonRuntimeFixture.controls())));
            var client = new com.hengshucredit.rule.server.service.python.PythonRuntimeClient(
                    first.address()+","+second.address(),"a".repeat(40),"d".repeat(40),"s".repeat(40),directory,"",false,2,10);
            try {
                second.ready = false;
                assertThrows(IllegalStateException.class,() -> client.verifyReady(model));
                second.ready = true;
                client.verifyReady(model);
                var preview = client.withPreview(model, selected -> selected.infer(Map.of(),1000));
                assertEquals(7,preview.get("score"));
                assertEquals(1,first.previewCalls.get()+second.previewCalls.get());
                assertEquals(first.previewCalls.get(),first.previewPrepares.get());
                assertEquals(second.previewCalls.get(),second.previewPrepares.get());
                first.outcome = second.outcome = "UNKNOWN_OUTCOME";
                assertThrows(com.hengshucredit.rule.model.PlatformException.class, () -> client.infer(model,Map.of(),1000));
                assertEquals(1,first.inferenceCalls.get()+second.inferenceCalls.get());
            } finally { client.close(); }
        }
    }

    @Test public void firstUploadSubmitsTwoIndependentEmptyFieldListsBeforeAllocatingAnId() {
        var model = new RuleModel();
        model.setModelFormat("PYTHON_PACKAGE");
        model.setInputFields(List.of()); model.setOutputFields(List.of());
        model.setInputFieldCount(0); model.setOutputFieldCount(0);
        var controller = new RuleModelController();
        ReflectionTestUtils.setField(controller, "operatorResolver", new ConsoleOperatorResolver() {
            @Override public String resolve() { return "trusted author"; }
        });
        ReflectionTestUtils.setField(controller, "governanceApprovalService", new GovernanceApprovalService() {
            @Override public com.hengshucredit.rule.model.entity.GovernanceApprovalRequest createDraft(
                    com.hengshucredit.rule.model.dto.GovernanceDraftRequest draft, String actor) {
                var snapshot = CanonicalJson.readModelSnapshot(draft.getSnapshotJson());
                assertEquals(List.of(), snapshot.get("inputFields"));
                assertEquals(List.of(), snapshot.get("outputFields"));
                return new com.hengshucredit.rule.model.entity.GovernanceApprovalRequest();
            }
        });
        ReflectionTestUtils.invokeMethod(controller, "createModelDraft", model, "CREATE", "上传 Python 模型");
    }
}
