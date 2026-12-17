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

    public BillingBindings(JdbcTemplate jdbc, BillingProducts products, BillingContracts contracts) {
        this.jdbc = jdbc;
        this.products = products;
        this.contracts = contracts;
    }

    public void validatePlan(long planId, JSONObject plan) {
        if (!dependsOnFields(plan)) return;
        var bindings = jdbc.query("""
                SELECT config_json FROM rule_billing_policy WHERE kind='POLICY'
                    AND CAST(JSON_UNQUOTE(JSON_EXTRACT(config_json,'$.planId')) AS UNSIGNED)=?
                """, (rs,n) -> JSON.parseObject(rs.getString(1)), planId);
        Map<BillingProducts.Target,BillingProducts.Fields> cache = new HashMap<>();
        for (var binding : bindings) validate(binding, plan, cache);
    }

    public void validatePolicy(JSONObject rule, JSONObject plan) {
        if (rule.get("people") != null || dependsOnFields(plan)) validate(rule, plan, new HashMap<>());
    }

    private boolean dependsOnFields(JSONObject plan) {
        if (plan == null) return false;
        String hit = plan.getString("hitKey");
        return "people".equals(plan.getString("first")) || "api".equals(plan.getString("standard"))
                || hit != null && !hit.isBlank();
    }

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
