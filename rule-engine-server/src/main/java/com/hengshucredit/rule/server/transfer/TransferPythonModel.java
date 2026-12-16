package com.hengshucredit.rule.server.transfer;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.hengshucredit.rule.model.entity.RuleModel;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.model.ModelFileFormat;
import com.hengshucredit.rule.server.service.RuleModelService;
import com.hengshucredit.rule.server.service.python.PythonEnvironmentRegistry;
import com.hengshucredit.rule.server.service.python.PythonRuntimeClient;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/** Transfer the execution recipe, never the deployment-specific signature or private sample ciphertext. */
@Component
final class TransferPythonModel {
    private static final String KEY = "_transferPython";
    private final RuleModelService models;
    private final PythonRuntimeClient runtime;
    private final PythonEnvironmentRegistry environments;

    TransferPythonModel(RuleModelService models, PythonRuntimeClient runtime, PythonEnvironmentRegistry environments) {
        this.models = models;
        this.runtime = runtime;
        this.environments = environments;
    }

    static boolean applies(Map<String, Object> model) {
        return ModelFileFormat.PYTHON.equals(model.get("modelFormat"));
    }

    void export(Map<String, Object> configuration, long modelId) {
        models.requirePythonManagement();
        RuleModel model = readModel(configuration);
        model.setId(modelId);
        var frozen = JSON.parseObject(model.getModelConfig());
        var controls = PythonRuntimeClient.controlConfiguration(runtime.managementControls(model));
        String env = digest(frozen, "envDigest"), base = digest(frozen, "baseProfileDigest");
        var manifest = environments.transferManifest(model.getProjectId(), digest(controls, "environmentVersionId"), env, base);
        configuration.put(KEY, Map.of("version", 1, "controls", controls,
                "environment", definition(manifest), "envDigest", env, "baseProfileDigest", base,
                "contractDigest", digest(frozen, "contractDigest")));
        clearSourceRuntime(configuration);
    }

    // 不采集解释器路径、仓库地址、认证信息、环境变量或原始锁文件。
    static Map<String, Object> definition(Map<?, ?> manifest) {
        var result = new java.util.LinkedHashMap<String, Object>();
        for (String field : List.of("name", "pythonVersion", "profile")) {
            if (!(manifest.get(field) instanceof String value) || value.isBlank() || value.length() > 100
                    || value.contains("://") || value.chars().anyMatch(Character::isISOControl)
                    || !field.equals("name") && !value.matches("[A-Za-z0-9._+-]+"))
                throw new IllegalArgumentException("Python 环境定义无效：" + field);
            result.put(field, value);
        }
        for (String field : List.of("requirements", "dependencies")) {
            if (!(manifest.get(field) instanceof List<?> values) || values.size() > (field.equals("requirements") ? 200 : 4096))
                throw new IllegalArgumentException("Python 依赖清单无效");
            for (Object entry : values) {
                if (!(entry instanceof String value) || value.length() > 512 || !value.matches("[A-Za-z0-9][^@:/\\\\\\r\\n]*")
                        || value.chars().anyMatch(Character::isISOControl)
                        || field.equals("dependencies") && !value.matches("[A-Za-z0-9._-]+==[A-Za-z0-9.!_+-]+"))
                    throw new IllegalArgumentException("Python 依赖只能引用受管包名和版本");
            }
            result.put(field, List.copyOf(values));
        }
        return result;
    }

    Map<String, Object> inspect(Map<String, Object> configuration, Long owner) {
        models.requirePythonManagement();
        var recipe = recipe(configuration);
        if (!(recipe.get("environment") instanceof Map<?, ?> manifest)) return Map.of();
        var result = definition(manifest);
        result.put("envDigest", digest(recipe, "envDigest"));
        result.put("baseProfileDigest", digest(recipe, "baseProfileDigest"));
        result.put("projectId", owner == null || owner <= 0 ? null : owner.toString());
        result.put("runtimeEnabled", runtime.enabled());
        return result;
    }

    void detect(Map<String, Object> definition, Long owner,
                Map<Long, List<JSONObject>> catalogs, String activeKey) {
        if (definition.isEmpty() || !runtime.enabled()) return;
        long scope = owner == null ? 0 : owner;
        var available = catalogs.computeIfAbsent(scope, id -> {
            var catalog = runtime.catalog(id);
            var visible = new java.util.ArrayList<JSONObject>();
            for (int i = 0; i < catalog.size(); i++) {
                var version = catalog.getJSONObject(i);
                Long project = version.getLong("projectId");
                if ((project == null || project == scope) && environments.visibleForTransfer(project))
                    visible.add(version);
            }
            return visible;
        });
        var packages = new java.util.HashSet<String>();
        boolean matched = false;
        boolean compatibleBase = available.isEmpty();
        for (var version : available) {
            if (!definition.get("baseProfileDigest").equals(version.get("baseProfileDigest"))) continue;
            compatibleBase = true;
            if (version.get("dependencies") instanceof List<?> entries)
                for (Object item : entries) if (item instanceof String pin) packages.add(pin);
            if (definition.get("envDigest").equals(version.get("envDigest"))
                    && (activeKey == null || activeKey.equals(version.getString("id")))) {
                matched = true;
                definition.put("availableVersion", digest(version, "id"));
                definition.put("availableOwner", version.getString("projectId"));
            }
        }
        definition.put("baseCompatible", compatibleBase);
        definition.put("missing", ((List<?>) definition.get("dependencies")).stream()
                .filter(item -> !packages.contains(item)).toList());
        definition.put("active", activeKey != null && matched);
    }

    String targetEnvironment(Map<String, Object> configuration, Long owner) {
        models.requirePythonManagement();
        if (!runtime.enabled()) throw new IllegalArgumentException("目标 Python Runtime 未启用");
        JSONObject recipe = recipe(configuration);
        return environments.transferEnvironment(owner, digest(recipe.getJSONObject("controls"), "environmentVersionId"),
                digest(recipe, "envDigest"), digest(recipe, "baseProfileDigest"));
    }

    void stage(Map<String, Object> configuration, Long owner, byte[] original) {
        JSONObject recipe = recipe(configuration);
        var controls = PythonRuntimeClient.controlConfiguration(recipe.getJSONObject("controls"));
        controls.put("environmentVersionId", targetEnvironment(configuration, owner));
        String contract = digest(recipe, "contractDigest");
        String digest = runtime.stage(original);
        if (!digest.equals(configuration.get("modelDigest"))) {
            throw new IllegalArgumentException("Python 迁移包的原件摘要不一致");
        }
        clearSourceRuntime(configuration);
        configuration.remove(KEY);
        configuration.remove("currentVersion");
        configuration.remove("publishedVersion");
        configuration.put("modelConfig", CanonicalJson.write(Map.of("pendingControlsJson", CanonicalJson.write(controls),
                "pendingTransferContract", contract)));
    }

    private static RuleModel readModel(Map<String, Object> configuration) {
        // A legacy package may inline a large file. The runtime recipe does not need to copy it.
        JSONObject identity = new JSONObject();
        for (String field : List.of("projectId", "modelFormat", "modelDigest", "modelConfig"))
            if (configuration.containsKey(field)) identity.put(field, configuration.get(field));
        return identity.toJavaObject(RuleModel.class);
    }

    private static void clearSourceRuntime(Map<String, Object> configuration) {
        for (String field : List.of("modelConfig", "runtimeConstraintsJson", "validationReportJson", "inputSchemaJson", "outputSchemaJson"))
            configuration.remove(field);
    }

    private static JSONObject recipe(Map<String, Object> configuration) {
        if (!(configuration.get(KEY) instanceof Map<?, ?> value))
            throw new IllegalArgumentException("Python 迁移包缺少可移植执行配置，请从源环境重新导出");
        JSONObject recipe = JSON.parseObject(CanonicalJson.write(value));
        JSONObject controls = recipe.getJSONObject("controls");
        if (recipe.getIntValue("version") != 1 || controls == null || controls.getJSONObject("entrypoint") == null
                || controls.getJSONArray("warmupCases") == null || controls.getJSONArray("warmupCases").isEmpty())
            throw new IllegalArgumentException("Python 迁移包缺少有效入口或验分用例");
        return recipe;
    }

    static String digest(Map<?, ?> configuration, String key) {
        String value = configuration != null && configuration.get(key) instanceof String text ? text : null;
        if (value == null || !value.matches("[a-f0-9]{64}"))
            throw new IllegalArgumentException("Python 迁移配置缺少有效摘要：" + key);
        return value;
    }
}
