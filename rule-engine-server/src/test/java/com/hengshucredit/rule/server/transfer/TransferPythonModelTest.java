package com.hengshucredit.rule.server.transfer;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.hengshucredit.rule.model.entity.RuleModel;
import com.hengshucredit.rule.server.artifact.Sha256Digests;
import com.hengshucredit.rule.server.service.PythonRuntimeFixture;
import com.hengshucredit.rule.server.service.RuleModelService;
import com.hengshucredit.rule.server.service.python.PythonEnvironmentRegistry;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

public class TransferPythonModelTest {
    @Rule public TemporaryFolder files = new TemporaryFolder();
    private final RuleModelService modelPermissions = new RuleModelService() {
        @Override public void requirePythonManagement() { }
    };

    @Test
    public void packageCarriesOriginalAndPortableControlsThenBindsToTargetIdentity() throws Exception {
        byte[] original = "def score(): return 7\n".getBytes(StandardCharsets.UTF_8);
        String sourceEnvironment = "b".repeat(64), targetEnvironment = "e".repeat(64);
        var envs = new PythonEnvironmentRegistry(null, null, "") {
            @Override public Map<String, Object> transferManifest(Long owner, String key, String env, String base) {
                assertEquals(Long.valueOf(7), owner);
                assertEquals(sourceEnvironment, key);
                assertEquals("c".repeat(64), env);
                assertEquals("d".repeat(64), base);
                return Map.of("name", "评分环境", "pythonVersion", "3.12.8", "profile", "custom",
                        "requirements", List.of("numpy>=1.24"), "dependencies", List.of("numpy==1.26.4"),
                        "index", "https://source-only:secret@packages.invalid", "token", "source-only");
            }
            @Override public String transferEnvironment(Long owner, String source, String env, String base) {
                assertEquals(Long.valueOf(73), owner);
                assertEquals(sourceEnvironment, source);
                assertEquals("c".repeat(64), env);
                assertEquals("d".repeat(64), base);
                return targetEnvironment;
            }
        };
        try (var runtime = new PythonRuntimeFixture(files.getRoot().toPath())) {
            var transfer = new TransferPythonModel(modelPermissions, runtime.client, envs);
            var model = new RuleModel();
            model.setId(9L);
            model.setProjectId(7L);
            model.setModelDigest(Sha256Digests.bytes(original));
            var frozen = runtime.client.prepare(model, "myscore.py", original, PythonRuntimeFixture.controls());
            frozen.put("protectedTestParams", "source-only-sample");
            var cfg = new LinkedHashMap<String, Object>();
            cfg.put("projectId", model.getProjectId());
            cfg.put("modelFormat", "PYTHON_PACKAGE");
            cfg.put("modelDigest", model.getModelDigest());
            cfg.put("modelFileName", "myscore.py");
            cfg.put("modelContent", Base64.getEncoder().encodeToString(original));
            cfg.put("modelConfig", JSON.toJSONString(frozen));

            transfer.export(cfg, model.getId());
            var codec = new TransferBundleCodec();
            var resource = new TransferBundle.Resource("MODEL:9", cfg, List.of(), List.of());
            var decoded = codec.decodeDeferred(codec.encode(new TransferBundle(List.of("MODEL:9"), List.of(resource), List.of()), Map.of()));
            byte[] payload = decoded.modelFiles().get("MODEL:9").getContent();
            assertArrayEquals(original, payload);
            var target = new LinkedHashMap<>(decoded.bundle().resources().get(0).configuration());
            assertFalse(target.toString().contains("source-only"));
            assertFalse(target.toString().contains(frozen.getString("signature")));
            assertFalse(target.toString().contains(frozen.getString("protectedControls")));
            assertFalse(target.containsKey("modelConfig"));
            var definition = transfer.inspect(target, 73L);
            assertEquals(List.of("numpy==1.26.4"), definition.get("dependencies"));
            assertEquals(List.of("numpy>=1.24"), definition.get("requirements"));
            assertEquals("73", definition.get("projectId"));
            assertFalse(definition.containsKey("index"));
            assertFalse(definition.containsKey("token"));
            transfer.stage(target, 73L, payload);
            assertFalse(target.containsKey("_transferPython"));
            JSONObject pending = JSON.parseObject((String) target.get("modelConfig"));
            var recipe = JSON.parseObject(pending.getString("pendingControlsJson"));
            assertEquals(targetEnvironment, recipe.getString("environmentVersionId"));
            assertEquals(frozen.getString("contractDigest"), pending.getString("pendingTransferContract"));
            assertFalse(recipe.containsKey("signature"));
            assertEquals(1, recipe.getJSONArray("warmupCases").size());
        }
    }

    @Test
    public void portableDefinitionRejectsCredentialsTamperingAndInaccessibleOrStaleCandidates() throws Exception {
        var scope = new com.hengshucredit.rule.server.security.ConsoleProjectAccess() {
            @Override public Scope current() {
                return new Scope(7L, java.util.Set.of(73L), java.util.Set.of("model:view", "transfer:import"));
            }
        };
        String key = "1".repeat(64), base = "2".repeat(64), env = "3".repeat(64);
        var manifest = new LinkedHashMap<String,Object>(Map.of("name", "评分环境", "profile", "custom",
                "pythonVersion", "3.12.8", "requirements", List.of("numpy>=1.24"), "dependencies", List.of("numpy==1.26.4"),
                "id", key, "envDigest",env, "baseProfileDigest",base, "indexToken","private"));
        var registry = new PythonEnvironmentRegistry(null,scope,"") {
            @Override public Map<String, Object> publishedTransferManifest(String id) { return manifest; }
            @Override public String transferEnvironment(Long owner,String source,String digest,String expectedBase) {
                assertEquals(Long.valueOf(73L),owner);
                assertEquals(key, source);
                assertEquals(env, digest);
                assertEquals(base, expectedBase);
                return key;
            }
        };
        try (var runtime = new PythonRuntimeFixture(files.getRoot().toPath())) {
            var transfer = new TransferPythonModel(modelPermissions, runtime.client, registry);
            var controller = new TransferPythonController(registry, runtime.client, modelPermissions, scope, transfer);
            var document = controller.export(key).getData();
            assertFalse(document.containsKey("indexToken"));
            var inaccessible = new LinkedHashMap<>(manifest);
            inaccessible.put("projectId",74);
            runtime.catalogRows = List.of(inaccessible);
            var missing = controller.check(73L,document).getData();
            assertEquals(false, missing.get("active"));
            assertEquals(List.of("numpy==1.26.4"), missing.get("missing"));
            runtime.catalogRows = List.of(manifest);
            var available = controller.check(73L, document).getData();
            assertEquals(true, available.get("active"));
            assertEquals(List.of(), available.get("missing"));
            assertThrows(com.hengshucredit.rule.server.security.ConsoleAccessDeniedException.class,
                    () -> controller.check(74L, document));
            document.put("name","篡改");
            assertThrows(IllegalArgumentException.class, () -> controller.check(73L,document));
            manifest.put("requirements", List.of("numpy @ https://private.invalid/dependency.whl"));
            assertThrows(IllegalArgumentException.class, () -> controller.export(key));
        }
    }

    @Test
    public void legacyExecutionSignatureCannotBeUsedAsAnImportRecipe() throws Exception {
        try (var runtime = new PythonRuntimeFixture(files.getRoot().toPath())) {
            var transfer = new TransferPythonModel(modelPermissions, runtime.client, null);
            var legacy = Map.<String,Object>of("modelFormat", "PYTHON_PACKAGE", "modelConfig", "{}");
            var error = assertThrows(IllegalArgumentException.class, () -> transfer.targetEnvironment(legacy, 2L));
            assertTrue(error.getMessage().contains("重新导出"));
        }
    }
}
