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

/**
 * 将 Python 模型转为可迁移的执行配置与环境要求，目标端核实原件和契约后重新绑定本地环境，排除源部署签名与私有样例密文。
 */
@Component
final class TransferPythonModel {
    private static final String KEY = "_transferPython";

    /** 运行环境主键只在本机有效，以基座、依赖和契约摘要及执行控制项核对可移植内容。 */
    static void normalizeForComparison(Map<String,Object> configuration) {
        var value = recipe(configuration);
        var controls = new java.util.LinkedHashMap<String,Object>(value.getJSONObject("controls"));
        controls.remove("environmentVersionId");
        configuration.put(KEY,Map.of("controls",controls, "baseProfileDigest",digest(value,"baseProfileDigest"),
                "envDigest",digest(value,"envDigest"),"contractDigest",digest(value,"contractDigest")));
    }
    @jakarta.annotation.Resource private com.hengshucredit.rule.server.service.python.PythonUploadStore uploads;
    @org.springframework.beans.factory.annotation.Value(ModelFileFormat.PYTHON_SIZE_PROPERTY)
    private long limit = ModelFileFormat.PYTHON_MAX_BYTES;
    private final RuleModelService models;
    private final PythonRuntimeClient runtime;
    private final PythonEnvironmentRegistry environments;

    /**
     * 绑定模型管理权限、Python 运行时和环境目录以迁移模型控制配置。
     *
     * @param models 模型管理与原生权限校验服务
     * @param runtime 目标Python运行时客户端
     * @param environments 受管Python环境注册服务
     */
    TransferPythonModel(RuleModelService models, PythonRuntimeClient runtime, PythonEnvironmentRegistry environments) {
        this.models = models;
        this.runtime = runtime;
        this.environments = environments;
    }

    /**
     * 根据持久化模型格式识别 Python 包。
     *
     * @param model 待迁移的模型配置
     * @return 模型为 Python 格式时为 true
     */
    static boolean applies(Map<String, Object> model) {
        return ModelFileFormat.PYTHON.equals(model.get("modelFormat"));
    }

    /**
     * 导出控制项、环境与契约摘要，移除源环境运行签名和派生校验结果。
     *
     * @param configuration 待迁移的业务配置
     * @param modelId 模型主键
     */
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
    /**
     * 仅保留可迁移的环境描述、受管包名及版本，拒绝地址、凭据和超限清单。
     *
     * @param manifest 待筛选的环境声明
     * @return 经校验的环境定义副本
     */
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

    /**
     * 从模型迁移配置提取目标需要的 Python 环境和基础配置摘要。
     *
     * @param configuration 待迁移的业务配置
     * @param owner 目标项目主键，全局资源使用零
     * @return 环境要求及运行时状态，缺少定义时为空
     */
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

    /**
     * 按项目复用可见的运行环境清单，对照基础镜像和依赖摘要补全兼容性诊断。
     *
     * @param definition 接收缺少依赖及可用版本信息的环境定义
     * @param owner 目标项目主键，全局资源使用零
     * @param catalogs 按目标范围缓存的可见环境版本
     * @param activeKey 当前已启用的环境标识
     */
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

    /**
     * 核对管理权限和运行时状态后，按原环境摘要匹配目标可用版本。
     *
     * @param configuration 待迁移的业务配置
     * @param owner 目标项目主键，全局资源使用零
     * @return 目标端环境版本标识
     */
    String targetEnvironment(Map<String, Object> configuration, Long owner) {
        models.requirePythonManagement();
        if (!runtime.enabled()) throw new IllegalArgumentException("目标 Python Runtime 未启用");
        JSONObject recipe = recipe(configuration);
        return environments.transferEnvironment(owner, digest(recipe.getJSONObject("controls"), "environmentVersionId"),
                digest(recipe, "envDigest"), digest(recipe, "baseProfileDigest"));
    }

    /**
     * 暂存原始模型并核对摘要，移除源端运行状态，将目标环境控制项和待验证契约写入草稿。
     *
     * @param configuration 待迁移的业务配置
     * @param owner 目标项目主键，全局资源使用零
     * @param original 包内模型原件字节
     */
    void stage(Map<String, Object> configuration, Long owner, byte[] original) {
        stage(configuration, owner, runtime.stage(original));
    }

    com.hengshucredit.rule.server.service.python.PythonUploadStore.Verified scan(
            com.hengshucredit.rule.server.artifact.DecisionArtifactPackage.Component file) {
        models.requirePythonManagement();
        try { return uploads.acceptTransfer(file, limit); }
        catch (java.io.IOException failure) { throw new java.io.UncheckedIOException("无法暂存迁移模型", failure); }
    }

    void stage(Map<String, Object> configuration, Long owner, String digest) {
        JSONObject recipe = recipe(configuration);
        var controls = PythonRuntimeClient.controlConfiguration(recipe.getJSONObject("controls"));
        controls.put("environmentVersionId", targetEnvironment(configuration, owner));
        String contract = digest(recipe, "contractDigest");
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

    /**
     * 只复制识别 Python 模型和环境所需的字段，避免展开旧包中的大文件。
     *
     * @param configuration 待迁移的业务配置
     * @return 供读取运行控制项的模型实体
     */
    private static RuleModel readModel(Map<String, Object> configuration) {
        // A legacy package may inline a large file. The runtime recipe does not need to copy it.
        JSONObject identity = new JSONObject();
        for (String field : List.of("projectId", "modelFormat", "modelDigest", "modelConfig"))
            if (configuration.containsKey(field)) identity.put(field, configuration.get(field));
        return identity.toJavaObject(RuleModel.class);
    }

    /**
     * 清除源端模型执行配置、约束、验证报告及输入输出结构，供目标端重新生成。
     *
     * @param configuration 待迁移的业务配置
     */
    private static void clearSourceRuntime(Map<String, Object> configuration) {
        for (String field : List.of("modelConfig", "runtimeConstraintsJson", "validationReportJson", "inputSchemaJson", "outputSchemaJson"))
            configuration.remove(field);
    }

    /**
     * 核对可迁移执行配置的格式版本、入口和预热用例。
     *
     * @param configuration 待迁移的业务配置
     * @return 通过结构检查的 Python 运行配置
     */
    private static JSONObject recipe(Map<String, Object> configuration) {
        if (!(configuration.get(KEY) instanceof Map<?, ?> value))
            throw new IllegalArgumentException("Python 迁移包缺少可移植执行配置，请从源环境重新导出");
        JSONObject recipe = JSON.parseObject(CanonicalJson.write(value));
        JSONObject controls = recipe.getJSONObject("controls");
        if (recipe.getIntValue("version") != 1 || controls == null || controls.getJSONObject("entrypoint") == null)
            throw new IllegalArgumentException("Python 迁移包缺少有效入口");
        PythonRuntimeClient.controlConfiguration(controls);
        return recipe;
    }

    /**
     * 读取并验证 Python 迁移所需的摘要属性。
     *
     * @param configuration 待迁移的业务配置
     * @param key 摘要属性名
     * @return 64 位小写十六进制字符串
     */
    static String digest(Map<?, ?> configuration, String key) {
        String value = configuration != null && configuration.get(key) instanceof String text ? text : null;
        if (value == null || !value.matches("[a-f0-9]{64}"))
            throw new IllegalArgumentException("Python 迁移配置缺少有效摘要：" + key);
        return value;
    }
}
