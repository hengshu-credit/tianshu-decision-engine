package com.hengshucredit.rule.server.dashboard;

import com.hengshucredit.rule.model.enums.GovernanceRequestStatus;
import com.hengshucredit.rule.server.service.RuleExecutionLogService;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** 汇总规则与配置治理信息，供看板展示审批和资源状态。 */
@Service
public class DashboardGovernanceService {

    private final DashboardQueryRepository repository;
    private final RuleExecutionLogService executionLogService;

    /**
     * 初始化治理统计所需的协作组件。
     *
     * @param repository 看板查询数据仓库
     * @param executionLogService 规则执行日志业务服务
     */
    public DashboardGovernanceService(
            DashboardQueryRepository repository,
            RuleExecutionLogService executionLogService) {
        this.repository = repository;
        this.executionLogService = executionLogService;
    }

    /**
     * 汇总审批、资源状态及规则集运行信息。
     *
     * @param criteria 查询范围和过滤条件
     * @param access 访问
     * @return 当前可见的治理与规则集统计
     */
    public DashboardResponses.Governance analyze(
            DashboardCriteria criteria,
            DashboardAccessContext access) {
        DashboardResponses.RuleSetHitSection hits =
                DashboardResponses.RuleSetHitSection.hidden();
        DashboardResponses.ApprovalSection approvals =
                DashboardResponses.ApprovalSection.hidden();
        if (access.can("rule:view")) {
            Map<String, Object> stats = executionLogService.ruleSetStats(
                    criteria.projectCode(), null, null, criteria.startTime(),
                    criteria.endTime());
            hits = new DashboardResponses.RuleSetHitSection(true,
                    ruleSetHits(stats, criteria), stats.get("coverage") instanceof Map<?, ?> coverage ? coverage : Map.of());
        }
        if (access.can("approval:view")) {
            approvals = approvals(repository.approvalCounts(criteria));
        }
        return new DashboardResponses.Governance(
                DashboardResponses.Metadata.from(criteria), hits, approvals);
    }

    /**
     * 计算规则集中各规则的命中统计。供 {@code analyze} 使用。
     *
     * @param stats 统计
     * @param criteria 查询范围和过滤条件
     * @return 规则集命中列表
     */
    private List<DashboardResponses.RuleSetHit> ruleSetHits(
            Map<String, Object> stats,
            DashboardCriteria criteria) {
        Object value = stats == null ? null : stats.get("ruleSets");
        if (!(value instanceof List<?> rows)) return List.of();
        List<DashboardResponses.RuleSetHit> result = new ArrayList<>();
        for (Object row : rows) {
            if (!(row instanceof Map<?, ?> item)) continue;
            result.add(new DashboardResponses.RuleSetHit(
                    text(item.get("ruleCode")), text(item.get("ruleName")),
                    longValue(item.get("evaluationCount")),
                    longValue(item.get("hitCount")),
                    doubleValue(item.get("hitRate"))));
        }
        return result.stream()
                .filter(item -> matches(item, criteria))
                .sorted(
                        Comparator.comparingLong(
                                DashboardResponses.RuleSetHit::hitCount)
                                .reversed()
                                .thenComparing(Comparator.comparingLong(
                                        DashboardResponses.RuleSetHit::applicationCount)
                                        .reversed())
                                .thenComparing(item -> item.ruleCode() == null
                                        ? "" : item.ruleCode()))
                .limit(10)
                .toList();
    }

    /**
     * 判断当前记录是否匹配所选范围。供 {@code ruleSetHits} 使用。
     *
     * @param item 当前处理的条目
     * @param criteria 查询范围和过滤条件
     * @return 当前记录是否匹配所选范围
     */
    private boolean matches(DashboardResponses.RuleSetHit item,
                            DashboardCriteria criteria) {
        return contains(item.ruleCode(), criteria.ruleCode())
                && contains(item.ruleName(), criteria.ruleName());
    }

    /**
     * 检查集合中是否包含目标项。供 {@code matches} 使用。
     *
     * @param value 待处理的原值
     * @param filter 筛选条件
     * @return 集合中是否包含目标项
     */
    private boolean contains(String value, String filter) {
        if (filter == null) return true;
        return value != null && value.toLowerCase(Locale.ROOT)
                .contains(filter.toLowerCase(Locale.ROOT));
    }

    /**
     * 查询审批数量和状态分布。供 {@code analyze} 使用。
     *
     * @param rows 分类数量集合
     * @return 审批分段
     */
    private DashboardResponses.ApprovalSection approvals(
            List<DashboardQueryRepository.CategoryCount> rows) {
        Map<String, Long> counts = new LinkedHashMap<>();
        if (rows != null) {
            for (DashboardQueryRepository.CategoryCount row : rows) {
                counts.put(row.key(), row.count());
            }
        }
        long total = counts.values().stream().mapToLong(Long::longValue).sum();
        List<DashboardResponses.DistributionItem> items = new ArrayList<>();
        for (GovernanceRequestStatus status : GovernanceRequestStatus.values()) {
            long count = counts.getOrDefault(status.name(), 0L);
            items.add(new DashboardResponses.DistributionItem(status.name(),
                    status.name(), count, total == 0L
                    ? 0D : (double) count / total));
        }
        return new DashboardResponses.ApprovalSection(true, total, items);
    }

    /**
     * 读取展示用的文本值。供 {@code ruleSetHits} 使用。
     *
     * @param value 待检查或整理的文本，可为空
     * @return 展示用的文本值
     */
    private String text(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    /**
     * 读取统计使用的整数值。供 {@code ruleSetHits} 使用。
     *
     * @param value 转换前的原始值
     * @return 统计使用的整数值
     */
    private long longValue(Object value) {
        return value instanceof Number number ? number.longValue() : 0L;
    }

    /**
     * 读取统计使用的浮点值。供 {@code ruleSetHits} 使用。
     *
     * @param value 待处理的原值
     * @return 统计使用的浮点值
     */
    private double doubleValue(Object value) {
        return value instanceof Number number ? number.doubleValue() : 0D;
    }
}
