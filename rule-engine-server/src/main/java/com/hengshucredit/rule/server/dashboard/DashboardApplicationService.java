package com.hengshucredit.rule.server.dashboard;

import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** 根据看板字段映射汇总进件与决策结果，生成业务维度的统计信息。 */
@Service
public class DashboardApplicationService {

    private static final List<AmountBucket> AMOUNT_BUCKETS = List.of(
            new AmountBucket("[0,1000)", "0–999", BigDecimal.ZERO,
                    new BigDecimal("1000")),
            new AmountBucket("[1000,3000)", "1,000–2,999",
                    new BigDecimal("1000"), new BigDecimal("3000")),
            new AmountBucket("[3000,5000)", "3,000–4,999",
                    new BigDecimal("3000"), new BigDecimal("5000")),
            new AmountBucket("[5000,10000)", "5,000–9,999",
                    new BigDecimal("5000"), new BigDecimal("10000")),
            new AmountBucket("[10000,30000)", "10,000–29,999",
                    new BigDecimal("10000"), new BigDecimal("30000")),
            new AmountBucket("[30000,50000)", "30,000–49,999",
                    new BigDecimal("30000"), new BigDecimal("50000")),
            new AmountBucket("[50000,100000)", "50,000–99,999",
                    new BigDecimal("50000"), new BigDecimal("100000")),
            new AmountBucket("[100000,+∞)", "100,000及以上",
                    new BigDecimal("100000"), null));

    private final DashboardQueryRepository repository;

    /**
     * 初始化进件统计所需的协作组件。
     *
     * @param repository 看板查询数据仓库
     */
    public DashboardApplicationService(DashboardQueryRepository repository) {
        this.repository = repository;
    }

    /**
     * 按有效字段映射分析进件量、决策分布和业务指标。
     *
     * @param criteria 查询范围和过滤条件
     * @param access 访问
     * @param mappings 映射关系
     * @return 进件量、业务分布及字段映射诊断
     */
    public DashboardResponses.Applications analyze(
            DashboardCriteria criteria,
            DashboardAccessContext access,
            DashboardMapping.ResolvedMappings mappings) {
        if (!access.can("rule:view")) {
            return DashboardResponses.Applications.hidden(criteria);
        }
        List<DashboardQueryRepository.ApplicationRow> rows = latest(
                repository.applicationRows(criteria, mappings));
        long pass = 0L;
        long review = 0L;
        long reject = 0L;
        Set<String> devices = new HashSet<>();
        TreeMap<Long, Long> periods = new TreeMap<>();
        long excludedPeriods = 0L;
        long[] amounts = new long[AMOUNT_BUCKETS.size()];
        long excludedAmounts = 0L;
        Map<GridKey, GridStats> grids = new TreeMap<>();
        Map<String, Long> coordinateExclusions = new LinkedHashMap<>();

        DashboardMapping.ResolvedMapping decisionMapping = mappings.get(
                DashboardMetricField.DECISION_RESULT);

        long invalidDecisionExpressions = 0;
        for (DashboardQueryRepository.ApplicationRow row : rows) {
            Decision classification = Decision.UNKNOWN;
            if (decisionMapping != null && decisionMapping.valid()) {
                try {
                    classification = classify(row, decisionMapping);
                } catch (RuntimeException error) {
                    invalidDecisionExpressions++;
                }
            }
            if (classification == Decision.PASS) pass++;
            if (classification == Decision.REVIEW) review++;
            if (classification == Decision.REJECT) reject++;
            if (hasText(row.device())) devices.add(row.device().trim());

            Long period = nonNegativeInteger(row.period());
            if (period == null) {
                excludedPeriods++;
            } else {
                periods.merge(period, 1L, Long::sum);
            }

            BigDecimal amount = nonNegativeDecimal(row.amount());
            if (amount == null) {
                excludedAmounts++;
            } else {
                amounts[amountBucket(amount)]++;
            }

            Coordinate coordinate = coordinate(row.longitude(), row.latitude());
            if (coordinate.reason != null) {
                coordinateExclusions.merge(coordinate.reason, 1L, Long::sum);
            } else {
                grids.computeIfAbsent(new GridKey(coordinate.longitude,
                        coordinate.latitude), key -> new GridStats())
                        .add(classification);
            }
        }

        long count = rows.size();
        long unclassified = count - pass - review - reject;
        DashboardResponses.ApplicationSummary summary =
                new DashboardResponses.ApplicationSummary(count, pass, review,
                        reject, unclassified, devices.size(), rate(pass, count),
                        rate(review, count), count == 0L);
        DashboardResponses.Distribution periodDistribution = periods(
                periods, count - excludedPeriods, excludedPeriods);
        DashboardResponses.Distribution amountDistribution = amounts(
                amounts, count - excludedAmounts, excludedAmounts);
        DashboardResponses.GeoDistribution geo = geo(grids,
                count - coordinateExclusions.values().stream()
                        .mapToLong(Long::longValue).sum(),
                coordinateExclusions);
        List<DashboardResponses.MappingIssue> issues = new ArrayList<>(mappingIssues(mappings));
        if (invalidDecisionExpressions > 0) issues.add(new DashboardResponses.MappingIssue(
                DashboardMetricField.DECISION_RESULT, invalidDecisionExpressions + " 条记录的决策取值缺失、计算失败或组间重叠，已计入未分类"));
        return new DashboardResponses.Applications(true,
                DashboardResponses.Metadata.from(criteria), summary,
                periodDistribution, amountDistribution, geo,
                issues);
    }

    /**
     * 按进件标识选取用于统计的最新记录。供 {@code analyze} 使用。
     *
     * @param source 进件记录集合
     * @return 按进件标识去重后的最新记录
     */
    private List<DashboardQueryRepository.ApplicationRow> latest(
            List<DashboardQueryRepository.ApplicationRow> source) {
        Map<String, DashboardQueryRepository.ApplicationRow> latest =
                new LinkedHashMap<>();
        if (source == null) return List.of();
        for (DashboardQueryRepository.ApplicationRow row : source) {
            if (row == null || row.id() == null) continue;
            String key = applicationKey(row);
            DashboardQueryRepository.ApplicationRow current = latest.get(key);
            if (current == null || newer(row, current)) latest.put(key, row);
        }
        return new ArrayList<>(latest.values());
    }

    /**
     * 从当前进件行生成归并键。供 {@code latest} 使用。
     *
     * @param row 当前数据行
     * @return 申请键
     */
    private String applicationKey(DashboardQueryRepository.ApplicationRow row) {
        String project = row.projectCode() == null ? "" : row.projectCode();
        if (hasText(row.requestId())) {
            return project + "|REQ:" + row.requestId().trim();
        }
        if (hasText(row.traceId())) {
            return project + "|TRACE:" + row.traceId().trim();
        }
        return project + "|ID:" + row.id();
    }

    /**
     * 比较两条记录以选择时间较新的结果。供 {@code latest} 使用。
     *
     * @param candidate 待核对的候选项
     * @param current 当前生效的值
     * @return 满足条件时返回 true，否则返回 false
     */
    private boolean newer(DashboardQueryRepository.ApplicationRow candidate,
                          DashboardQueryRepository.ApplicationRow current) {
        if (candidate.createTime() == null) return false;
        if (current.createTime() == null) return true;
        int time = candidate.createTime().compareTo(current.createTime());
        return time > 0 || (time == 0 && candidate.id() > current.id());
    }

    /**
     * 按时间周期拆分进件数据。供 {@code analyze} 使用。
     *
     * @param counts 计数
     * @param valid 有效
     * @param excluded 不参加本次处理的项
     * @return 分布
     */
    private DashboardResponses.Distribution periods(Map<Long, Long> counts,
                                                     long valid,
                                                     long excluded) {
        List<Map.Entry<Long, Long>> ordered = new ArrayList<>(counts.entrySet());
        ordered.sort(Map.Entry.<Long, Long>comparingByValue().reversed()
                .thenComparing(Map.Entry.comparingByKey()));
        List<DashboardResponses.DistributionItem> items = new ArrayList<>();
        long other = 0L;
        for (int index = 0; index < ordered.size(); index++) {
            Map.Entry<Long, Long> entry = ordered.get(index);
            if (index < 7) {
                String value = String.valueOf(entry.getKey());
                items.add(new DashboardResponses.DistributionItem(value,
                        value + "期", entry.getValue(),
                        rate(entry.getValue(), valid)));
            } else {
                other += entry.getValue();
            }
        }
        if (other > 0L) {
            items.add(new DashboardResponses.DistributionItem("OTHER", "其他",
                    other, rate(other, valid)));
        }
        return new DashboardResponses.Distribution(items, valid, excluded);
    }

    /**
     * 汇总进件涉及的金额字段。供 {@code analyze} 使用。
     *
     * @param counts 计数
     * @param valid 有效
     * @param excluded 不参加本次处理的项
     * @return 分布
     */
    private DashboardResponses.Distribution amounts(long[] counts,
                                                     long valid,
                                                     long excluded) {
        List<DashboardResponses.DistributionItem> items = new ArrayList<>();
        for (int index = 0; index < AMOUNT_BUCKETS.size(); index++) {
            AmountBucket bucket = AMOUNT_BUCKETS.get(index);
            items.add(new DashboardResponses.DistributionItem(bucket.key,
                    bucket.label, counts[index], rate(counts[index], valid)));
        }
        return new DashboardResponses.Distribution(items, valid, excluded);
    }

    /**
     * 根据有效经纬度计算地理分布。供 {@code analyze} 使用。
     *
     * @param grids 网格
     * @param valid 有效
     * @param excluded 不参加本次处理的项
     * @return 地理分布
     */
    private DashboardResponses.GeoDistribution geo(Map<GridKey, GridStats> grids,
                                                    long valid,
                                                    Map<String, Long> excluded) {
        List<DashboardResponses.GeoPoint> points = grids.entrySet().stream()
                .map(entry -> new DashboardResponses.GeoPoint(
                        entry.getKey().longitude.doubleValue(),
                        entry.getKey().latitude.doubleValue(), entry.getValue().count,
                        entry.getValue().passCount, entry.getValue().reviewCount,
                        entry.getValue().rejectCount))
                .sorted(Comparator.comparingLong(
                        DashboardResponses.GeoPoint::count).reversed()
                        .thenComparingDouble(
                                DashboardResponses.GeoPoint::longitude)
                        .thenComparingDouble(
                                DashboardResponses.GeoPoint::latitude))
                .toList();
        long excludedCount = excluded.values().stream()
                .mapToLong(Long::longValue).sum();
        return new DashboardResponses.GeoDistribution(points, valid,
                excludedCount, excluded);
    }

    /**
     * 收集指标字段无法正确映射的原因。供 {@code analyze} 使用。
     *
     * @param mappings 映射关系
     * @return 映射问题列表
     */
    private List<DashboardResponses.MappingIssue> mappingIssues(
            DashboardMapping.ResolvedMappings mappings) {
        if (mappings == null) return List.of();
        return mappings.values().values().stream()
                .filter(value -> !value.valid())
                .map(value -> new DashboardResponses.MappingIssue(
                        value.metricField(), value.errorMessage()))
                .toList();
    }

    /**
     * 按已配置的结果值对决策分类。供 {@code analyze} 使用。
     *
     * @param row 当前数据行
     * @param mapping 映射
     * @return 判定结果
     * @throws IllegalArgumentException 决策取值组间重叠
     */
    private Decision classify(DashboardQueryRepository.ApplicationRow row, DashboardMapping.ResolvedMapping mapping) {
        var values = mapping.decisionValues();
        var expressions = mapping.decisionExpressions();
        if (expressions == null || !expressions.dynamic()) return classify(row.decision(), values);
        var context = row.decisionContext() == null ? null : com.alibaba.fastjson.JSON.parseObject(row.decisionContext());
        var evaluated = expressions.values(context == null ? Map.of() : context, false);
        var pass = values.passOperands().isEmpty() ? values.pass() : evaluated.get(0);
        var review = values.reviewOperands().isEmpty() ? values.review() : evaluated.get(1);
        var reject = values.rejectOperands().isEmpty() ? values.reject() : evaluated.get(2);
        if (!java.util.Collections.disjoint(pass, review) || !java.util.Collections.disjoint(pass, reject)
                || !java.util.Collections.disjoint(review, reject)) throw new IllegalArgumentException("决策取值组间重叠");
        return classify(row.decision(), new DashboardMapping.DecisionValues(pass, review, reject));
    }

    /**
     * 按已配置的结果值对决策分类。供 {@code analyze} 使用。
     *
     * @param value 待处理的原值
     * @param decisions 决策
     * @return 判定结果
     */
    private Decision classify(String value,
                              DashboardMapping.DecisionValues decisions) {
        if (!hasText(value) || decisions == null) return Decision.UNKNOWN;
        String normalized = DashboardMapping.normalizeDecisionValue(value);
        if (decisions.pass().contains(normalized)) return Decision.PASS;
        if (decisions.review().contains(normalized)) return Decision.REVIEW;
        if (decisions.reject().contains(normalized)) return Decision.REJECT;
        return Decision.UNKNOWN;
    }

    /**
     * 读取非负整数形式的指标值。供 {@code analyze} 使用。
     *
     * @param value 待处理的原值
     * @return 非负整数形式的指标值，无可用值时返回 null
     */
    private Long nonNegativeInteger(String value) {
        BigDecimal decimal = decimal(value);
        if (decimal == null || decimal.signum() < 0) return null;
        try {
            return decimal.stripTrailingZeros().longValueExact();
        } catch (ArithmeticException ignored) {
            return null;
        }
    }

    /**
     * 读取非负金额或比率。供 {@code analyze} 使用。
     *
     * @param value 待处理的原值
     * @return 非负金额或比率
     */
    private BigDecimal nonNegativeDecimal(String value) {
        BigDecimal decimal = decimal(value);
        return decimal == null || decimal.signum() < 0 ? null : decimal;
    }

    /**
     * 解析统计需要的精确小数。供 {@code coordinate} 使用。
     *
     * @param value 转换前的原始值
     * @return 统计需要的精确小数，无可用值时返回 null
     */
    private BigDecimal decimal(String value) {
        if (!hasText(value)) return null;
        try {
            return new BigDecimal(value.trim());
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    /**
     * 确定当前金额落入的统计区间。供 {@code analyze} 使用。
     *
     * @param value 精确小数
     * @return 当前金额落入的统计区间
     */
    private int amountBucket(BigDecimal value) {
        for (int index = 0; index < AMOUNT_BUCKETS.size(); index++) {
            AmountBucket bucket = AMOUNT_BUCKETS.get(index);
            if (bucket.upper == null || value.compareTo(bucket.upper) < 0) {
                return index;
            }
        }
        return AMOUNT_BUCKETS.size() - 1;
    }

    /**
     * 转换并检查地理坐标。供 {@code analyze} 使用。
     *
     * @param longitude 经度
     * @param latitude 纬度
     * @return 坐标
     */
    private Coordinate coordinate(String longitude, String latitude) {
        if (!hasText(longitude) || !hasText(latitude)) {
            return Coordinate.excluded("EMPTY");
        }
        BigDecimal lng = decimal(longitude);
        BigDecimal lat = decimal(latitude);
        if (lng == null || lat == null) {
            return Coordinate.excluded("INVALID_NUMBER");
        }
        if (lng.compareTo(new BigDecimal("-180")) < 0
                || lng.compareTo(new BigDecimal("180")) > 0
                || lat.compareTo(new BigDecimal("-90")) < 0
                || lat.compareTo(new BigDecimal("90")) > 0) {
            return Coordinate.excluded("OUT_OF_RANGE");
        }
        return new Coordinate(lng.setScale(2, RoundingMode.HALF_UP),
                lat.setScale(2, RoundingMode.HALF_UP), null);
    }

    /**
     * 按分子与分母计算比率。供 {@code amounts} 使用。
     *
     * @param numerator 分子
     * @param denominator 分母
     * @return 按统计口径计算的比率
     */
    private double rate(long numerator, long denominator) {
        return denominator == 0L ? 0D : (double) numerator / denominator;
    }

    /**
     * 判断当前字段是否有非空文本。
     *
     * @param value 待检查的文本，可为 null
     * @return 文本非空且含有非空白字符时返回true
     */
    private boolean hasText(String value) {
        return value != null && !value.trim().isEmpty();
    }

    /** 进件统计使用的判定结果枚举。 */
    private enum Decision {
        PASS,
        REVIEW,
        REJECT,
        UNKNOWN
    }

    /**
     * 封装进件统计使用的金额区间。
     *
     * @param key 查找或写入时使用的键
     * @param label 对外展示的标签
     * @param lower 区间下界
     * @param upper 上限
     */
    private record AmountBucket(String key,
                                String label,
                                BigDecimal lower,
                                BigDecimal upper) {
    }

    /**
     * 封装进件统计使用的坐标。
     *
     * @param longitude 经度
     * @param latitude 纬度
     * @param reason 本次处理的原因
     */
    private record Coordinate(BigDecimal longitude,
                              BigDecimal latitude,
                              String reason) {
        /**
         * 判断本条数据是否应从指标中排除。
         *
         * @param reason 本次处理的原因
         * @return 坐标
         */
        private static Coordinate excluded(String reason) {
            return new Coordinate(null, null, reason);
        }
    }

    /**
     * 封装进件统计使用的网格键。
     *
     * @param longitude 经度
     * @param latitude 纬度
     */
    private record GridKey(BigDecimal longitude,
                           BigDecimal latitude)
            implements Comparable<GridKey> {
        /**
         * 按分组键排序以便稳定展示。
         *
         * @param other 另一方
         * @return 用于分组排序的比较值
         */
        @Override
        public int compareTo(GridKey other) {
            int longitudeOrder = longitude.compareTo(other.longitude);
            return longitudeOrder != 0 ? longitudeOrder
                    : latitude.compareTo(other.latitude);
        }
    }

    /** 进件统计使用的网格统计。 */
    private static final class GridStats {
        private long count;
        private long passCount;
        private long reviewCount;
        private long rejectCount;

        /**
         * 将当前进件计入所属统计分组。
         *
         * @param decision 决策
         */
        private void add(Decision decision) {
            count++;
            if (decision == Decision.PASS) passCount++;
            if (decision == Decision.REVIEW) reviewCount++;
            if (decision == Decision.REJECT) rejectCount++;
        }
    }
}
