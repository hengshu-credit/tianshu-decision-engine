package com.hengshucredit.rule.server.security;

import java.util.Set;
import java.util.function.Supplier;

/** 仅在解析已发布配置的限定查询中启用依赖读取上下文。历史列表和写入继续按账户归属隔离。 */
public final class PublishedDependencyRead {
    private static final ThreadLocal<Boolean> ACTIVE = new ThreadLocal<>();
    private static final Set<String> TABLES = Set.of("governed_resource_version", "rule_model_version",
            "rule_function_version", "rule_definition_version", "rule_version_binding", "rule_revision");

    /** 仅提供受控读取入口，当前读取状态由线程上下文管理。 */
    private PublishedDependencyRead() { }

    /**
     * 在单次已发布依赖读取期间标记当前线程，嵌套调用沿用外层状态，退出时清理。
     *
     * @param <T> 查询返回类型
     * @param select 只包含必要依赖读取的回调
     * @return 目标依赖查询结果
     */
    public static <T> T readPublished(Supplier<T> select) {
        if (Boolean.TRUE.equals(ACTIVE.get())) return select.get();
        ACTIVE.set(true);
        try { return select.get(); }
        finally { ACTIVE.remove(); }
    }

    /**
     * 仅在受控读取期间检查白名单表和指定 Mapper 的按主键或列表读取方法。
     *
     * @param table 受查询的业务表名
     * @param statement 完整 Mapper 语句标识
     * @return 当前查询可应用发布依赖读取规则时为 true
     */
    static boolean applies(String table, String statement) {
        if (!Boolean.TRUE.equals(ACTIVE.get()) || !TABLES.contains(table) || statement == null) return false;
        return statement.startsWith("com.hengshucredit.rule.server.mapper.")
                && (statement.endsWith(".selectById") || statement.endsWith(".selectList"));
    }
}
