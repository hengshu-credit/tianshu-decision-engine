package com.hengshucredit.rule.server.artifact;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.hengshucredit.rule.model.entity.RuleModel;
import com.hengshucredit.rule.server.model.ModelFileFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 普通模型组件和操作数固定模型版本都必须检查同一不可变执行身份。 */
public final class PythonArtifactModels {
    /** 仅提供模型身份解析和常驻引用索引的静态处理入口。 */
    private PythonArtifactModels() {}

    /** 大包组件只保存已扫描原件的 SHA-256。项目、文件名和执行签名仍来自冻结模型。 */
    public static final String ARCHIVE_REFERENCE = "PYTHON_ARCHIVE";

    public static boolean isArchiveReference(DecisionArtifactPackage.Component component) {
        return ARCHIVE_REFERENCE.equals(component.getMetadata().get("embeddingMode"));
    }

    /** 目录模式也能复核摘要，无须把外部提供的内容解释成文件路径。 */
    public static void requireArchiveIdentity(DecisionArtifactPackage.Component component, RuleModel model) {
        if (model == null || !ModelFileFormat.PYTHON.equals(model.getModelFormat())
                || model.getModelDigest() == null || !model.getModelDigest().matches("[0-9a-f]{64}")
                || component.size() != 64 || !component.digest().equals(Sha256Digests.text(model.getModelDigest())))
            throw new IllegalArgumentException("Python 模型原件引用与冻结摘要不一致");
    }

    /**
     * 从普通模型组件或固定资源版本提取 Python 模型，供运行时执行签名校验。
     *
     * @param component 当前处理的制品组件
     * @return 规范化格式后的 Python 模型，无匹配信息时为空
     */
    public static RuleModel component(DecisionArtifactPackage.Component component) {
        Object type = component.getMetadata().get("resourceType");
        if ("MODEL".equals(type)) {
            Object metadata = component.getMetadata().get("model");
            if (metadata == null) return null;
            RuleModel model = JSON.parseObject(CanonicalJson.write(metadata), RuleModel.class);
            if (!ModelFileFormat.PYTHON.equalsIgnoreCase(model.getModelFormat())) return null;
            model.setModelFormat(ModelFileFormat.PYTHON);
            return model;
        }
        return "RESOURCE_VERSION".equals(type) ? fixed(JSON.parseObject(component.getContent())) : null;
    }

    /**
     * 解析模型或模型输出操作数绑定的执行快照，识别其冻结的 Python 配置。
     *
     * @param version 固定资源版本的JSON内容
     * @return 符合格式的原始模型信息，非模型或缺少快照时为空
     */
    static RuleModel fixed(JSONObject version) {
        if (!"MODEL".equals(version.getString("refType")) && !"MODEL_OUTPUT".equals(version.getString("refType"))) return null;
        JSONObject payload = version.getJSONObject("payload");
        if (payload == null || payload.getString("executionSnapshotJson") == null) return null;
        var frozen = CanonicalJson.readModelSnapshot(payload.getString("executionSnapshotJson"));
        if (!(frozen.get("model") instanceof java.util.Map<?,?> metadata) || !ModelFileFormat.PYTHON.equalsIgnoreCase(String.valueOf(metadata.get("modelFormat")))) return null;
        var model = JSON.parseObject(CanonicalJson.write(metadata), RuleModel.class);
        model.setModelFormat(ModelFileFormat.PYTHON);
        return model;
    }

    /**
     * 标识需要继续查找的实际模型版本，导入时根据组件内容重建引用，不信任包中自带的索引。
     *
     * @param modelId 模型主键
     * @param version 模型内部版本号
     * @param businessAnchor 按业务版本引用时的治理版本主键，直接固定版本时为空
     */
    public record Reference(long modelId, int version, Long businessAnchor) {}

    /**
     * 从普通 Python 模型和固定模型版本提取引用，非 Python 固定模型也可能间接依赖 Python。
     *
     * @param component 当前处理的制品组件
     * @return 待遍历的模型版本列表，无相关引用时为空列表
     */
    public static List<Reference> residencyReferences(DecisionArtifactPackage.Component component) {
        Object type = component.getMetadata().get("resourceType");
        if ("MODEL".equals(type)) {
            RuleModel python = component(component);
            return python == null ? List.of() : List.of(new Reference(python.getId(), python.getCurrentVersion(), null));
        }
        if (!"RESOURCE_VERSION".equals(type)) return List.of();
        JSONObject version = JSON.parseObject(component.getContent());
        String referenceType = version.getString("refType");
        if (!"MODEL".equals(referenceType) && !"MODEL_OUTPUT".equals(referenceType)) return List.of();
        JSONObject payload = version.getJSONObject("payload");
        if (payload == null || payload.getLong("modelId") == null || payload.getInteger("version") == null) return List.of();
        Long anchor = "BUSINESS_VERSION".equals(version.getString("versionSource")) ? version.getLong("versionId") : null;
        // A non-Python fixed model can itself depend on Python, including via other fixed versions.
        return List.of(new Reference(payload.getLongValue("modelId"), payload.getIntValue("version"), anchor));
    }

    /**
     * 写入组件元数据前删除外部提供的常驻索引，依据实际引用重新生成。
     *
     * @param component 当前处理的制品组件
     * @param metadata 随组件保存的元数据
     * @return 规范化的元数据文本，既无元数据也无引用时为空
     */
    static String storedComponentMetadata(DecisionArtifactPackage.Component component, Map<String,Object> metadata) {
        var refs = residencyReferences(component);
        if (refs.isEmpty() && (metadata == null || !metadata.containsKey("pythonModelRefs")))
            return metadata == null ? null : CanonicalJson.write(metadata);
        var copy = new LinkedHashMap<String,Object>(metadata == null ? Map.of() : metadata);
        copy.remove("pythonModelRefs");
        if (!refs.isEmpty()) copy.put("pythonModelRefs", refs);
        return CanonicalJson.write(copy);
    }
}
