package com.hengshucredit.rule.supplier;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 合成征信报告演示模型。缺失特征保留为空，不能解释成正常信用。 */
final class CreditModel {
    /**
     * 一次模拟征信评分的参数快照，受理申请时随订单冻结，后续评分沿用同一版本。
     *
     * @param version 模型版本标识
     * @param baseScore 扣分前的基础分
     * @param minimum 最低允许分数
     * @param maximum 最高允许分数
     * @param daysCap 计入扣分的最大逾期天数
     * @param daysPenalty 每个逾期日扣分
     * @param accountsCap 计入扣分的最高逾期账户数
     * @param accountsPenalty 每个逾期账户扣分
     * @param badDebtPenalty 出现坏账时的额外扣分
     */
    record Weights(
            String version,
            int baseScore,
            int minimum,
            int maximum,
            int daysCap,
            int daysPenalty,
            int accountsCap,
            int accountsPenalty,
            int badDebtPenalty) {}

    private static final Weights WEIGHTS = load();
    static final String VERSION = WEIGHTS.version();

    /**
     * 新受理申请冻结当前评分参数时读取。
     *
     * @return 随服务加载的评分权重
     */
    static Weights current() {
        return WEIGHTS;
    }

    /**
     * 限制实例化，模拟征信场景和评分参数统一从静态入口读取。
     */
    private CreditModel() {}

    /**
     * 从服务内置 JSON 加载 V1 评分权重，缺失或不可解析时中止初始化。
     *
     * @return 供模拟评分使用的权重配置
     */
    private static Weights load() {
        try (var input = CreditModel.class.getResourceAsStream("/pboc-model-v1.json")) {
            if (input == null) throw new IllegalStateException("Missing credit model");
            return new ObjectMapper().readValue(input, Weights.class);
        } catch (IOException invalid) {
            throw new IllegalStateException("Invalid credit model", invalid);
        }
    }

    /**
     * 根据演示请求号选择的查询、计费和交付结果，供模拟供应商复现不同业务分支。
     *
     * @param found 是否命中征信报告
     * @param billable 本次查询是否计费
     * @param deliveryFailed 是否模拟报告交付失败
     * @param scoreFailed 是否模拟评分服务失败
     * @param report 合成报告字段，未命中时为空
     */
    record Scenario(
            boolean found,
            boolean billable,
            boolean deliveryFailed,
            boolean scoreFailed,
            Map<String, Object> report) {}

    /**
     * 根据演示请求标记选择报告命中、收费、交付失败及特征缺失等模拟场景。
     *
     * @param key 带场景标记的业务请求号
     * @return 本申请的模拟报告及后续处理标志
     */
    static Scenario scenario(String key) {
        boolean deliveryFailed = key.contains("DEMO-PBOC-BILLED-FAIL");
        boolean found = !key.contains("DEMO-PBOC-NO-HIT") && !key.contains("DEMO-PBOC-MISS");
        boolean billable =
                !key.contains("DEMO-PBOC-FREE") && !key.contains("DEMO-PBOC-NO-HIT-FREE");
        Map<String, Object> report = new LinkedHashMap<>();
        boolean bad = key.contains("DEMO-PBOC-REJECT") || key.contains("DEMO-PBOC-EDGE");
        boolean late = bad || key.contains("DEMO-PBOC-LATE");
        report.put("maxOverdueDays", late ? 5 : 0);
        report.put("overdueAccountCount", bad ? 2 : late ? 1 : 0);
        report.put("badDebt", key.contains("DEMO-PBOC-NULL") ? null : Integer.valueOf(bad ? 1 : 0));
        return new Scenario(
                found,
                billable,
                deliveryFailed,
                key.contains("DEMO-PBOC-SCORE-FAIL"),
                found ? report : null);
    }

    /**
     * 模拟评分结果，缺少必要特征时保留缺失清单供调用方判断。
     *
     * @param score 计算所得分数，特征不完整时为 null
     * @param missingFields 本次无法取得的特征名
     */
    record Result(Integer score, List<String> missingFields) {}

    /**
     * 按当前默认权重为模拟报告计算分数。
     *
     * @param report 已确认的征信报告字段
     * @return 受上下界约束的分数或缺失字段清单
     */
    static Result score(Map<String, Object> report) {
        return score(WEIGHTS, report);
    }

    /**
     * 用申请受理时冻结的权重计算逾期和坏账扣分，必要特征缺失时保留缺失清单。
     *
     * @param weights 基准分、扣分权重、特征上限和分值范围
     * @param report 已确认的征信报告字段
     * @return 本次模拟评分及缺失字段
     */
    static Result score(Weights weights, Map<String, Object> report) {
        List<String> missing = new ArrayList<>();
        for (String k : List.of("maxOverdueDays", "overdueAccountCount", "badDebt"))
            if (report.get(k) == null) missing.add(k);
        if (!missing.isEmpty()) return new Result(null, List.copyOf(missing));
        long days = feature(report, "maxOverdueDays"),
                accounts = feature(report, "overdueAccountCount"),
                bad = feature(report, "badDebt");
        if (bad > 1) throw new IllegalArgumentException("INVALID_BAD_DEBT");
        long score =
                weights.baseScore()
                        - weights.daysPenalty() * Math.min(days, weights.daysCap())
                        - weights.accountsPenalty() * Math.min(accounts, weights.accountsCap())
                        - weights.badDebtPenalty() * bad;
        return new Result(
                (int) Math.max(weights.minimum(), Math.min(weights.maximum(), score)), List.of());
    }

    /**
     * 读取整数型非负报告特征，坏账标记兼容布尔值。
     *
     * @param values 报告字段映射
     * @param key 目标特征名
     * @return 用于评分的特征值
     */
    private static long feature(Map<String, Object> values, String key) {
        Object v = values.get(key);
        if ("badDebt".equals(key) && v instanceof Boolean b) return b ? 1 : 0;
        if (!(v instanceof Integer || v instanceof Long) || ((Number) v).longValue() < 0)
            throw new IllegalArgumentException("INVALID_REPORT_FEATURE");
        return ((Number) v).longValue();
    }
}
