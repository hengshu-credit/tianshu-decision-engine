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
    private PythonArtifactModels() {}

    static RuleModel component(DecisionArtifactPackage.Component component) {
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

    /** Persist only references to existing model versions. Never trust a supplied residency index on import. */
    public record Reference(long modelId, int version, Long businessAnchor) {}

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
