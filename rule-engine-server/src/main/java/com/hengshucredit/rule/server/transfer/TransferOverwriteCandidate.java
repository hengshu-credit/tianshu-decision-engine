package com.hengshucredit.rule.server.transfer;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;

/**
 * 用户确认的覆盖项只公开差异字段名及目标状态摘要。
 *
 * @param sourceKey 包内资源键
 * @param targetKey 实际匹配的目标资源键
 * @param resourceType 治理资源类型
 * @param resourceCode 用于确认来源的业务编码
 * @param targetProjectId 目标项目主键
 * @param changedFields 发生变化的字段名称
 * @param token 绑定本次目标状态的预检令牌
 * @param optionalFixedVersion 指定覆盖的业务版本号，普通覆盖时为空
 */
public record TransferOverwriteCandidate(String sourceKey, String targetKey, String resourceType, String resourceCode,
                                         Long targetProjectId, List<String> changedFields, String token, Integer optionalFixedVersion) {
    /**
     * 构造普通资源的覆盖候选，固定版本号留空。
     *
     * @param sourceKey 源资源键
     * @param targetKey 实际目标资源键
     * @param resourceType 治理资源类型
     * @param resourceCode 业务编码
     * @param targetProjectId 目标项目主键
     * @param changedFields 预检差异项
     * @param token 本轮确认使用的预检令牌
     */
    public TransferOverwriteCandidate(String sourceKey, String targetKey, String resourceType, String resourceCode,
                                      Long targetProjectId, List<String> changedFields, String token) {
        this(sourceKey,targetKey,resourceType,resourceCode,targetProjectId,changedFields,token,null);
    }

    /**
     * 核对覆盖选择及目标唯一性，从未选中的普通覆盖项沿反向依赖传播跳过原因。
     *
     * @param resources 本次选择的迁移资源
     * @param candidates 当前预检得到的覆盖候选
     * @param selection 用户确认的覆盖项目及对应令牌
     * @param validate 是否强制复核令牌及重复目标
     * @return 应跳过的资源键与说明
     */
    static Map<String,String> skipped(List<TransferBundle.Resource> resources, List<TransferOverwriteCandidate> candidates,
                                      Map<String,String> selection, boolean validate) {
        if (selection == null) return Map.of();
        Map<String,String> tokens = new LinkedHashMap<>();
        candidates.forEach(item -> tokens.put(item.sourceKey(), item.token()));
        if (validate && !tokens.entrySet().containsAll(selection.entrySet()))
            throw new IllegalArgumentException("覆盖选择或目标配置已变化，请重新预检");
        if (validate) {
            Set<String> targets = new LinkedHashSet<>();
            for (var item : candidates)
                if (selection.containsKey(item.sourceKey()) && !targets.add(item.targetKey() + ":" + item.optionalFixedVersion()))
                    throw new IllegalArgumentException("多个覆盖项指向同一目标，请重新选择：" + item.targetKey());
        }
        Map<String,String> skipped = new LinkedHashMap<>();
        for (var item : candidates) if (item.optionalFixedVersion() == null && !selection.containsKey(item.sourceKey()))
            skipped.put(item.sourceKey(), "未选择覆盖");
        // 用例上下文可以指向在变量之后处理的规则；反向索引按实际依赖传播，项目归属仍可映射。
        Map<String,Set<String>> consumers = new LinkedHashMap<>();
        for (var resource : resources) {
            for (String dep : dependencies(resource)) consumers.computeIfAbsent(dep, ignored -> new LinkedHashSet<>()).add(resource.key());
        }
        var pending = new java.util.ArrayDeque<>(skipped.keySet());
        while (!pending.isEmpty()) {
            String dep = pending.removeFirst();
            for (String consumer : consumers.getOrDefault(dep, Set.of())) {
                if (skipped.putIfAbsent(consumer, "依赖已跳过：" + dep) == null) pending.addLast(consumer);
            }
        }
        return skipped;
    }

    /**
     * 收集实际包内依赖、固定版本所属资源和用例上下文规则，排除单纯的项目归属关系。
     *
     * @param resource 当前迁移资源及引用描述
     * @return 参与选择传播的上游资源键
     */
    static Set<String> dependencies(TransferBundle.Resource resource) {
        Set<String> dependencies = new LinkedHashSet<>();
        for (var ref : resource.references()) {
            if (!ref.external() && !ref.targetKey().startsWith("PROJECT:")) dependencies.add(ref.targetKey());
        }
        for (var version : resource.versionReferences()) {
            dependencies.add(TransferVersionService.ownerKey(version));
        }
        for (var setting : resource.pageSettings()) {
            if (setting.get("contextDefinitionId") != null) dependencies.add("RULE:" + setting.get("contextDefinitionId"));
        }
        return dependencies;
    }
}
