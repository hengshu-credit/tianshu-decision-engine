package com.hengshucredit.rule.server.transfer;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;

/** 用户确认的覆盖项只公开差异字段名及目标状态摘要。 */
public record TransferOverwriteCandidate(String sourceKey, String targetKey, String resourceType, String resourceCode,
                                         Long targetProjectId, List<String> changedFields, String token, Integer optionalFixedVersion) {
    public TransferOverwriteCandidate(String sourceKey, String targetKey, String resourceType, String resourceCode,
                                      Long targetProjectId, List<String> changedFields, String token) {
        this(sourceKey,targetKey,resourceType,resourceCode,targetProjectId,changedFields,token,null);
    }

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
