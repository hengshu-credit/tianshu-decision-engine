package com.hengshucredit.rule.server.transfer;

import com.hengshucredit.rule.server.artifact.CanonicalJson;

import java.util.*;

/**
 * 兼容含独立规则版本条目的旧包，核对历史归属和设计契约后再展开可直接使用的固定版本。
 */
final class TransferArchivedRuleVersions {
    /**
     * 限制实例化，旧包中的历史规则关系由统一入口展开。
     */
    private TransferArchivedRuleVersions() {}

    /**
     * 核对旧包规则归属与内容。仅在历史快照与所属规则设计一致时建立独立版本别名和引用。
     *
     * @param decoded 已校验的迁移包清单及附件
     * @return 展开后的解码包，无可展开版本时返回原对象
     */
    static TransferBundleCodec.Decoded expand(TransferBundleCodec.Decoded decoded) {
        var source = TransferSelection.index(decoded.bundle().resources());
        var versions = new LinkedHashMap<String, TransferBundle.Resource>();
        var aliases = new HashMap<String, String>();
        long handle = Long.MAX_VALUE;
        for (var item : source.values()) {
            if (!item.key().startsWith("RULE_VERSION:")) continue;
            var config = item.configuration();
            var owner = source.get("RULE:" + config.get("definitionId"));
            if (owner == null
                    || !(config.get("snapshot") instanceof Map<?, ?> snapshot)
                    || !(owner.configuration().get("content") instanceof Map<?, ?> content))
                continue;
            if (!sameId(config.get("definitionId"), snapshot.get("definitionId"))
                    || !sameId(config.get("snapshotId"), snapshot.get("id"))
                    || !Objects.equals(
                            String.valueOf(config.get("versionNo")),
                            String.valueOf(
                                    snapshot.get("businessVersion") != null
                                            ? snapshot.get("businessVersion")
                                            : snapshot.get("version"))))
                throw new IllegalArgumentException("包内规则版本的归属或版本号不一致：" + item.key());
            // Earlier exports did not describe independent historical graphs. A different graph
            // needs an explicit target binding.
            if (!sameDocument(content.get("modelJson"), snapshot.get("modelJson"))
                    || !sameDocument(
                            content.get("openApiConfigJson"), snapshot.get("openApiConfigJson")))
                continue;
            String alias;
            do {
                alias = "RULE:" + handle--;
            } while (source.containsKey(alias) || versions.containsKey(alias));
            var frozen = TransferBundle.copyConfiguration(owner.configuration());
            frozen.put("_transferSourceRuleBinding", TransferKey.parse(item.key()).id());
            var fixed =
                    new TransferBundle.Resource(
                            alias,
                            frozen,
                            owner.references(),
                            owner.requiredEnvironmentFields(),
                            owner.versionReferences(),
                            List.of(),
                            Math.toIntExact(
                                    TransferVersionReferences.positive(config.get("versionNo"))),
                            owner.key());
            versions.put(alias, fixed);
            aliases.put(item.key(), alias);
        }
        if (aliases.isEmpty()) return decoded;
        var result = new ArrayList<TransferBundle.Resource>();
        var combined = new ArrayList<>(source.values());
        combined.addAll(versions.values());
        for (var item : combined) {
            var cfg = item.configuration();
            var edges = item.references();
            String pinned = aliases.get(item.key());
            if (pinned != null) {
                cfg = TransferBundle.copyConfiguration(cfg);
                cfg.put("definitionId", TransferKey.parse(pinned).id());
                edges =
                        edges.stream()
                                .map(
                                        edge ->
                                                "/definitionId".equals(edge.path())
                                                        ? new TransferBundle.Reference(
                                                                edge.path(),
                                                                pinned,
                                                                null,
                                                                false,
                                                                String.valueOf(
                                                                        versions.get(pinned)
                                                                                .configuration()
                                                                                .get("ruleCode")),
                                                                edge.targetName())
                                                        : edge)
                                .toList();
            }
            var refs = new ArrayList<Map<String, Object>>();
            for (var sourceRef : item.versionReferences()) {
                var ref = new LinkedHashMap<>(sourceRef);
                if ("RULE_BINDING".equals(ref.get("versionSource"))) {
                    String owner = aliases.get("RULE_VERSION:" + ref.get("versionId"));
                    if (owner != null
                            && ("RULE:" + ref.get("ownerId"))
                                    .equals(versions.get(owner).latestResourceKey()))
                        ref.put("packedResourceKey", owner);
                }
                refs.add(ref);
            }
            result.add(
                    new TransferBundle.Resource(
                            item.key(),
                            cfg,
                            edges,
                            item.requiredEnvironmentFields(),
                            refs,
                            item.pageSettings(),
                            item.fixedBusinessVersion(),
                            item.latestResourceKey()));
        }
        return decoded.withBundle(new TransferBundle(decoded.bundle().roots(), result, decoded.bundle().warnings()));
    }

    /**
     * 比较不同数字表示的资源身份。
     *
     * @param first 源主键
     * @param second 待核对主键
     * @return 两侧均存在且文本一致时为 true
     */
    private static boolean sameId(Object first, Object second) {
        return first != null && second != null && first.toString().equals(second.toString());
    }

    /**
     * 按 JSON 文档语义核对规则模型或 OpenAPI 配置。
     *
     * @param first 当前配置
     * @param second 归档配置
     * @return 内容等价或均未提供时为 true
     */
    private static boolean sameDocument(Object first, Object second) {
        if (first == null || second == null) return first == second;
        return CanonicalJson.sameDocument(
                first instanceof String s ? s : CanonicalJson.write(first),
                second instanceof String s ? s : CanonicalJson.write(second));
    }
}
