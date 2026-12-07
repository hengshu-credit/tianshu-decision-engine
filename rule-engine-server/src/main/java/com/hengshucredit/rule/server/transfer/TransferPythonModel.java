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
        configuration.put(KEY, Map.of("version", 1, "controls", controls,
                "envDigest", digest(frozen, "envDigest"),
                "baseProfileDigest", digest(frozen, "baseProfileDigest"),
                "contractDigest", digest(frozen, "contractDigest")));
        clearSourceRuntime(configuration);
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

    private static String digest(JSONObject configuration, String key) {
        String value = configuration == null ? null : configuration.getString(key);
        if (value == null || !value.matches("[a-f0-9]{64}"))
            throw new IllegalArgumentException("Python 迁移配置缺少有效摘要：" + key);
        return value;
    }
}
