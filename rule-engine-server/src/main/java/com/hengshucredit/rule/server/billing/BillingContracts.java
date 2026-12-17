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

/** 根据产品和账户授权选取生效的计费约定，确定计价和支付方式。 */
@Component
final class BillingContracts {
    private final JdbcTemplate jdbc;
    private static final String[] SCOPE = {"账户接口", "账户项目", "账户默认", "接口标准", "项目标准"};

    /**
     * 初始化计费约定所需的协作组件。
     *
     * @param jdbc 在指定数据源上执行SQL的模板
     */
    BillingContracts(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 封装计费约定使用的目标。
     *
     * @param auth 调用身份或鉴权配置
     * @param project 当前项目记录
     * @param type 用于选择处理分支的类型
     * @param id 目标记录主键
     * @param channel 通道
     */
    record Target(Long auth, long project, String type, long id, String channel) {
        /**
         * 选择可参与结算的资金池。
         *
         * @return 可参与结算的资金池
         */
        String pool() { return "A/" + auth + "/" + project + "/" + type + "/" + id; }

        /**
         * 判断当前账户是否获得指定产品的授权。
         *
         * @param account 账户
         * @return 当前账户是否获得指定产品的授权
         */
        boolean granted(JSONObject account) {
            if (!ProductAccess.channelAllowed(type,channel,true)) return false;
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

    /**
     * 封装计费约定使用的匹配结果。
     *
     * @param account 账户
     * @param rules 规则
     */
    record Match(JSONObject account, List<JSONObject> rules) {
        /**
         * 从匹配项中选取实际生效的计价约定。
         *
         * @return 本次订单匹配的生效计价约定
         */
        JSONObject winner() {
            return rules.stream().filter(r -> r.getLongValue("planId") > 0).findFirst().orElse(null);
        }

        /**
         * 读取签约时确定的支付方式。
         *
         * @return 签约时确定的支付方式
         */
        JSONObject payment() {
            return rules.stream().filter(r -> r.getString("settlement") != null
                    && !"inherit".equals(r.getString("settlement"))).findFirst().orElse(null);
        }

        /**
         * 核验当前计费约定适用条件。
         *
         * @param target 目标
         * @param day 日期
         * @param reasons 原因
         */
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

    /**
     * 确定约定适用的业务范围。调用入口见 {@code check}。
     *
     * @param rule 当前规则配置
     * @return 约定适用的业务范围
     */
    static String scope(JSONObject rule) {
        return SCOPE[rule.getIntValue("scope")];
    }

    /**
     * 判断调用是否由客户计费策略接管。
     *
     * @param project 当前项目记录
     * @param type 用于选择处理分支的类型
     * @param id 目标记录主键
     * @return 调用是否由客户计费策略接管
     */
    boolean controlled(long project, String type, long id) {
        return BillingSyncScope.load(jdbc, null, project, type).route(project,id) != BillingSyncScope.Route.LOCAL;
    }

    /**
     * 比对产品、账户及当前请求的匹配条件。调用入口见 {@code BillingEngine.accept}。
     *
     * @param target 目标
     * @param lock 是否控制并发访问的锁
     * @return 匹配结果
     */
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

    /**
     * 取得本次调用适用的方案。调用入口见 {@code BillingEngine.evaluate}。
     *
     * @param id 目标记录主键
     * @param project 当前项目记录
     * @param lock 是否控制并发访问的锁
     * @return 本次调用适用的方案
     */
    JSONObject plan(long id, long project, boolean lock) {
        var rows = jdbc.query("""
                SELECT id,kind,scope_level,version_no,project_id,config_json FROM rule_billing_policy
                WHERE kind='PLAN' AND id=? AND project_id IN (0,?)
                """ + (lock ? " FOR SHARE" : ""), this::config, id, project);
        if (rows.size() != 1) throw BillingPricing.invalid();
        return rows.get(0);
    }

    /**
     * 从保存的配置中解析计费条件。
     *
     * @param rs 已定位到当前行的查询结果
     * @param row 当前数据行
     * @return 包含{@code id}、{@code version}、{@code projectId}、{@code scope}字段的映射
     * @throws SQLException 读取计费合同失败
     */
    private JSONObject config(ResultSet rs, int row) throws SQLException {
        JSONObject value = JSON.parseObject(rs.getString("config_json"));
        value.put("id", rs.getLong("id"));
        value.put("version", rs.getInt("version_no"));
        value.put("projectId", rs.getLong("project_id"));
        value.put("scope", rs.getObject("scope_level", Integer.class));
        return value;
    }
}
