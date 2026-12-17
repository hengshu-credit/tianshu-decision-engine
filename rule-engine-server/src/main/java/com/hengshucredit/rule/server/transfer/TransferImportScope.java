package com.hengshucredit.rule.server.transfer;

import java.util.*;

/**
 * 按每个成员的显式选择确定导入范围，区分受保护全局项、项目实际依赖的共享内容和可单独选择去向的全局项。
 */
final class TransferImportScope {
    /**
     * 限制实例化，迁移项目去向按调用线程临时传递。
     */
    private TransferImportScope() {}

    // 仅由审批通过后的执行事务登记新建项目的实际主键。
    private static final ThreadLocal<Long> CREATED_GLOBAL_TARGET = new ThreadLocal<>();

    /**
     * 在本线程记录为全局内容新建的项目，操作结束后交给 leaveGlobalTarget 恢复。
     *
     * @param id 新建项目主键
     * @return 进入前已绑定的目标项目主键
     */
    static Long enterGlobalTarget(long id) {
        var previous = CREATED_GLOBAL_TARGET.get();
        CREATED_GLOBAL_TARGET.set(id);
        return previous;
    }

    /**
     * 退出当前导入范围，恢复上层项目绑定或移除线程状态。
     *
     * @param previous 进入时返回的原项目主键
     */
    static void leaveGlobalTarget(Long previous) {
        if (previous == null) CREATED_GLOBAL_TARGET.remove();
        else CREATED_GLOBAL_TARGET.set(previous);
    }

    /**
     * 沿实际依赖区分项目使用的共享项与独立全局内容，应用去向选择并保护内置定义。
     *
     * @param selected 本次选择的资源列表
     * @param bundle 迁移资源清单、起点与警告
     * @param options 目标范围、逐项策略和显式绑定等导入选项
     * @param lookup 核对目标端内置身份的查询服务
     * @return 已按目标范围标记的资源列表
     */
    static List<TransferBundle.Resource> resolve(
            List<TransferBundle.Resource> selected,
            TransferBundle bundle,
            TransferImportOptions options,
            TransferProjectUpdate lookup) {
        if (options.decisions() == null) return selected;
        var byKey = TransferSelection.index(bundle.resources());
        var reached = new LinkedHashSet<String>();
        var pending = new ArrayDeque<String>();
        for (var item : selected)
            if (!TransferProjectUpdate.shared(item, byKey) && !item.key().startsWith("PROJECT:"))
                pending.add(item.key());
        while (!pending.isEmpty()) {
            var key = pending.removeFirst();
            if (!reached.add(key)) continue;
            var node = byKey.get(key);
            if (node != null) pending.addAll(TransferOverwriteCandidate.dependencies(node));
        }
        var project =
                bundle.resources().stream()
                        .filter(item -> item.key().startsWith("PROJECT:"))
                        .findFirst()
                        .orElse(null);
        var result = new ArrayList<TransferBundle.Resource>();
        for (var item : selected) {
            if (!TransferProjectUpdate.shared(item, byKey)) {
                result.add(item);
                continue;
            }
            var type = TransferKey.parse(item.key()).type();
            var original = byKey.get(item.key());
            boolean builtin =
                    lookup != null && lookup.builtinGlobal(type, original.configuration());
            if (builtin) {
                var choice = options.decision(item.key());
                if (choice != null
                        && (!"REUSE".equals(choice.action())
                                || !Objects.equals(
                                        item.configuration().get(type.codeField),
                                        original.configuration().get(type.codeField))))
                    throw new IllegalArgumentException(
                            "内置项只允许复用当前生产配置：" + original.configuration().get(type.codeField));
            }
            boolean platform =
                    type == TransferResourceType.FUNCTION
                            && TransferFunctionTargets.reserved(original.configuration());
            boolean used = reached.contains(item.key());
            var global = options.decisions().global();
            if (!builtin && !platform && !used && global != null && "SKIP".equals(global.mode()))
                continue;
            var cfg = TransferBundle.copyConfiguration(item.configuration());
            cfg.put("_transferOriginScope", "GLOBAL");
            if (builtin) cfg.put("_transferProtectedGlobal", true);
            if (!used && (global == null || "GLOBAL".equals(global.mode())))
                cfg.put("_transferPreserveGlobal", true);
            if (!builtin
                    && !platform
                    && used
                    && project != null
                    && !"GLOBAL".equals(options.normalizedScope())) {
                cfg.put("scope", "PROJECT");
                cfg.put("projectId", TransferKey.parse(project.key()).id());
            } else if (!builtin
                    && !platform
                    && !used
                    && global != null
                    && "EXISTING".equals(global.mode())) {
                cfg.put("_transferGlobalDestination", global.projectId());
            } else if (!builtin
                    && !platform
                    && !used
                    && global != null
                    && "NEW".equals(global.mode())) {
                if (CREATED_GLOBAL_TARGET.get() == null)
                    cfg.put("_transferNewGlobalProject", global.code());
                else cfg.put("_transferGlobalDestination", CREATED_GLOBAL_TARGET.get());
            }
            result.add(
                    new TransferBundle.Resource(
                            item.key(),
                            cfg,
                            item.references(),
                            item.requiredEnvironmentFields(),
                            item.versionReferences(),
                            item.pageSettings(),
                            item.fixedBusinessVersion(),
                            item.latestResourceKey()));
        }
        return List.copyOf(result);
    }
}
