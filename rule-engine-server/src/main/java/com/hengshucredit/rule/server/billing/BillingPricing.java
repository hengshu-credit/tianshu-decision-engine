package com.hengshucredit.rule.server.billing;

import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.hengshucredit.rule.model.PlatformCode;
import com.hengshucredit.rule.model.PlatformException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 试算、受理和结算共用的定点计价。只使用受理时冻结的合同、服务日期、查询序号及主体序号。 */
final class BillingPricing {
    private BillingPricing() {}

    record Outcome(boolean success, boolean hit, boolean apiCharged) {
        Outcome {
            hit &= success;
            apiCharged &= success;
        }
        static Outcome of(JSONObject plan, boolean success, Map<String, Object> outputs) {
            Map<String, Object> result = outputs == null ? Map.of() : outputs;
            String hitKey = plan.getString("hitKey");
            boolean hit = hitKey == null || hitKey.isBlank()
                    ? result.values().stream().anyMatch(Outcome::present) : flag(result.get(hitKey));
            String apiKey = plan.getString("apiKey");
            return new Outcome(success, hit, apiKey != null && !apiKey.isBlank() && flag(result.get(apiKey)));
        }
        private static boolean present(Object value) {
            if (value instanceof Map<?, ?> map) return !map.isEmpty();
            if (value instanceof java.util.Collection<?> items) return !items.isEmpty();
            return value != null && !value.toString().isBlank();
        }
        private static boolean flag(Object value) {
            if (value instanceof Number number)
                return Double.isFinite(number.doubleValue()) && BigDecimal.ONE.compareTo(new BigDecimal(number.toString())) == 0;
            return Boolean.TRUE.equals(value) || "true".equalsIgnoreCase(String.valueOf(value))
                    || "Y".equalsIgnoreCase(String.valueOf(value)) || "1".equals(String.valueOf(value));
        }
    }

    record Price(BigDecimal unit, BigDecimal maximum, BigDecimal fee, String reason, String status,
                 Map<String, Object> details) {}

    static boolean inWindow(JSONArray period, LocalDate date) {
        return period != null && period.size() == 2
                && !date.isBefore(LocalDate.parse(period.getString(0)))
                && !date.isAfter(LocalDate.parse(period.getString(1)));
    }

    static Price price(JSONObject snapshot, long paid, long hits, Outcome result) {
        JSONObject plan = snapshot.getJSONObject("plan");
        JSONObject policy = snapshot.getJSONObject("policy");
        LocalDate day = LocalDate.parse(snapshot.getString("date"));
        String mode = policy.getIntValue("scope") < 3 && policy.getString("priceMode") != null
                ? policy.getString("priceMode") : "list";
        boolean custom = "custom".equals(mode);
        String method = custom ? "fixed" : plan.getString("method");
        boolean byPaid = "tiered".equals(method) && "paid".equals(plan.getString("basis"));
        long index = byPaid ? paid + 1 : snapshot.getLongValue("callNo");
        JSONArray tiers = plan.getJSONArray("tiers");
        JSONArray stages = plan.getJSONArray("stages");
        int size = switch (method) {
            case "fixed" -> 1;
            case "tiered" -> tiers.size();
            case "period" -> 1 + stages.size();
            default -> throw invalid();
        };
        List<Map<String, Object>> rates = new ArrayList<>();
        int tier = 0;
        BigDecimal base = null;
        BigDecimal maximum = BigDecimal.ZERO;
        for (int i = 0; i < size; i++) {
            boolean stage = i > 0 && "period".equals(method);
            JSONObject row = stage ? stages.getJSONObject(i - 1) : tiers.getJSONObject(i);
            BigDecimal amount = custom ? policy.getBigDecimal("contractPrice") : row.getBigDecimal("price");
            if ("percent".equals(mode)) amount = amount.multiply(policy.getBigDecimal("percent")).movePointLeft(2);
            amount = amount.setScale(6, RoundingMode.HALF_UP);
            if (amount.signum() <= 0) throw invalid();
            var rate = new JSONObject();
            rate.put("unit", amount);
            if (stage) rate.put("dates", new ArrayList<>(row.getJSONArray("dates")));
            Long end = "tiered".equals(method) ? row.getLong("end") : null;
            rate.put("end", end);
            rates.add(rate);
            if (end != null && index > end) continue;
            if (base == null || stage && inWindow(row.getJSONArray("dates"), day)) {
                base = amount;
                tier = i;
            }
            maximum = maximum.max(amount);
        }
        if (base == null) throw invalid();
        if (!byPaid) maximum = base;
        BigDecimal unit = base;
        String deal = "";
        if (plan.getBooleanValue("timed") && inWindow(plan.getJSONArray("discountDates"), day)) {
            BigDecimal timed = plan.getBigDecimal("timedPrice");
            maximum = maximum.min(timed);
            if (timed.compareTo(unit) < 0) {
                unit = timed;
                deal = "限时折扣";
            }
        }
        String first = plan.getString("first");
        long rank = 0;
        String progress = "";
        if ("calls".equals(first)) {
            rank = snapshot.getLongValue("callNo");
            progress = "第 " + rank + " 笔查询";
        } else if ("people".equals(first)) {
            rank = snapshot.getLongValue("personNo");
            progress = "第 " + rank + " 人";
        } else if ("hits".equals(first)) {
            rank = result.hit() ? hits + 1 : 0;
            progress = result.hit() ? "第 " + rank + " 笔查得" : "未查得，不占查得名额";
        }
        if (rank > 0 && rank <= plan.getLongValue("limit")) {
            BigDecimal discount = plan.getBigDecimal("firstPrice");
            // 受理时尚不确定哪些在途请求将查得，不能提前以查得优惠缩小冻结额。
            if (!"hits".equals(first)) maximum = maximum.min(discount);
            if (discount.compareTo(unit) < 0) {
                unit = discount;
                deal = "people".equals(first) ? "前 N 人" : "calls".equals(first) ? "前 N 笔查询" : "前 N 笔查得";
            }
        }
        if (maximum.signum() < 0 || unit.signum() < 0) throw invalid();
        String standard = plan.getString("standard");
        boolean eligible = switch (standard) {
            case "query" -> true;
            case "hit" -> result.hit();
            case "api" -> result.apiCharged();
            default -> throw invalid();
        };
        String reason = switch (method) {
            case "period" -> tier == 0 ? "阶段外基础价" : "第 " + tier + " 阶段";
            case "tiered" -> (byPaid ? "计费笔数" : "查询笔数") + " · 第 " + (tier + 1) + " 档";
            default -> "query".equals(standard) ? "查询计费" : "hit".equals(standard) ? "查得计费" : "符合接口计费条件";
        };
        if (!deal.isEmpty()) reason = deal + (unit.signum() == 0 ? " · 全免" : " · 折扣价");
        if (!eligible) reason = "api".equals(standard) ? "未满足接口计费条件"
                : result.success() ? "未查得，不计费" : "请求失败，未查得";
        String status = !eligible ? "UNBILLED" : unit.signum() == 0 ? "FREE"
                : snapshot.getBooleanValue("prepaid") ? "CHARGED" : "DUE";
        String pricing = custom ? "专属价 " + policy.getString("contractPrice")
                : "percent".equals(mode) ? "按原价 " + policy.getString("percent") + "%" : "方案原价";
        return new Price(unit, maximum, eligible ? unit : BigDecimal.ZERO, reason, status,
                Map.of("index", index, "tier", tier, "base", base, "deal", deal, "progress", progress,
                        "priceMode", mode, "method", method, "rates", rates, "pricing", pricing));
    }

    static PlatformException invalid() {
        return new PlatformException(PlatformCode.SERVICE_UNAVAILABLE, "计价方案或策略无效，请检查已审批的配置");
    }
}
