package com.hengshucredit.rule.core.compiler;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** 来源状态操作符与运行时 sidecar 维度的唯一映射。 */
final class SourceStatusOperators {

    private static final Map<String, Expectation> EXPECTATIONS;

    static {
        Map<String, Expectation> values = new LinkedHashMap<>();
        put(values, "source_success", "OUTCOME", "SUCCESS");
        put(values, "source_error", "OUTCOME", "ERROR");
        put(values, "source_timeout", "OUTCOME", "TIMEOUT");
        put(values, "source_billed", "BILLED", "TRUE");
        put(values, "source_not_billed", "BILLED", "FALSE");
        put(values, "source_retried", "RETRIED", "TRUE");
        put(values, "source_circuit_open", "CIRCUIT_OPEN", "TRUE");
        put(values, "source_exception", "EXCEPTION", "TRUE");
        put(values, "source_fallback", "FALLBACK_USED", "TRUE");
        put(values, "source_cache_enabled", "CACHE_CONFIGURED", "TRUE");
        put(values, "source_cache_disabled", "CACHE_CONFIGURED", "FALSE");
        put(values, "source_cache_hit", "CACHE_STATE", "HIT");
        put(values, "source_cache_miss", "CACHE_STATE", "MISS");
        put(values, "source_cache_unavailable", "CACHE_STATE", "UNAVAILABLE");
        put(values, "source_origin_live", "DATA_ORIGIN", "LIVE");
        put(values, "source_origin_cache", "DATA_ORIGIN", "CACHE");
        put(values, "source_origin_stale_cache", "DATA_ORIGIN", "STALE_CACHE");
        put(values, "source_has_data", "DATA_STATE", "HAS_DATA");
        put(values, "source_no_data", "DATA_STATE", "NO_DATA");
        put(values, "source_match_hit", "MATCH_STATE", "HIT");
        put(values, "source_match_miss", "MATCH_STATE", "MISS");
        put(values, "source_output_present", "PRESENCE", "PRESENT");
        put(values, "source_output_missing", "PRESENCE", "MISSING");
        put(values, "source_field_present", "PRESENCE", "PRESENT");
        put(values, "source_field_missing", "PRESENCE", "MISSING");
        put(values, "source_field_invalid", "PRESENCE", "INVALID");
        EXPECTATIONS = Collections.unmodifiableMap(values);
    }

    /**
     * 限制实例化，来源状态运算符共用只读映射表。
     */
    private SourceStatusOperators() {
    }

    /**
     * 判断条件是否由来源状态编译器处理。
     *
     * @param operator 设计器运算符
     * @return 运算符已登记状态维度时为 true
     */
    static boolean supports(String operator) {
        return EXPECTATIONS.containsKey(operator);
    }

    /**
     * 查询来源状态条件对应的比较维度与期望值。
     *
     * @param operator 设计器运算符
     * @return 状态判断约定，未登记时为 null
     */
    static Expectation expectation(String operator) {
        return EXPECTATIONS.get(operator);
    }

    /**
     * 初始化阶段登记一个状态谓词及运行时比较规则。
     *
     * @param values 正在构造的映射表
     * @param operator 设计器运算符
     * @param dimension 运行时状态维度
     * @param expected 该维度的目标取值
     */
    private static void put(Map<String, Expectation> values, String operator,
                            String dimension, String expected) {
        values.put(operator, new Expectation(dimension, expected));
    }

    /**
     * 将一个来源状态谓词对应到运行时查询的维度及目标值。
     */
    static final class Expectation {
        final String dimension;
        final String expected;

        /**
         * 保存一次状态判断所需的两个参数。
         *
         * @param dimension 查询的状态维度
         * @param expected 命中时该维度应有的值
         */
        Expectation(String dimension, String expected) {
            this.dimension = dimension;
            this.expected = expected;
        }
    }
}
