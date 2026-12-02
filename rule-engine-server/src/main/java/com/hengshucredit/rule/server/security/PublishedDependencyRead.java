package com.hengshucredit.rule.server.security;

import java.util.Set;
import java.util.function.Supplier;

/** 仅包围解析已发布配置时的单次读取；历史列表和写入继续按记录归属隔离。 */
public final class PublishedDependencyRead {
    private static final ThreadLocal<Boolean> ACTIVE = new ThreadLocal<>();
    private static final Set<String> TABLES = Set.of("governed_resource_version", "rule_model_version",
            "rule_function_version", "rule_definition_version", "rule_version_binding", "rule_revision");

    private PublishedDependencyRead() { }

    public static <T> T readPublished(Supplier<T> select) {
        if (Boolean.TRUE.equals(ACTIVE.get())) return select.get();
        ACTIVE.set(true);
        try { return select.get(); }
        finally { ACTIVE.remove(); }
    }

    static boolean applies(String table, String statement) {
        if (!Boolean.TRUE.equals(ACTIVE.get()) || !TABLES.contains(table) || statement == null) return false;
        return statement.startsWith("com.hengshucredit.rule.server.mapper.")
                && (statement.endsWith(".selectById") || statement.endsWith(".selectList"));
    }
}
