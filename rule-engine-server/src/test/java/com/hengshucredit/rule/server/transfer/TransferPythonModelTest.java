package com.hengshucredit.rule.server.transfer;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.hengshucredit.rule.model.entity.RuleModel;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.artifact.Sha256Digests;
import com.hengshucredit.rule.server.config.JacksonConfig;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import com.hengshucredit.rule.server.service.PythonRuntimeFixture;
import com.hengshucredit.rule.server.service.RuleModelService;
import com.hengshucredit.rule.server.service.python.PythonEnvironmentRegistry;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.Assert.*;

public class TransferPythonModelTest {
    @Rule public TemporaryFolder files = new TemporaryFolder();
    private final RuleModelService modelPermissions = new RuleModelService() {
        @Override public void requirePythonManagement() { }
    };
    private final ConsoleProjectAccess scope = new ConsoleProjectAccess() {
        @Override public Scope current() {
            return new Scope(7L, Set.of(7L, 73L), Set.of("model:view", "model:download", "transfer:import", "transfer:export"));
        }
    };
    private final JdbcTemplate db = new JdbcTemplate(new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID()
            + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", ""));
    private final PythonEnvironmentRegistry registry = new PythonEnvironmentRegistry(db, scope, "");

    @Before public void setupRegistry() throws Exception {
        String sql = new ClassPathResource("sql/schema.sql").getContentAsString(StandardCharsets.UTF_8);
        for (String table : List.of("governed_resource", "rule_python_environment_version")) {
            String create = sql.substring(sql.indexOf("CREATE TABLE IF NOT EXISTS `" + table + "`"));
            db.execute(create.substring(0, create.indexOf("ENGINE=InnoDB")));
        }
    }

    @After public void closeRegistry() { db.execute("DROP ALL OBJECTS"); }

    private static Map<String, Object> version(String id, Long project, String env, String... dependencies) {
        var manifest = new LinkedHashMap<String, Object>(Map.of("id", id.repeat(64), "name", "环境" + id,
                "envDigest", env.repeat(64), "baseProfileDigest", "d".repeat(64), "catalogRevision", 2,
                "pythonVersion", "3.12.8", "profile", "cpu", "requirements", List.of(), "dependencies", List.of(dependencies)));
        if (project != null) manifest.put("projectId", project);
        return manifest;
    }

    private void register(Map<String, Object> manifest, String state) {
        db.update("""
                INSERT INTO rule_python_environment_version(version_key, project_id, scope, env_digest, base_digest, manifest_json, state)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """, manifest.get("id"), manifest.get("projectId"), manifest.get("projectId") == null ? "GLOBAL" : "PROJECT",
                manifest.get("envDigest"), manifest.get("baseProfileDigest"), CanonicalJson.write(manifest), state);
    }

    @Test public void singlePublishedVersionMustCoverAllPinsButCanHaveExtraPackages() throws Exception {
        var document = TransferPythonController.portable(version("b", 7L, "c", "numpy==1.26.4", "pandas==2.1.0"));
        var left = version("1", 73L, "1", "numpy==1.26.4");
        var right = version("2", 73L, "2", "pandas==2.1.0", "numpy==2.0.0");
        var full = version("3", 73L, "3", "numpy==1.26.4", "pandas==2.1.0", "scipy==1.13.0");
        register(left, "ACTIVE");
        register(right, "ACTIVE");
        register(full, "BUILT");
        try (var runtime = new PythonRuntimeFixture(files.getRoot().toPath())) {
            var transfer = new TransferPythonModel(modelPermissions, runtime.client, registry);
            var controller = new TransferPythonController(registry, runtime.client, modelPermissions, scope, transfer);
            runtime.catalogRows = List.of(right, left);
            var partial = controller.check(73L, document).getData();
            assertEquals(false, partial.get("active"));
            assertEquals(List.of("pandas==2.1.0"), partial.get("missing"));
            assertEquals(List.of(), partial.get("candidates"));

            runtime.catalogRows = List.of(full, right, left);
            var built = controller.check(73L, document).getData();
            assertEquals(false, built.get("active"));
            assertEquals(full.get("id"), built.get("availableVersion"));
            assertEquals("73", built.get("availableOwner"));
            assertEquals(List.of(), built.get("candidates"));
            db.update("UPDATE rule_python_environment_version SET state='ACTIVE' WHERE version_key=?", full.get("id"));
            var ready = controller.check(73L, document).getData();
            assertEquals(true, ready.get("active"));
            assertEquals(full.get("id"), ready.get("availableVersion"));
            assertEquals(List.of(), ready.get("missing"));
            assertEquals(List.of(Map.of("id", full.get("id"), "name", "环境3", "projectId", "73", "exact", false, "extraCount", 1)),
                    ready.get("candidates"));
        }
    }

    @Test public void catalogMustAgreeWithVisibleRegistrationAndCannotPublishOrRebuildDuringCheck() throws Exception {
        var document = TransferPythonController.portable(version("b", 7L, "c", "numpy==1.26.4"));
        var wrongPython = version("1", 73L, "c", "numpy==1.26.4");
        wrongPython.put("pythonVersion", "3.12.9");
        var gpu = version("2", 73L, "c", "numpy==1.26.4");
        gpu.put("profile", "gpu");
        var differentBase = version("3", 73L, "c", "numpy==1.26.4");
        differentBase.put("baseProfileDigest", "f".repeat(64));
        var stale = version("4", 73L, "c", "numpy==1.26.4");
        var forged = version("5", 73L, "5", "numpy==1.0");
        var hidden = version("6", 7L, "c", "numpy==1.26.4");
        var deleted = version("7", 73L, "c", "numpy==1.26.4");
        var unknown = version("8", 73L, "c", "numpy==1.26.4");
        unknown.put("state", "ACTIVE");
        var wrongPins = version("9", 73L, "c", "numpy==2.0.0");
        for (var row : List.of(wrongPython, gpu, differentBase, stale, forged, hidden, deleted, wrongPins)) register(row, "ACTIVE");
        db.update("""
                INSERT INTO governed_resource(resource_type,resource_id,project_id,effective_version_no,effective_status)
                SELECT 'PYTHON_ENVIRONMENT',id,project_id,1,'DELETED' FROM rule_python_environment_version WHERE version_key=?
                """, deleted.get("id"));
        stale.put("catalogRevision", 1);
        forged.put("dependencies", List.of("numpy==1.26.4"));
        hidden.remove("projectId");
        try (var runtime = new PythonRuntimeFixture(files.getRoot().toPath())) {
            var transfer = new TransferPythonModel(modelPermissions, runtime.client, registry);
            var controller = new TransferPythonController(registry, runtime.client, modelPermissions, scope, transfer);
            runtime.catalogRows = List.of(wrongPython, differentBase);
            var incompatible = controller.check(73L, document).getData();
            assertEquals(false, incompatible.get("baseCompatible"));
            assertEquals(false, incompatible.get("active"));
            runtime.catalogRows = List.of(gpu);
            var otherProfile = controller.check(73L, document).getData();
            assertEquals(true, otherProfile.get("baseCompatible"));
            assertEquals(false, otherProfile.get("active"));
            assertEquals(List.of("numpy==1.26.4"), otherProfile.get("missing"));
            runtime.catalogRows = List.of(stale, forged, hidden, deleted, unknown, wrongPins);
            var result = controller.check(73L, document).getData();
            assertEquals(List.of(), result.get("candidates"));
            assertEquals(false, result.get("active"));
            assertNull(result.get("availableVersion"));
            assertEquals(List.of("numpy==1.26.4"), result.get("missing"));
            assertEquals(Integer.valueOf(8), db.queryForObject("SELECT COUNT(*) FROM rule_python_environment_version", Integer.class));
        }
    }

    @Test
    public void packageCarriesOriginalAndPortableControlsThenBindsToTargetIdentity() throws Exception {
        byte[] original = "def score(): return 7\n".getBytes(StandardCharsets.UTF_8);
        String sourceEnvironment = "b".repeat(64), targetEnvironment = "e".repeat(64);
        var source = version("b", 7L, "c", "numpy==1.26.4");
        source.put("requirements", List.of("numpy>=1.24"));
        source.put("index", "https://source-only:secret@packages.invalid");
        source.put("token", "source-only");
        var published = version("e", 73L, "e", "numpy==1.26.4", "scipy==1.13.0");
        register(source, "ACTIVE");
        register(published, "ACTIVE");
        try (var runtime = new PythonRuntimeFixture(files.getRoot().toPath())) {
            runtime.catalogRows = List.of(source, published);
            var transfer = new TransferPythonModel(modelPermissions, runtime.client, registry);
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
            assertEquals(sourceEnvironment, definition.get("id"));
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
        String key = "1".repeat(64), base = "2".repeat(64), env = "3".repeat(64);
        var manifest = new LinkedHashMap<String,Object>(Map.of("name", "评分环境", "profile", "custom",
                "pythonVersion", "3.12.8", "requirements", List.of("numpy>=1.24"), "dependencies", List.of("numpy==1.26.4"),
                "id", key, "envDigest",env, "baseProfileDigest",base, "indexToken","private"));
        register(manifest, "ACTIVE");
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
            db.update("UPDATE rule_python_environment_version SET manifest_json=? WHERE version_key=?", CanonicalJson.write(manifest), key);
            assertThrows(IllegalArgumentException.class, () -> controller.export(key));
        }
    }

    private static Map<String,Object> model(Map<String, Object> source) {
        var recipe = new LinkedHashMap<String, Object>();
        recipe.put("version", 1);
        recipe.put("controls", PythonRuntimeFixture.controls());
        recipe.put("contractDigest", "a".repeat(64));
        recipe.put("baseProfileDigest", "d".repeat(64));
        recipe.put("envDigest", "c".repeat(64));
        if (source != null) recipe.put("environment", source);
        return new LinkedHashMap<>(Map.of("modelDigest", "f".repeat(64), "_transferPython", recipe));
    }

    @Test public void explicitSelectionIsCheckedAgainAtBindingAndNeverFallsBack() throws Exception {
        var cfg = model(TransferPythonModel.definition(version("b", 7L, "c", "numpy==2.0.0")));
        var global = version("1", null, "c", "numpy==2.0.0");
        var local = version("2", 73L, "2", "numpy==2.0.0");
        var preferred = version("3", 73L, "3", "numpy==2.0.0", "scipy==1.13.0");
        var original = version("b", 73L, "c", "numpy==2.0.0");
        var other = version("4", 73L, "c", "numpy==2.0.0");
        var rows = List.of(preferred, global, local, other, original);
        for (var row : rows) register(row, "ACTIVE");
        String id = (String) preferred.get("id");
        try (var runtime = new PythonRuntimeFixture(files.getRoot().toPath())) {
            runtime.catalogRows = rows;
            var transfer = new TransferPythonModel(modelPermissions, runtime.client, registry);
            var definition = transfer.inspect(cfg, 73L);
            Map<Long, List<JSONObject>> cache = new LinkedHashMap<>();
            transfer.resolve(definition, 73L, cache, null);
            var candidates = (List<?>) definition.get("candidates");
            assertEquals(List.of(original, other, global, local, preferred).stream().map(row -> row.get("id")).toList(),
                    candidates.stream().map(item -> ((Map<?, ?>)item).get("id")).toList());
            assertEquals(original.get("id"), definition.get("availableVersion"));
            assertEquals(true, ((Map<?, ?>) candidates.get(0)).get("exact"));
            assertNull(((Map<?, ?>) candidates.get(2)).get("projectId"));
            transfer.resolve(definition, 73L, cache, id);
            assertEquals(id, definition.get("availableVersion"));
            assertThrows(IllegalArgumentException.class, () -> transfer.resolve(definition, 73L, cache, "9".repeat(64)));
            assertEquals(false, definition.get("active"));
            assertNull(definition.get("availableVersion"));
            assertEquals(candidates, definition.get("candidates"));

            runtime.catalogRows = List.of(local, global);
            assertThrows(IllegalArgumentException.class, () -> transfer.stage(cfg, 73L, "f".repeat(64), id));
            runtime.catalogRows = rows;
            db.update("UPDATE rule_python_environment_version SET state='RETIRED' WHERE version_key=?", id);
            assertThrows(IllegalArgumentException.class, () -> transfer.stage(cfg, 73L, "f".repeat(64), id));
            assertTrue(cfg.containsKey("_transferPython"));
            db.update("UPDATE rule_python_environment_version SET state='ACTIVE' WHERE version_key=?", id);
            transfer.stage(cfg, 73L, "f".repeat(64), id);
            var pending = JSON.parseObject((String) cfg.get("modelConfig"));
            assertEquals(id, JSON.parseObject(pending.getString("pendingControlsJson")).getString("environmentVersionId"));
        }
    }

    @Test public void reviewedEnvironmentSurvivesJacksonMemberSelectionAndApprovalReplay() throws Exception {
        var builder = Jackson2ObjectMapperBuilder.json();
        new JacksonConfig().localDateTimeCustomizer().customize(builder);
        var json = builder.build();
        var first = version("1", 73L, "c", "numpy==1.26.4");
        var second = version("2", 73L, "2", "numpy==1.26.4");
        register(first, "ACTIVE");
        register(second, "ACTIVE");
        String id = second.get("id").toString();
        try (var runtime = new PythonRuntimeFixture(files.getRoot().toPath())) {
            runtime.catalogRows = List.of(first, second);
            var transfer = new TransferPythonModel(modelPermissions, runtime.client, registry);
            for (String operation : List.of("PREVIEW", "SET_PREVIEW", "PLAN_SUBMIT", "SET_PLAN_SUBMIT")) {
                String member = operation.startsWith("SET_") ? "B" : "";
                String body = """
                        {"operation":"%s","options":{"targetProjectId":73,"decisions":{"rows":[
                          {"member":"%s","key":"MODEL:12","action":"CREATE","delivery":"DRAFT","pythonEnvironmentVersionId":"%s"}
                        ]}}}
                        """.formatted(operation, member, id);
                var options = json.readValue(body, TransferTaskService.Request.class).options();
                var restored = json.convertValue(CanonicalJson.readMap(CanonicalJson.write(options)), TransferImportOptions.class);
                var decision = restored.reviewedMember(member, restored.decisions()).decision("MODEL:12");
                assertEquals(id, decision.pythonEnvironmentVersionId());
                var config = model(TransferPythonModel.definition(first));
                var row = new LinkedHashMap<String, Object>();
                transfer.review(config, 73L, new LinkedHashMap<>(), row, decision);
                assertEquals(id, row.get("pythonEnvironmentVersionId"));
                assertEquals(id, ((Map<?,?>)row.get("pythonEnvironment")).get("availableVersion"));
                transfer.stage(config, 73L, "f".repeat(64), decision.pythonEnvironmentVersionId());
                var pending = JSON.parseObject((String) config.get("modelConfig"));
                assertEquals(id, JSON.parseObject(pending.getString("pendingControlsJson")).getString("environmentVersionId"));
                assertThrows(com.fasterxml.jackson.core.JsonProcessingException.class, () ->
                        json.readValue(body.replace(id, "bad"), TransferTaskService.Request.class));
            }
        }
    }

    @Test public void exportSizeDoesNotGrowWithInterpreterOrWheelBytes() {
        var manifest = version("b", 7L, "c", "demo==1.2.3", "tianshu-model==1.0");
        var portable = TransferPythonController.portable(manifest);
        manifest.put("runtime", Map.of("interpreter", "x".repeat(1_000_000)));
        manifest.put("wheels", List.of(Map.of("content", "y".repeat(1_000_000))));
        manifest.put("sourceSettings", Map.of("token", "source-only"));
        assertEquals(portable, TransferPythonController.portable(manifest));
        assertEquals(Set.of("name","pythonVersion","profile","requirements","dependencies","id","envDigest",
                "baseProfileDigest","format","checksum"), portable.keySet());
        assertTrue(CanonicalJson.writeBytes(portable).length < 1024);
    }

    @Test public void invalidPinsAreNotLegacyAndOnlyDigestOnlyRecipesUseStrictMatching() throws Exception {
        var global = version("1", null, "1", "numpy==2.0.0");
        register(global, "ACTIVE");
        try (var runtime = new PythonRuntimeFixture(files.getRoot().toPath())) {
            runtime.catalogRows = List.of(global);
            var transfer = new TransferPythonModel(modelPermissions, runtime.client, registry);
            var legacy = model(null);
            assertTrue(transfer.inspect(legacy, 73L).isEmpty());
            assertThrows(IllegalArgumentException.class, () -> transfer.targetEnvironment(legacy, 73L));
            var exact = version("2", 73L, "c", "numpy==2.0.0");
            register(exact, "ACTIVE");
            assertEquals(exact.get("id"), transfer.targetEnvironment(legacy, 73L));
            assertThrows(IllegalArgumentException.class, () -> transfer.stage(legacy, 73L, "f".repeat(64), (String) global.get("id")));
            var empty = version("b", 7L, "c");
            assertThrows(IllegalArgumentException.class, () -> transfer.inspect(model(empty), 73L));
            empty.remove("dependencies");
            assertThrows(IllegalArgumentException.class, () -> transfer.inspect(model(empty), 73L));
            empty.put("dependencies", List.of("my_pkg==1.0", "my-pkg==2.0"));
            assertThrows(IllegalArgumentException.class, () -> transfer.inspect(model(empty), 73L));
            empty.put("dependencies", List.of("numpy==2.0.0"));
            empty.put("pythonVersion", "3.12");
            assertThrows(IllegalArgumentException.class, () -> transfer.inspect(model(empty), 73L));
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
