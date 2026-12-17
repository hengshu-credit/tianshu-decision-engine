package com.hengshucredit.rule.server.billing;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.List;

@Component
final class BillingContracts {
    private final JdbcTemplate jdbc;
    private static final String[] SCOPE = {"账户接口", "账户项目", "账户默认", "接口标准", "项目标准"};

    BillingContracts(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    record Target(Long auth, long project, String type, long id, String channel) {
        String pool() { return "A/" + auth + "/" + project + "/" + type + "/" + id; }

        boolean granted(JSONObject account) {
            if (!account.getBooleanValue("restricted")) return true;
            JSONArray grants = account.getJSONArray("grants");
            if (grants == null) return false;
            for (int i = 0; i < grants.size(); i++) {
                JSONObject grant = grants.getJSONObject(i);
                if (grant.getLongValue("projectId") == project && grant.getLongValue("apiId") == id
                        && type.equals(grant.getString("productType")) && grant.getJSONArray("channels") != null
                        && grant.getJSONArray("channels").contains(channel)) return true;
            }
            return false;
        }
    }

    record Match(JSONObject account, List<JSONObject> rules) {
        JSONObject winner() {
            return rules.stream().filter(r -> r.getLongValue("planId") > 0).findFirst().orElse(null);
        }

        JSONObject payment() {
            return rules.stream().filter(r -> r.getString("settlement") != null
                    && !"inherit".equals(r.getString("settlement"))).findFirst().orElse(null);
        }

        void check(Target target, LocalDate day, List<String> reasons) {
            if (!target.granted(account)) reasons.add("接口或调用入口未授权");
            for (var rule : rules) {
                String scope = scope(rule);
                if (!rule.getBooleanValue("enabled")) reasons.add(scope + "已停用");
                JSONArray period = rule.getJSONArray("period");
                // 已受理的查单和续跑只复核授权及人工停用，服务期限仅限制新接单。
                if (day != null && period != null && !period.isEmpty() && !BillingPricing.inWindow(period, day))
                    reasons.add(scope + "不在服务期");
            }
        }
    }

    static String scope(JSONObject rule) {
        return SCOPE[rule.getIntValue("scope")];
    }

    boolean controlled(long project, String type, long id) {
        return !jdbc.queryForList("""
                SELECT 1 FROM rule_billing_policy b LEFT JOIN rule_project_auth a ON a.id=b.auth_id
                WHERE (b.kind='POLICY' AND (b.scope_level<>2 AND b.project_id=? OR b.scope_level=2 AND COALESCE(a.project_id,0) IN (0,?))
                       AND (b.product_id IS NULL OR (b.product_type=? AND b.product_id=?)))
                   OR (b.kind='ACCOUNT' AND b.project_id IN (0,?)
                       AND JSON_UNQUOTE(JSON_EXTRACT(b.config_json,'$.restricted'))='true')
                LIMIT 1
                """, Integer.class, project, project, type, id, project).isEmpty();
    }

    Match match(Target target, boolean lock) {
        List<JSONObject> rows = jdbc.query("""
                SELECT id,kind,scope_level,version_no,project_id,config_json FROM rule_billing_policy
                WHERE (kind='ACCOUNT' AND auth_id=?) OR (kind='POLICY'
                    AND (auth_id IS NULL OR auth_id=?) AND (scope_level=2 OR project_id=?)
                    AND (product_id IS NULL OR (product_type=? AND product_id=?)))
                ORDER BY scope_level,id
                """ + (lock ? " FOR SHARE" : ""), this::config, target.auth, target.auth,
                target.project, target.type, target.id);
        JSONObject account = new JSONObject();
        if (!rows.isEmpty() && rows.get(0).get("scope") == null) account = rows.remove(0);
        int last = -1;
        for (var rule : rows) {
            Integer level = rule.getInteger("scope");
            if (level == null || level <= last || level >= SCOPE.length) throw BillingPricing.invalid();
            last = level;
        }
        return new Match(account, rows);
    }

    JSONObject plan(long id, long project, boolean lock) {
        var rows = jdbc.query("""
                SELECT id,kind,scope_level,version_no,project_id,config_json FROM rule_billing_policy
                WHERE kind='PLAN' AND id=? AND project_id IN (0,?)
                """ + (lock ? " FOR SHARE" : ""), this::config, id, project);
        if (rows.size() != 1) throw BillingPricing.invalid();
        return rows.get(0);
    }

    private JSONObject config(ResultSet rs, int row) throws SQLException {
        JSONObject value = JSON.parseObject(rs.getString("config_json"));
        value.put("id", rs.getLong("id"));
        value.put("version", rs.getInt("version_no"));
        value.put("projectId", rs.getLong("project_id"));
        value.put("scope", rs.getObject("scope_level", Integer.class));
        return value;
    }
}
