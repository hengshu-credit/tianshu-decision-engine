package com.hengshucredit.rule.server.service;

import java.math.BigDecimal;
import java.util.Map;

/**
 * 数据库变量与在线查询共用的查询限制；行数、内容和超时为0时分别表示不设该项限制。
 *
 * @param maxRows 最多返回的行数
 * @param queryTimeoutSeconds 查询超时，单位为秒
 * @param maxContentBytes 查询结果内容的最大字节数
 */
public record DatabaseQueryOptions(int maxRows, int queryTimeoutSeconds, int maxContentBytes) {
    /**
     * 使用默认配置完成数据库查询选项的初始化。
     *
     * @param maxRows 最大记录
     * @param queryTimeoutSeconds 查询超时，单位为秒
     */
    public DatabaseQueryOptions(int maxRows, int queryTimeoutSeconds) {
        this(maxRows, queryTimeoutSeconds, 0);
    }

    /**
     * 检查数据库查询的资源上限，三个参数分别传零可取消对应限制。
     *
     * @param maxRows 最多返回的行数
     * @param queryTimeoutSeconds 查询超时，单位为秒
     * @param maxContentBytes 查询结果内容的最大字节数
     * @throws IllegalArgumentException 查询行数、内容大小和超时必须是大于或等于 0 的整数
     */
    public DatabaseQueryOptions {
        if (maxRows < 0 || queryTimeoutSeconds < 0 || maxContentBytes < 0) {
            throw new IllegalArgumentException("查询行数、内容大小和超时必须是大于或等于 0 的整数");
        }
    }

    /**
     * 将查询配置转换成行数、内容大小与超时限制。调用入口见 {@code DataObjectSourceResolver.load}。
     *
     * @param config 当前业务配置的字段和值，读取 {@code maxRows}、{@code queryTimeoutSeconds}、{@code maxContentBytes}等字段
     * @param defaultRows 未指定查询行数上限时采用的默认行数
     * @return 数据库查询选项
     */
    public static DatabaseQueryOptions from(Map<String, Object> config, int defaultRows) {
        return new DatabaseQueryOptions(integer(config.get("maxRows"), defaultRows, "最多返回行数"),
                integer(config.get("queryTimeoutSeconds"), 0, "查询超时秒数"),
                integer(config.get("maxContentBytes"), 0, "查询内容大小"));
    }

    /**
     * 对比配置超时和剩余时间，取本次查询可用的等待时长。调用入口见 {@code DBConnectPools.queryInternal}。
     *
     * @param remainingMillis 剩余毫秒
     * @return 受剩余执行时间约束的查询超时
     */
    int timeoutWithinBudget(int remainingMillis) {
        int remainingSeconds = (int) Math.max(1L, (remainingMillis + 999L) / 1000L);
        return queryTimeoutSeconds == 0 ? remainingSeconds : Math.min(queryTimeoutSeconds, remainingSeconds);
    }

    /**
     * 读取整型查询限制。供 {@code from} 使用。
     *
     * @param value 转换前的原始值
     * @param fallback 未取得有效值时的备用值
     * @param label 对外展示的标签
     * @return 整型查询限制
     */
    private static int integer(Object value, int fallback, String label) {
        if (value == null) return fallback;
        try {
            int parsed = new BigDecimal(String.valueOf(value)).intValueExact();
            if (parsed >= 0) return parsed;
        } catch (NumberFormatException | ArithmeticException ignored) {
            // 与前端输入范围保持一致，禁止截断小数或整数溢出。
        }
        throw new IllegalArgumentException(label + "必须是 0 至 2147483647 的整数");
    }
}
