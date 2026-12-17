package com.hengshucredit.rule.server.dashboard;

import com.alibaba.fastjson.JSONObject;

import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 表示看板指标与业务字段之间的对应关系，负责规范化决策结果取值。 */
public final class DashboardMapping {

    /** 仅提供静态操作，禁止外部实例化。 */
    private DashboardMapping() {
    }

    /** 看板映射使用的引用类型枚举。 */
    public enum RefType {
        VARIABLE,
        DATA_OBJECT_FIELD
    }

    /** 看板映射使用的JSON取值来源枚举。 */
    public enum JsonSource {
        INPUT,
        OUTPUT
    }

    /** 看板映射使用的映射来源枚举。 */
    public enum MappingSource {
        PROJECT_OVERRIDE,
        USER_DEFAULT,
        SYSTEM_DEFAULT
    }

    /**
     * 封装看板映射使用的决策取值。
     *
     * @param pass 通过对应的取值
     * @param review 人工复核对应的取值
     * @param reject 拒绝对应的取值
     * @param passRefIds 通过条件关联的资源主键
     * @param reviewRefIds 人工复核条件关联的资源主键
     * @param rejectRefIds 拒绝条件关联的资源主键
     * @param passOperands 通过条件的结构化操作数
     * @param reviewOperands 人工复核条件的结构化操作数
     * @param rejectOperands 拒绝条件的结构化操作数
     */
    public record DecisionValues(Set<String> pass,
                                 Set<String> review,
                                 Set<String> reject,
                                 Set<Long> passRefIds,
                                 Set<Long> reviewRefIds,
                                 Set<Long> rejectRefIds,
                                 List<JSONObject> passOperands,
                                 List<JSONObject> reviewOperands,
                                 List<JSONObject> rejectOperands) {
        /**
         * 构造决策取值，供看板映射使用。
         *
         * @param pass 通过
         * @param review 评审
         * @param reject 拒绝
         * @param passRefIds 通过引用主键集合
         * @param reviewRefIds 评审引用主键集合
         * @param rejectRefIds 拒绝引用主键集合
         */
        public DecisionValues(Set<String> pass, Set<String> review, Set<String> reject,
                              Set<Long> passRefIds, Set<Long> reviewRefIds, Set<Long> rejectRefIds) {
            this(pass, review, reject, passRefIds, reviewRefIds, rejectRefIds, List.of(), List.of(), List.of());
        }
        /**
         * 构造决策取值，供看板映射使用。
         *
         * @param pass 通过
         * @param review 评审
         * @param reject 拒绝
         */
        public DecisionValues(Set<String> pass, Set<String> review, Set<String> reject) {
            this(pass, review, reject, Set.of(), Set.of(), Set.of());
        }
        /**
         * 保存三类结果的固定值、引用主键和操作数，防止编辑影响本次统计口径。
         *
         * @param pass 通过对应的取值
         * @param review 人工复核对应的取值
         * @param reject 拒绝对应的取值
         * @param passRefIds 通过条件关联的资源主键
         * @param reviewRefIds 人工复核条件关联的资源主键
         * @param rejectRefIds 拒绝条件关联的资源主键
         * @param passOperands 通过条件的结构化操作数
         * @param reviewOperands 人工复核条件的结构化操作数
         * @param rejectOperands 拒绝条件的结构化操作数
         */
        public DecisionValues {
            pass = immutable(pass);
            review = immutable(review);
            reject = immutable(reject);
            passRefIds = immutable(passRefIds);
            reviewRefIds = immutable(reviewRefIds);
            rejectRefIds = immutable(rejectRefIds);
            passOperands = copyOperands(passOperands);
            reviewOperands = copyOperands(reviewOperands);
            rejectOperands = copyOperands(rejectOperands);
        }

        /**
         * 复制决策匹配表达式，避免不同配置相互改写。
         *
         * @param values JSON对象集合
         * @return 操作数列表
         */
        private static List<JSONObject> copyOperands(List<JSONObject> values) {
            return values == null ? List.of() : values.stream()
                    .map(value -> JSONObject.parseObject(JSONObject.toJSONString(value))).toList();
        }

        /**
         * 固定本次指标映射的只读内容。
         *
         * @param <T> 调用方约定的返回值类型
         * @param values 输入值集合
         * @return 不可变集合
         */
        private static <T> Set<T> immutable(Set<T> values) {
            return values == null
                    ? Collections.emptySet()
                    : Collections.unmodifiableSet(new LinkedHashSet<>(values));
        }
    }

    /**
     * 统一用于匹配的决策值表示。调用入口见 {@code DashboardDecisionExpressions.values}。
     *
     * @param value 待处理的原值
     * @return 决策值
     */
    public static String normalizeDecisionValue(String value) {
        String text = value.trim().toUpperCase(java.util.Locale.ROOT);
        if (text.matches("-?(0|[1-9]\\d*)(\\.\\d+)?([Ee][+-]?\\d+)?")) {
            try { return new java.math.BigDecimal(text).stripTrailingZeros().toEngineeringString(); }
            catch (NumberFormatException ignored) { /* 保留非数值结果编码。 */ }
        }
        return text;
    }

    /**
     * 封装看板映射使用的已保存的映射。
     *
     * @param refType 与引用主键配套的资源类型
     * @param refId 被引用资源的主键
     * @param jsonSource JSON取值来源
     * @param decisionValues 决策取值
     */
    public record StoredMapping(RefType refType,
                                Long refId,
                                JsonSource jsonSource,
                                DecisionValues decisionValues) {
    }

    /**
     * 封装看板映射使用的已解析映射。
     *
     * @param metricField 指标字段
     * @param refType 与引用主键配套的资源类型
     * @param refId 被引用资源的主键
     * @param jsonSource JSON取值来源
     * @param jsonPath JSON路径
     * @param referenceLabel 引用标签
     * @param mappingSource 映射来源
     * @param valid 是否有效
     * @param errorMessage 失败的具体说明
     * @param decisionValues 决策取值
     * @param decisionExpressions 决策表达式
     */
    public record ResolvedMapping(DashboardMetricField metricField,
                                  RefType refType,
                                  Long refId,
                                  JsonSource jsonSource,
                                  String jsonPath,
                                  String referenceLabel,
                                  MappingSource mappingSource,
                                  boolean valid,
                                  String errorMessage,
                                  DecisionValues decisionValues,
                                  @com.fasterxml.jackson.annotation.JsonIgnore DashboardDecisionExpressions.Prepared decisionExpressions) {
        /**
         * 构造已解析映射，供看板映射使用。
         *
         * @param metricField 指标字段
         * @param refType 与引用主键配套的资源类型
         * @param refId 被引用资源的主键
         * @param jsonSource JSON取值来源
         * @param jsonPath JSON路径
         * @param referenceLabel 引用标签
         * @param mappingSource 映射来源
         * @param valid 是否有效
         * @param errorMessage 失败的具体说明
         * @param decisionValues 决策取值
         */
        public ResolvedMapping(DashboardMetricField metricField, RefType refType, Long refId,
                               JsonSource jsonSource, String jsonPath, String referenceLabel,
                               MappingSource mappingSource, boolean valid, String errorMessage,
                               DecisionValues decisionValues) {
            this(metricField, refType, refId, jsonSource, jsonPath, referenceLabel, mappingSource,
                    valid, errorMessage, decisionValues, null);
        }
    }

    /** 看板映射使用的已解析映射关系。 */
    public static final class ResolvedMappings {
        private final Map<DashboardMetricField, ResolvedMapping> values;

        /**
         * 构造已解析映射关系，供看板映射使用。
         *
         * @param values 按字段名或资源键组织的取值
         */
        public ResolvedMappings(Map<DashboardMetricField, ResolvedMapping> values) {
            EnumMap<DashboardMetricField, ResolvedMapping> copy =
                    new EnumMap<>(DashboardMetricField.class);
            if (values != null) copy.putAll(values);
            this.values = Collections.unmodifiableMap(copy);
        }

        /**
         * 取出指定指标配置。
         *
         * @param field 当前处理的字段
         * @return 已解析映射
         */
        public ResolvedMapping get(DashboardMetricField field) {
            return values.get(field);
        }

        /**
         * 取得参与决策分类的比较值。
         *
         * @return 看板指标字段已解析映射
         */
        public Map<DashboardMetricField, ResolvedMapping> values() {
            return values;
        }
    }
}
