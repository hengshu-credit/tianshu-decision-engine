package com.hengshucredit.rule.server.billing;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.hengshucredit.rule.model.PlatformException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 审批中校验方案的字段依赖和专款对应的付款合同。 */
@Component
public class BillingBindings {
    private final JdbcTemplate jdbc;
    private final BillingProducts products;
    private final BillingContracts contracts;

    /**
     * 初始化计费方案绑定所需的协作组件。
     *
     * @param jdbc 在指定数据源上执行SQL的模板
     * @param products 产品
     * @param contracts 契约
     */
    public BillingBindings(JdbcTemplate jdbc, BillingProducts products, BillingContracts contracts) {
        this.jdbc = jdbc;
        this.products = products;
        this.contracts = contracts;
    }

    /**
     * 检查计价方案关联的字段与付款约定。
     *
     * @param planId 方案主键
     * @param plan 本次采用的处理方案
     */
    public void validatePlan(long planId, JSONObject plan) {
        boolean checkFields = dependsOnFields(plan);
        var bindings = jdbc.query("""
                SELECT config_json FROM rule_billing_policy WHERE kind='POLICY'
                    AND CAST(JSON_UNQUOTE(JSON_EXTRACT(config_json,'$.planId')) AS UNSIGNED)=?
                """, (rs,n) -> JSON.parseObject(rs.getString(1)), planId);
        Map<BillingProducts.Target,BillingProducts.Fields> cache = new HashMap<>();
        for (var binding : bindings) {
            validateDiscountedPrices(binding, plan);
            if (checkFields) validate(binding, plan, cache);
        }
    }

    /**
     * 校验调用策略及其引用。
     *
     * @param rule 当前规则配置
     * @param plan 本次采用的处理方案
     */
    public void validatePolicy(JSONObject rule, JSONObject plan) {
        validateDiscountedPrices(rule, plan);
        if (rule.get("people") != null || dependsOnFields(plan)) validate(rule, plan, new HashMap<>());
    }

    /** 新绑定和已绑定方案改价都要复核各档基础单价，限时和前 N 笔优惠仍可全免。 */
    private static void validateDiscountedPrices(JSONObject rule, JSONObject plan) {
        if (plan == null || rule.getIntValue("scope") >= 3 || !"percent".equals(rule.getString("priceMode"))) return;
        var percent = rule.getBigDecimal("percent");
        for (String key : List.of("tiers", "stages")) {
            if ("stages".equals(key) && !"period".equals(plan.getString("method"))) continue;
            var rows = plan.getJSONArray(key);
            for (int i = 0; i < rows.size(); i++) {
                if (BillingPricing.contractPrice(rows.getJSONObject(i).getBigDecimal("price"), percent).signum() <= 0) {
                    throw new IllegalArgumentException("折后基础单价不足 0.000001 元，请调整方案单价或折后支付比例");
                }
            }
        }
    }

    /**
     * 判断方案是否依赖产品字段。供 {@code validatePlan} 使用。
     *
     * @param plan 本次采用的处理方案
     * @return 方案是否依赖产品字段
     */
    private boolean dependsOnFields(JSONObject plan) {
        if (plan == null) return false;
        String hit = plan.getString("hitKey");
        return "people".equals(plan.getString("first")) || "api".equals(plan.getString("standard"))
                || hit != null && !hit.isBlank();
    }

    /**
     * 在送审时检查业务规则与产品字段是否兼容。供 {@code validatePlan} 使用。
     *
     * @param rule 当前规则配置
     * @param plan 本次采用的处理方案
     * @param cache 缓存实例
     */
    private void validate(JSONObject rule, JSONObject plan, Map<BillingProducts.Target,BillingProducts.Fields> cache) {
        long project = rule.getLongValue("projectId");
        var targets = rule.get("apiId") == null
                ? products.targets(project, rule.getLong("authId"), rule.getIntValue("scope") == 2)
                : List.of(new BillingProducts.Target(project, rule.getString("productType"), rule.getLongValue("apiId")));
        if (targets.isEmpty()) throw new IllegalArgumentException("当前范围没有可校验计费字段的已发布产品");
        for (var target : targets) {
            var fields = cache.computeIfAbsent(target, item -> products.resolve(item.type(), item.id()));
            try {
                BillingProducts.requireCompatible(fields, plan, List.of(rule));
            } catch (PlatformException mismatch) {
                throw new IllegalArgumentException(mismatch.getDetail(), mismatch);
            }
        }
    }

    /**
     * 判断所选计价约定能否使用预付资金。
     *
     * @param auth 调用身份或鉴权配置
     * @param project 当前项目记录
     * @param plan 本次采用的处理方案
     * @return 满足条件时返回 true，否则返回 false
     */
    public boolean supportsPrepayment(long auth, long project, long plan) {
        var caller = ProductAccess.credential(jdbc,auth);
        for (var item : products.targets(project, auth, true)) {
            var target = new BillingContracts.Target(auth, item.project(), item.type(), item.id(),
                    "RULE".equals(item.type()) ? "SYNC" : "EXPERIMENT");
            var match = contracts.match(target, false);
            var binding = match.winner();
            if (binding == null || binding.getLongValue("planId") != plan) continue;
            if (match.payment() != null && "postpaid".equals(match.payment().getString("settlement"))) continue;
            if (target.granted(match.account()) && ProductAccess.unavailable(jdbc,caller,item.project(),item.type(),
                    item.id(),target.channel()) == null) return true;
            if ("RULE".equals(item.type()) && new BillingContracts.Target(auth, item.project(), item.type(), item.id(), "OPEN")
                    .granted(match.account()) && ProductAccess.unavailable(jdbc,caller,item.project(),item.type(),item.id(),"OPEN") == null)
                return true;
        }
        return false;
    }
}
