package com.hengshucredit.rule.server.governance;

import com.hengshucredit.rule.server.artifact.CanonicalJson;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 资源审批时的完整快照，公开配置与受保护载荷分别保存，比较凭据变化时使用稳定摘要。
 *
 * @param snapshotJson 可展示和比较的配置 JSON
 * @param effectiveStatus 启用、停用或删除等生效状态
 * @param secretPayloadCiphertext 单独加密保存的敏感内容
 * @param secretDigest 对应敏感内容的稳定摘要
 */
public record ResourceSnapshot(String snapshotJson,
                               String effectiveStatus,
                               String secretPayloadCiphertext,
                               String secretDigest) {
    /**
     * 创建非空资源快照，未提供状态时默认生效。
     *
     * @param snapshotJson 资源配置的快照文本
     * @param effectiveStatus 资源生效状态
     * @param secretPayloadCiphertext 单独保护的凭据密文
     * @param secretDigest 比较凭据变化使用的稳定摘要
     */
    public ResourceSnapshot {
        if (snapshotJson == null || snapshotJson.isBlank()) {
            throw new IllegalArgumentException("资源快照不能为空");
        }
        effectiveStatus = effectiveStatus == null
                ? "ACTIVE" : effectiveStatus;
    }

    private static final Set<String> JSON_FIELDS = Set.of("modelJson", "openApiConfigJson", "paramsJson",
            "sourceConfig", "executionConfig", "modelConfig", "authConfig", "authApiConfig", "queryConfig",
            "headerConfig", "requestMapping", "responseMapping", "cacheKeyConfig", "payloadCaptureConfig",
            "successCondition", "exceptionCondition", "retryCondition", "tokenFailureCondition", "billingCondition");

    /**
     * 比较业务字段与稳定凭据摘要。对指定 JSON 配置按文档内容比对，允许调用方单独提供根 ID。
     *
     * @param type 治理资源类型
     * @param left 变更前的快照
     * @param right 变更后的快照
     * @return 有效配置与凭据内容一致时为 true
     */
    public static boolean sameConfiguration(String type, ResourceSnapshot left, ResourceSnapshot right) {
        if (!Objects.equals(left.secretDigest(), right.secretDigest())) return false;
        Map<String, Object> a = businessFields(type, left);
        Map<String, Object> b = businessFields(type, right);
        // Update and import callers may specify the root ID solely in the authenticated request target.
        if (a.containsKey("id")) b.putIfAbsent("id", a.get("id"));
        if (!a.keySet().equals(b.keySet())) return false;
        for (var entry : a.entrySet()) {
            Object previous = entry.getValue();
            Object proposed = b.get(entry.getKey());
            if (Objects.equals(previous, proposed)) continue;
            if (!(previous instanceof String oldJson && proposed instanceof String newJson
                    && JSON_FIELDS.contains(entry.getKey()) && CanonicalJson.sameDocument(oldJson, newJson))) return false;
        }
        return true;
    }

    /**
     * 去除审计信息和空值，变量未配置选项时忽略空列表。
     *
     * @param type 治理资源类型
     * @param snapshot 本次操作的资源快照
     * @return 用于配置相等判断的业务字段副本
     */
    private static Map<String, Object> businessFields(String type, ResourceSnapshot snapshot) {
        var fields = CanonicalJson.readMap(snapshot.snapshotJson());
        fields.keySet().removeAll(Set.of("createTime", "updateTime", "createBy", "updateBy"));
        fields.values().removeIf(Objects::isNull);
        if ("VARIABLE".equals(type) && List.of().equals(fields.get("options"))) fields.remove("options");
        return fields;
    }

    /**
     * 从不含独立密文的 JSON 构造默认生效快照。
     *
     * @param snapshotJson 资源配置的快照文本
     * @return 供审批比对和应用的配置快照
     */
    public static ResourceSnapshot ofJson(String snapshotJson) {
        return new ResourceSnapshot(snapshotJson, "ACTIVE", null, null);
    }
}
