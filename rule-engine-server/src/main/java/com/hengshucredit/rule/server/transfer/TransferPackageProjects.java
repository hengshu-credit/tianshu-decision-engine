package com.hengshucredit.rule.server.transfer;

import java.util.*;

/**
 * 将一个普通归档中的多项目配置按目标拆分，按每个项目的依赖范围分别构建写入映射。
 */
final class TransferPackageProjects {
    /**
     * 同一原包中一个来源项目及其实际需要的上游配置。
     *
     * @param code 来源项目编码，未拆分时为空串
     * @param decoded 包含本成员清单的解码结果
     * @param options 只对本成员生效的目标及操作选择
     */
    record Member(
            String code, TransferBundleCodec.Decoded decoded, TransferImportOptions options) {}

    /**
     * 限制实例化，普通包的多项目拆分使用静态入口。
     */
    private TransferPackageProjects() {}

    /**
     * 根据项目去向遍历各自依赖，共享上游分别保留，独立全局项归到首个成员处理。
     *
     * @param file 已解析的普通迁移包
     * @param options 目标范围、逐项策略和显式绑定等导入选项
     * @return 各项目对应的资源子包与隔离选项
     */
    static List<Member> split(TransferBundleCodec.Decoded file, TransferImportOptions options) {
        var choices = options.decisions();
        var projects =
                file.bundle().resources().stream()
                        .filter(r -> r.key().startsWith("PROJECT:"))
                        .toList();
        if (choices == null || projects.size() < 2 || "GLOBAL".equals(options.normalizedScope()))
            return List.of(
                    new Member(
                            "",
                            file,
                            choices == null ? options : options.reviewedMember("", choices)));
        var index = TransferSelection.index(file.bundle().resources());
        var allUsed = new HashSet<String>();
        var closures = new LinkedHashMap<String, Set<String>>();
        for (var project : projects) {
            String code = String.valueOf(project.configuration().get("projectCode"));
            var target = choices.projects().get(code);
            if (target == null) throw new IllegalArgumentException("请为源项目选择去向：" + code);
            if ("SKIP".equals(target.mode())
                    || choices.rows() != null && choices.member(code).isEmpty()) continue;
            long id = TransferKey.parse(project.key()).id();
            var needed = new LinkedHashSet<String>();
            var pending = new ArrayDeque<String>();
            pending.add(project.key());
            for (var row : file.bundle().resources()) {
                var owner = row.configuration().get("projectId");
                if (row.key().startsWith("EXTERNAL_API:")) {
                    var provider =
                            index.get(
                                    "EXTERNAL_DATASOURCE:"
                                            + row.configuration().get("datasourceId"));
                    if (provider != null) owner = provider.configuration().get("projectId");
                }
                if (String.valueOf(id).equals(String.valueOf(owner))) pending.add(row.key());
            }
            while (!pending.isEmpty()) {
                String key = pending.removeFirst();
                var resource = index.get(key);
                if (resource != null && needed.add(key))
                    pending.addAll(TransferOverwriteCandidate.dependencies(resource));
            }
            allUsed.addAll(needed);
            closures.put(code, needed);
        }
        if (closures.isEmpty()) throw new IllegalArgumentException("没有勾选需要导入的项目或资源");
        var first = closures.values().iterator().next();
        for (var item : index.values())
            if (!allUsed.contains(item.key()) && TransferProjectUpdate.shared(item, index))
                first.add(item.key());
        var result = new ArrayList<Member>();
        for (var entry : closures.entrySet()) {
            var dest = choices.projects().get(entry.getKey());
            var resources =
                    file.bundle().resources().stream()
                            .filter(r -> entry.getValue().contains(r.key()))
                            .toList();
            var bundle =
                    new TransferBundle(
                            file.bundle().roots().stream()
                                    .filter(entry.getValue()::contains)
                                    .toList(),
                            resources,
                            file.bundle().warnings());
            var decoded = file.withBundle(bundle);
            var project =
                    resources.stream()
                            .filter(r -> r.key().startsWith("PROJECT:"))
                            .findFirst()
                            .orElseThrow();
            boolean create = "NEW".equals(dest.mode());
            var scoped =
                    new TransferImportOptions(
                                    dest.projectId(),
                                    "PROJECT",
                                    options.normalizedVariablePolicy(),
                                    options.normalizedResourcePolicy(),
                                    options.normalizedSuffix(),
                                    create,
                                    create ? dest.code() : entry.getKey(),
                                    dest.name(),
                                    create
                                            ? Map.of()
                                            : Map.of(
                                                    Long.toString(
                                                            TransferKey.parse(project.key()).id()),
                                                    dest.projectId()),
                                    options.publishRules(),
                                    null,
                                    options.resourceBindings(),
                                    options.fieldBindings(),
                                    options.resourceActions(),
                                    options.versionBindings(),
                                    options.updateFunctions(),
                                    create ? Map.of() : Map.of(entry.getKey(), dest.projectId()),
                                    options.overwriteSelection(),
                                    null,
                                    options.skipTestCases(),
                                    choices)
                            .reviewedMember(entry.getKey(), choices);
            result.add(new Member(entry.getKey(), decoded, scoped));
        }
        return result;
    }
}
