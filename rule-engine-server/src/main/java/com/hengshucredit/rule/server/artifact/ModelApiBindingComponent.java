package com.hengshucredit.rule.server.artifact;

import com.alibaba.fastjson.JSONObject;
import java.util.Map;

/** 模型制品只携带本机正式版本的绑定证明。凭据由执行环境恢复。 */
public final class ModelApiBindingComponent {
    public static final String TYPE = "FROZEN_MODEL_API";

    /** 仅提供规范路径和绑定组件的读写校验入口。 */
    private ModelApiBindingComponent() { }

    /**
     * 按接口主键生成唯一的冻结绑定位置。
     *
     * @param apiId 被引用外数接口的稳定主键
     * @return 制品包内的绑定描述路径
     */
    public static String path(long apiId) { return "model-bindings/external-api/" + apiId + ".json"; }

    /**
     * 将正式版本的绑定描述作为 JSON 组件嵌入制品，记录接口主键及组件身份。
     *
     * @param pack 模型版本的冻结制品包
     * @param apiId 被引用外数接口的稳定主键
     * @param descriptor 供执行环境恢复绑定的外数接口描述
     */
    public static void add(DecisionArtifactPackage pack, long apiId, JSONObject descriptor) {
        pack.addComponent(path(apiId), "application/json", CanonicalJson.writeBytes(descriptor),
                Map.of("resourceType", TYPE, "componentId", TYPE + ":" + apiId, "resourceId", apiId, "embeddingMode", "EMBEDDED"));
    }

    /**
     * 同时比对包内路径、清单元数据和描述中的接口主键，身份不一致时拒绝加载。
     *
     * @param component 当前处理的制品组件
     * @return 完成身份校验的接口绑定描述
     */
    static JSONObject read(DecisionArtifactPackage.Component component) {
        var descriptor = JSONObject.parseObject(component.getContent());
        Long id = descriptor == null ? null : descriptor.getLong("apiId");
        var metadata = component.getMetadata();
        if (id == null || id <= 0 || !path(id).equals(component.getPath())
                || !String.valueOf(id).equals(String.valueOf(metadata.get("resourceId")))
                || !(TYPE + ":" + id).equals(metadata.get("componentId")) || !TYPE.equals(metadata.get("resourceType"))) {
            throw new IllegalArgumentException("模型外数绑定的组件身份无效");
        }
        return descriptor;
    }

    /**
     * 逐项检查声明为显式绑定的外数依赖是否有匹配的冻结证明，防止缺少正式版本的模型进入执行。
     *
     * @param pack 模型版本的冻结制品包
     */
    static void verifyModelClosure(DecisionArtifactPackage pack) {
        for (var component : pack.getComponents().values()) {
            var metadata = component.getMetadata();
            if (!"EXPLICIT_BINDING".equals(metadata.get("embeddingMode"))) continue;
            long id = Long.parseLong(String.valueOf(metadata.get("resourceId")));
            var frozen = pack.getComponent(path(id));
            if (!("BINDING:EXTERNAL_API:" + id).equals(metadata.get("componentId")) || frozen == null) {
                throw new IllegalArgumentException("模型版本依赖未完整冻结: " + metadata.get("componentId"));
            }
            read(frozen);
        }
    }
}
