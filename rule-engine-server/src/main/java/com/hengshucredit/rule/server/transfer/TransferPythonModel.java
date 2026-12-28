package com.hengshucredit.rule.server.transfer;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.hengshucredit.rule.model.entity.RuleModel;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.model.ModelFileFormat;
import com.hengshucredit.rule.server.service.RuleModelService;
import com.hengshucredit.rule.server.service.python.PythonEnvironmentLock;
import com.hengshucredit.rule.server.service.python.PythonEnvironmentRegistry;
import com.hengshucredit.rule.server.service.python.PythonRuntimeClient;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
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
        var controls = new LinkedHashMap<String,Object>(value.getJSONObject("controls"));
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
        var result = new LinkedHashMap<String, Object>();
        for (String field : List.of("name", "profile")) {
            if (!(manifest.get(field) instanceof String value) || value.isBlank() || value.length() > 100
                    || value.contains("://") || value.chars().anyMatch(Character::isISOControl)
                    || field.equals("profile") && !value.matches("[A-Za-z0-9._+-]+"))
                throw new IllegalArgumentException("Python 环境定义无效：" + field);
            result.put(field, value);
        }
        if (!(manifest.get("requirements") instanceof List<?> direct) || direct.size() > 200
                || !(manifest.get("dependencies") instanceof List<?> pins) || pins.size() > 4096
                || !(manifest.get("pythonVersion") instanceof String python) || !pins.stream().allMatch(String.class::isInstance))
            throw new IllegalArgumentException("Python 依赖清单无效");
        for (Object entry : direct) {
            if (!(entry instanceof String value) || value.length() > 512 || !value.matches("[A-Za-z0-9][^@:/\\\\\\r\\n]*")
                    || value.chars().anyMatch(Character::isISOControl))
                throw new IllegalArgumentException("Python 依赖只能引用受管包名和版本");
        }
        var lock = new PythonEnvironmentLock(python, pins.stream().map(String.class::cast).toList());
        result.put("requirements", List.copyOf(direct));
        result.put("pythonVersion", lock.pythonVersion());
        result.put("dependencies", lock.dependencies());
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
        return inspectRecipe(recipe(configuration), owner);
    }

    private Map<String, Object> inspectRecipe(JSONObject recipe, Long owner) {
        if (!recipe.containsKey("environment")) return Map.of(); // 仅旧包可以按原摘要查找。
        if (!(recipe.get("environment") instanceof Map<?, ?> manifest)) throw new IllegalArgumentException("Python 环境定义无效");
        var result = definition(manifest);
        result.put("id", digest(recipe.getJSONObject("controls"), "environmentVersionId"));
        result.put("envDigest", digest(recipe, "envDigest"));
        result.put("baseProfileDigest", digest(recipe, "baseProfileDigest"));
        result.put("projectId", owner == null || owner <= 0 ? null : owner.toString());
        result.put("runtimeEnabled", runtime.enabled());
        return result;
    }

    /** 同一预检共用已核对的目录。匹配失败仍返回候选及依赖缺口，供核对表重新选择。 */
    void review(Map<String, Object> configuration, Long owner, Map<Long, List<JSONObject>> catalogs,
                Map<String, Object> row, TransferImportDecisions.Row decision) {
        var definition = inspect(configuration, owner);
        String preferred = decision == null ? null : decision.pythonEnvironmentVersionId();
        String selected;
        if (definition.isEmpty()) {
            selected = targetEnvironment(recipe(configuration), owner, preferred, false);
        } else {
            row.put("pythonEnvironment", definition);
            resolve(definition, owner, catalogs, preferred);
            if (!runtime.enabled()) throw new IllegalArgumentException("目标 Python Runtime 未启用");
            if (!Boolean.TRUE.equals(definition.get("active")))
                throw new IllegalArgumentException("目标项目缺少满足锁定清单的已发布 Python 环境");
            selected = (String) definition.get("availableVersion");
        }
        row.put("pythonEnvironmentVersionId", selected);
    }

    /** 独立环境和模型迁移共用预检。仅在同一预检内按目标范围缓存已核对的运行目录。 */
    void resolve(Map<String, Object> definition, Long owner, Map<Long, List<JSONObject>> catalogs, String preferredId) {
        if (!definition.isEmpty()) select(definition, owner, catalogs, preferredId);
    }

    private record Match(JSONObject version, boolean exact, int extraCount, List<?> missing) {
        String id() { return version.getString("id"); }
        String project() { return version.getString("projectId"); }
        boolean active() { return "ACTIVE".equals(version.get("state")); }

        Map<String, Object> summary() {
            var result = new LinkedHashMap<String, Object>();
            result.put("id", id());
            result.put("name", version.get("name"));
            result.put("projectId", project());
            result.put("exact", exact);
            result.put("extraCount", extraCount);
            return result;
        }
    }

    private List<JSONObject> catalog(Long owner) {
        var versions = environments.transferCatalog(owner, runtime.catalog(owner));
        return versions.stream().filter(version -> {
            try {
                definition(version);
                digest(version, "id");
                digest(version, "envDigest");
                return true;
            } catch (IllegalArgumentException incomplete) {
                // 旧记录缺少锁定清单时，不能据此认定能满足其他环境的依赖。
                return false;
            }
        }).toList();
    }

    /** 缺口也只取一个最接近的版本；不同环境各有一半依赖不构成可用环境。 */
    private Match select(Map<String, Object> definition, Long owner, Map<Long, List<JSONObject>> catalogs, String preferredId) {
        long scope = owner == null ? 0 : owner;
        var versions = runtime.enabled() ? catalogs.computeIfAbsent(scope, this::catalog) : List.<JSONObject>of();
        if (!(definition.get("dependencies") instanceof List<?> required) || required.isEmpty())
            throw new IllegalArgumentException("Python 依赖清单无效");
        var matches = new ArrayList<Match>();
        boolean compatibleBase = versions.isEmpty();
        for (var version : versions) {
            if (!definition.get("baseProfileDigest").equals(version.get("baseProfileDigest"))
                    || !definition.get("pythonVersion").equals(version.get("pythonVersion"))) continue;
            compatibleBase = true; // 同一基座可按其他模板构建，但不能跨模板复用或合并依赖。
            if (!definition.get("profile").equals(version.get("profile"))) continue;
            var installed = new HashSet<>((List<?>) version.get("dependencies"));
            var missing = required.stream().filter(pin -> !installed.contains(pin)).toList();
            matches.add(new Match(version, definition.get("envDigest").equals(version.get("envDigest")),
                    installed.size() - required.size() + missing.size(), missing));
        }
        matches.sort(Comparator.comparingInt((Match item) -> item.missing.size())
                .thenComparing(item -> !item.exact).thenComparing(item -> item.project() == null)
                .thenComparing(item -> !item.id().equals(definition.get("id")))
                .thenComparingInt(Match::extraCount).thenComparing(Match::id));
        var complete = matches.stream().filter(item -> item.missing.isEmpty()).toList();
        var candidates = complete.stream().filter(Match::active).toList();
        boolean specified = preferredId != null && !preferredId.isEmpty();
        var selected = candidates.stream().filter(item -> !specified || item.id().equals(preferredId)).findFirst().orElse(null);
        var available = candidates.isEmpty() && !complete.isEmpty() ? complete.get(0) : selected;
        definition.put("baseCompatible", compatibleBase);
        definition.put("missing", matches.isEmpty() ? required : matches.get(0).missing);
        definition.put("candidates", candidates.stream().map(Match::summary).toList());
        definition.put("availableVersion", available == null ? null : available.id());
        definition.put("availableOwner", available == null ? null : available.project());
        definition.put("active", selected != null);
        if (specified && selected == null) throw new IllegalArgumentException("所选 Python 环境未发布、不可见或与锁定清单不匹配，请重新选择");
        return selected;
    }

    /**
     * 有清单时核对全部锁定版本，只有旧包才沿用环境与运行基座的双摘要校验。
     *
     * @param configuration 待迁移的业务配置
     * @param owner 目标项目主键，全局资源使用零
     * @return 目标端环境版本标识
     */
    String targetEnvironment(Map<String, Object> configuration, Long owner) {
        models.requirePythonManagement();
        return targetEnvironment(recipe(configuration), owner, null, false);
    }

    private String targetEnvironment(JSONObject recipe, Long owner, String preferredId, boolean lock) {
        if (!runtime.enabled()) throw new IllegalArgumentException("目标 Python Runtime 未启用");
        var definition = inspectRecipe(recipe, owner);
        String key, env, base = digest(recipe, "baseProfileDigest");
        if (definition.isEmpty()) {
            env = digest(recipe, "envDigest");
            key = environments.transferEnvironment(owner, digest(recipe.getJSONObject("controls"), "environmentVersionId"), env, base);
            if (preferredId != null && !preferredId.isEmpty() && !key.equals(preferredId))
                throw new IllegalArgumentException("旧版 Python 迁移包只能绑定原摘要匹配的环境");
        } else {
            var selected = select(definition, owner, new LinkedHashMap<>(), preferredId);
            if (selected == null) throw new IllegalArgumentException("目标项目缺少满足锁定清单的已发布 Python 环境");
            key = selected.id();
            env = selected.version.getString("envDigest");
        }
        if (lock) environments.lockTransferEnvironment(owner, key, env, base);
        return key;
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
        stage(configuration, owner, digest, null);
    }

    void stage(Map<String, Object> configuration, Long owner, String digest, String preferredId) {
        models.requirePythonManagement();
        JSONObject recipe = recipe(configuration);
        var controls = PythonRuntimeClient.controlConfiguration(recipe.getJSONObject("controls"));
        String contract = digest(recipe, "contractDigest");
        if (!digest.equals(configuration.get("modelDigest"))) {
            throw new IllegalArgumentException("Python 迁移包的原件摘要不一致");
        }
        controls.put("environmentVersionId", targetEnvironment(recipe, owner, preferredId, true));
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
