package com.hengshucredit.rule.server.transfer;

import java.util.*;

/** A member has its own ID map. Shared upstream business content belongs to each selected consumer project. */
final class TransferImportScope {
    private TransferImportScope() {}

    // Only the approved execution transaction may translate a planned new project to its actual ID.
    private static final ThreadLocal<Long> CREATED_GLOBAL_TARGET = new ThreadLocal<>();

    static Long enterGlobalTarget(long id) {
        var previous = CREATED_GLOBAL_TARGET.get();
        CREATED_GLOBAL_TARGET.set(id);
        return previous;
    }

    static void leaveGlobalTarget(Long previous) {
        if (previous == null) CREATED_GLOBAL_TARGET.remove();
        else CREATED_GLOBAL_TARGET.set(previous);
    }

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
