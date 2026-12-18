package com.hengshucredit.rule.server.service;

import com.fasterxml.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** 按完整规则帧和子项耗时频次统计命中、失败与分位数，名称采用物理审计顺序中的首个非空值。 */
final class RuleFrameStatistics {
    /**
     * 聚合规则集统计时使用的分组键，隔离不同规则下的同名子项。
     *
     * @param kind 统计维度，区分总览、规则和子项
     * @param rule 规则帧标识
     * @param item 规则内的子项标识
     */
    private record Key(String kind, String rule, String item) {}

    private final Map<Key, Counter> counters = new LinkedHashMap<>();
    private final Map<String, Long> coverage = new LinkedHashMap<>();

    /**
     * 记录本条日志的统计覆盖情况，再按规则编码过滤并累加规则帧、总览与子项计数。
     *
     * @param status 轨迹的覆盖状态
     * @param frames 从执行日志提取的规则集帧数组
     * @param filter 可选的规则编码，空白时全部统计
     */
    void add(String status, JsonNode frames, String filter) {
        coverage.merge(status, 1L, Long::sum);
        for (var frame : frames) {
            String code = frame.path("ruleCode").textValue();
            if (filter != null && !filter.isBlank() && !filter.equals(code)) continue;
            var key = new Key("RULE", frame.path("key").asText(), "");
            counters.computeIfAbsent(key, k -> new Counter()).add(frame);
            counters.computeIfAbsent(new Key("OVERVIEW", null, null), k -> new Counter())
                    .add(frame);
            for (var item : frame.path("items")) {
                var itemKey = new Key("ITEM", key.rule(), item.path("key").asText());
                counters.computeIfAbsent(itemKey, k -> new Counter()).add(item);
            }
        }
    }

    /**
     * 将分组累计值和各覆盖状态的记录数整理为可展示指标。
     *
     * @return 规则、子项、总览和覆盖情况的统计行
     */
    List<Map<String, Object>> rows() {
        List<Map<String, Object>> result = new ArrayList<>();
        counters.forEach((key, counter) -> result.add(counter.metrics(key)));
        coverage.forEach(
                (status, count) ->
                        result.add(
                                new LinkedHashMap<>(
                                        Map.of(
                                                "kind",
                                                "COVERAGE",
                                                "ruleCode",
                                                status,
                                                "evaluationCount",
                                                count))));
        return result;
    }

    /** 单个分组的执行计数、命中、失败及耗时频数表，支持从全部样本精确计算分位点。 */
    private static final class Counter {
        private final TreeMap<Long, Long> costs = new TreeMap<>();
        private long count, hits, failures;
        private BigDecimal sum = BigDecimal.ZERO;
        private Long id;
        private String code, name;

        /**
         * 累计一次求值的命中、失败与耗时并补齐尚未取得的规则名称。
         *
         * @param node 规则帧或其单个子项的统计节点
         */
        void add(JsonNode node) {
            count++;
            hits += node.path("hit").asLong();
            failures += node.path("failed").asLong();
            long cost = node.path("cost").asLong();
            sum = sum.add(BigDecimal.valueOf(cost));
            costs.merge(cost, 1L, Long::sum);
            if (node.path("ruleId").isIntegralNumber()) id = node.get("ruleId").longValue();
            if (code == null) code = node.path("ruleCode").textValue();
            if (name == null) name = node.path("ruleName").textValue();
        }

        /**
         * 从分组计数生成命中率、失败率、平均耗时及 P95、P99 指标。
         *
         * @param key 当前计数器对应的统计分组
         * @return 含分组身份和运行指标的输出行
         */
        Map<String, Object> metrics(Key key) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("kind", key.kind());
            row.put("key", key.rule());
            if ("ITEM".equals(key.kind())) row.put("itemKey", key.item());
            row.put("ruleId", id);
            row.put("ruleCode", code);
            row.put("ruleName", name);
            row.put("evaluationCount", count);
            row.put("hitCount", hits);
            row.put("failureCount", failures);
            row.put("hitRate", (double) hits / count);
            row.put("failureRate", (double) failures / count);
            row.put(
                    "avgCostTimeMs",
                    sum.divide(BigDecimal.valueOf(count), 4, RoundingMode.HALF_UP).doubleValue());
            row.put("p95CostTimeMs", percentile(95));
            row.put("p99CostTimeMs", percentile(99));
            return row;
        }

        /**
         * 按耗时从小到大累加频数，采用向上取整的目标秩选择样本。
         *
         * @param pct 目标百分位，如 95 或 99
         * @return 所选分位点的耗时毫秒数，频数不足时报告状态错误
         */
        long percentile(int pct) {
            long left = (count * pct + 99) / 100;
            for (var entry : costs.entrySet()) {
                left -= entry.getValue();
                if (left <= 0) return entry.getKey();
            }
            throw new IllegalStateException("规则集耗时频数不完整");
        }
    }
}
