package com.hengshucredit.rule.supplier;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 合成征信报告演示模型。缺失特征保留为空，不能解释成正常信用。 */
final class CreditModel {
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

    static Weights current() {
        return WEIGHTS;
    }

    private CreditModel() {}

    private static Weights load() {
        try (var input = CreditModel.class.getResourceAsStream("/pboc-model-v1.json")) {
            if (input == null) throw new IllegalStateException("Missing credit model");
            return new ObjectMapper().readValue(input, Weights.class);
        } catch (IOException invalid) {
            throw new IllegalStateException("Invalid credit model", invalid);
        }
    }

    record Scenario(
            boolean found,
            boolean billable,
            boolean deliveryFailed,
            boolean scoreFailed,
            Map<String, Object> report) {}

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

    record Result(Integer score, List<String> missingFields) {}

    static Result score(Map<String, Object> report) {
        return score(WEIGHTS, report);
    }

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

    private static long feature(Map<String, Object> values, String key) {
        Object v = values.get(key);
        if ("badDebt".equals(key) && v instanceof Boolean b) return b ? 1 : 0;
        if (!(v instanceof Integer || v instanceof Long) || ((Number) v).longValue() < 0)
            throw new IllegalArgumentException("INVALID_REPORT_FEATURE");
        return ((Number) v).longValue();
    }
}
