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
    public void legacyExecutionSignatureCannotBeUsedAsAnImportRecipe() throws Exception {
        try (var runtime = new PythonRuntimeFixture(files.getRoot().toPath())) {
            var transfer = new TransferPythonModel(modelPermissions, runtime.client, null);
            var legacy = Map.<String,Object>of("modelFormat", "PYTHON_PACKAGE", "modelConfig", "{}");
            var error = assertThrows(IllegalArgumentException.class, () -> transfer.targetEnvironment(legacy, 2L));
            assertTrue(error.getMessage().contains("重新导出"));
        }
    }
}
