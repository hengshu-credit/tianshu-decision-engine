package com.hengshucredit.rule.server.billing;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.HashSet;
import java.util.Set;

/** 一次 SDK 同步或一批日志只查询一次当前凭据的授权和策略，不跨请求缓存授权。 */
public final class BillingSyncScope {
    public enum Route { LOCAL, SERVER, DENIED }
    private record Product(long project, long definition) {}

    private final boolean identified;
    private JSONObject account = new JSONObject();
    private final Set<Product> controlled = new HashSet<>();
    private final Set<Product> blocked = new HashSet<>();

    BillingSyncScope(boolean identified) {
        this.identified = identified;
    }

    static BillingSyncScope load(JdbcTemplate jdbc, Long auth, Long project) {
        return load(jdbc,auth,project,"RULE");
    }

    static BillingSyncScope load(JdbcTemplate jdbc, Long auth, Long project, String productType) {
        boolean identified = auth != null && auth > 0;
        Set<Long> institutions = new HashSet<>();
        BillingSyncScope scope = new BillingSyncScope(identified);
        // 无归属的 Kafka 日志和旧凭据不能代表任一收费账户，按整个项目的受控范围收紧。
        jdbc.query("""
                SELECT b.kind,b.project_id,b.scope_level,b.product_id,b.config_json,b.auth_id
                FROM rule_billing_policy b
                WHERE b.kind IN ('ACCOUNT','POLICY')
                  AND (b.product_id IS NULL OR b.product_type=?)
                  AND (? IS NULL OR b.auth_id IS NULL OR b.auth_id=?)
                  AND (? IS NULL OR b.project_id=? OR b.scope_level=2 AND b.project_id=0
                       OR b.kind='ACCOUNT' AND b.project_id=0)
                """, rs -> {
            var config = JSON.parseObject(rs.getString(5));
            boolean account = "ACCOUNT".equals(rs.getString(1));
            long owner = rs.getLong(2);
            if (account && identified) scope.account = config;
            else if (!account || config.getBooleanValue("restricted")) {
                if (!identified && owner == 0 && (account || rs.getInt(3) == 2)) institutions.add(rs.getLong(6));
                else scope.add(owner, rs.getLong(4), !account && config.getBooleanValue("enabled"));
            }
        }, productType, identified ? auth : null, auth, project, project);
        // 机构归属 0 表示全局产品。只有 ALL 才是项目通配，SELECTED 只展开当前获授权的项目。
        if (!institutions.isEmpty()) {
            new org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate(jdbc).query("""
                    SELECT a.project_access_mode,g.project_id FROM rule_project_auth a
                    LEFT JOIN rule_auth_project_grant g ON g.auth_id=a.id
                    WHERE a.id IN (:ids) AND a.institution_id IS NOT NULL
                    """, java.util.Map.of("ids",institutions), rs -> {
                if (project == null || project == 0) scope.add(0,0,false);
                if ("ALL".equals(rs.getString(1))) scope.add(-1,0,false);
                Long linked = rs.getObject(2,Long.class);
                if ("SELECTED".equals(rs.getString(1)) && linked != null && (project == null || project.equals(linked)))
                    scope.add(linked,0,false);
            });
        }
        return scope;
    }

    void add(long project, long definition, boolean enabled) {
        var item = new Product(project, definition);
        controlled.add(item);
        if (!enabled) blocked.add(item);
    }

    public boolean restricted() {
        return account.getBooleanValue("restricted") || !identified && !controlled.isEmpty();
    }

    public boolean empty() {
        return controlled.isEmpty() && !restricted();
    }

    public Route route(long project, long definition) {
        if (!new BillingContracts.Target(null, project, "RULE", definition, "SYNC").granted(account))
            return Route.DENIED;
        if (matches(blocked, project, definition)) return Route.DENIED;
        if (restricted() && identified || matches(controlled, project, definition))
            return identified ? Route.SERVER : Route.DENIED;
        return Route.LOCAL;
    }

    private static boolean matches(Set<Product> rules, long project, long definition) {
        return rules.contains(new Product(project, definition)) || rules.contains(new Product(project, 0))
                || rules.contains(new Product(-1, 0));
    }
}
