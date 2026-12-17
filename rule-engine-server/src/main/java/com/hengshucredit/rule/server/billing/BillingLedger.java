package com.hengshucredit.rule.server.billing;

import com.alibaba.fastjson.JSONObject;
import com.hengshucredit.rule.model.PlatformCode;
import com.hengshucredit.rule.model.PlatformException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;

import static java.math.BigDecimal.ZERO;

/** 必须在订单或复核事务内调用。所有路径先锁账户通用钱包，再锁同账户的方案专款。 */
@Component
final class BillingLedger {
    private final JdbcTemplate jdbc;

    /**
     * 初始化账户资金流水所需的协作组件。
     *
     * @param jdbc 在指定数据源上执行SQL的模板
     */
    BillingLedger(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 封装账户资金流水使用的钱包。
     *
     * @param auth 调用身份或鉴权配置
     * @param plan 本次采用的处理方案
     * @param balance 当前余额
     * @param frozen 冻结
     */
    record Wallet(long auth, long plan, BigDecimal balance, BigDecimal frozen) {
        /**
         * 计算扣除冻结金额后的可用余额。
         *
         * @return 扣除冻结金额后的可用余额
         */
        BigDecimal available() { return balance.subtract(frozen); }
    }

    /**
     * 封装账户资金流水使用的资金。
     *
     * @param general 账户通用钱包
     * @param dedicated 专用
     */
    record Funds(Wallet general, Wallet dedicated) {
        /**
         * 计算扣除冻结金额后的可用余额。
         *
         * @return 扣除冻结金额后的可用余额
         */
        BigDecimal available() { return general.available().add(dedicated.available()); }
        /**
         * 查询指定方案的专用资金。
         *
         * @param reserve 预留
         * @return 指定方案的专用资金
         */
        BigDecimal specific(BigDecimal reserve) { return dedicated.available().max(ZERO).min(reserve); }
    }

    /**
     * 汇总订单可使用的通用与专用资金。调用入口见 {@code settle}。
     *
     * @param auth 调用身份或鉴权配置
     * @param plan 本次采用的处理方案
     * @param lock 是否控制并发访问的锁
     * @return 资金
     */
    Funds funds(long auth, long plan, boolean lock) {
        return new Funds(wallet(auth, 0, lock), wallet(auth, plan, lock));
    }

    /**
     * 取得指定账户的资金记录。供 {@code funds} 使用。
     *
     * @param auth 调用身份或鉴权配置
     * @param plan 本次采用的处理方案
     * @param lock 是否控制并发访问的锁
     * @return 钱包
     */
    private Wallet wallet(long auth, long plan, boolean lock) {
        if (lock) jdbc.update("""
                INSERT INTO rule_billing_wallet(auth_id,plan_id) VALUES (?,?)
                ON DUPLICATE KEY UPDATE plan_id=plan_id
                """, auth, plan);
        var rows = jdbc.query("SELECT balance,frozen FROM rule_billing_wallet WHERE auth_id=? AND plan_id=?"
                        + (lock ? " FOR UPDATE" : ""),
                (rs, i) -> new Wallet(auth, plan, rs.getBigDecimal(1), rs.getBigDecimal(2)), auth, plan);
        return rows.isEmpty() ? new Wallet(auth, plan, ZERO, ZERO) : rows.get(0);
    }

    /**
     * 复核通过后按收款凭证入账。
     *
     * @param configId 配置主键
     * @param fund 资金
     * @param now 判断时效所使用的当前时间
     * @throws PlatformException 充值账户、金额或凭证号无效
     */
    void credit(long configId, JSONObject fund, LocalDateTime now) {
        long auth = fund.getLongValue("authId");
        long plan = fund.getLongValue("planId");
        String ref = fund.getString("ref");
        BigDecimal sum = fund.getBigDecimal("sum");
        if (configId <= 0 || auth <= 0 || plan < 0 || sum == null || sum.signum() <= 0
                || sum.stripTrailingZeros().scale() > 6 || ref == null || ref.isBlank() || ref.length() > 256)
            throw new PlatformException(PlatformCode.PARAMETER_INVALID, "充值账户、金额或凭证号无效");
        ref = ref.strip();
        Wallet general = wallet(auth, 0, true);
        // 同账户先串行化，审批投影的 FUND 凭证键保证跨方案唯一。不存在的凭证不加间隙锁。
        if (!jdbc.queryForList("""
                SELECT fund_id FROM rule_billing_entry
                WHERE auth_id=? AND type='CREDIT' AND ref=? AND fund_id<>? LIMIT 1
                """, Long.class, auth, ref, configId).isEmpty()) throw duplicate();
        try {
            post(plan == 0 ? general : wallet(auth, plan, true), fund.getLongValue("projectId"),
                    configId, "CREDIT", ref, sum.setScale(6, RoundingMode.UNNECESSARY), ZERO, now);
        } catch (DuplicateKeyException retry) {
            // 同一充值单重复复核时，只有账户、方案、凭证和金额全部一致才视为原单回放。
            String receipt = ref;
            var matches = jdbc.query("""
                    SELECT auth_id,plan_id,ref,delta FROM rule_billing_entry WHERE fund_id=? FOR SHARE
                    """, (rs, i) -> rs.getLong("auth_id") == auth && rs.getLong("plan_id") == plan
                    && receipt.equals(rs.getString("ref")) && rs.getBigDecimal("delta").compareTo(sum) == 0, configId);
            if (matches.isEmpty() || !matches.get(0)) throw duplicate();
        }
    }

    /**
     * 检查同一笔凭证是否已经处理。
     *
     * @return 包含失败原因的 {@code PlatformException} 实例
     */
    private static PlatformException duplicate() {
        return new PlatformException(PlatformCode.IDEMPOTENCY_CONFLICT, "充值单或收款凭证已经入账");
    }

    /**
     * 为已受理订单预留将要使用的资金。调用入口见 {@code BillingEngine.evaluate}。
     *
     * @param funds 资金
     * @param project 当前项目记录
     * @param trace 当前追踪信息
     * @param reserve 预留
     * @param now 判断时效所使用的当前时间
     */
    void reserve(Funds funds, long project, String trace, BigDecimal reserve, LocalDateTime now) {
        BigDecimal specific = funds.specific(reserve);
        post(funds.dedicated, project, null, "FREEZE", trace, ZERO, specific, now);
        post(funds.general, project, null, "FREEZE", trace, ZERO, reserve.subtract(specific), now);
    }

    /**
     * 按最终金额扣款并释放剩余预留。调用入口见 {@code BillingEngine.finish}。
     *
     * @param auth 调用身份或鉴权配置
     * @param plan 本次采用的处理方案
     * @param project 当前项目记录
     * @param trace 当前追踪信息
     * @param reserve 预留
     * @param dedicated 专用
     * @param fee 费用
     * @param now 判断时效所使用的当前时间
     */
    void settle(long auth, long plan, long project, String trace, BigDecimal reserve,
                BigDecimal dedicated, BigDecimal fee, LocalDateTime now) {
        if (fee.compareTo(reserve) > 0 || dedicated.compareTo(reserve) > 0) throw BillingPricing.invalid();
        if (reserve.signum() == 0) return;
        Funds funds = funds(auth, plan, true);
        BigDecimal specific = fee.min(dedicated);
        post(funds.dedicated, project, null, "SETTLE", trace, specific.negate(), dedicated.negate(), now);
        post(funds.general, project, null, "SETTLE", trace, specific.subtract(fee), dedicated.subtract(reserve), now);
    }

    /**
     * 登记余额变化及其对应的资金流水。供 {@code credit} 使用。
     *
     * @param wallet 钱包
     * @param project 当前项目记录
     * @param fund 资金
     * @param type 用于选择处理分支的类型
     * @param ref 需要定位的资源引用
     * @param delta 变化量
     * @param frozenDelta 冻结变化量
     * @param now 判断时效所使用的当前时间
     */
    private void post(Wallet wallet, long project, Long fund, String type, String ref,
                      BigDecimal delta, BigDecimal frozenDelta, LocalDateTime now) {
        if (delta.signum() == 0 && frozenDelta.signum() == 0) return;
        BigDecimal balance = wallet.balance.add(delta);
        BigDecimal frozen = wallet.frozen.add(frozenDelta);
        if (frozen.signum() < 0) throw BillingPricing.invalid();
        jdbc.update("""
                INSERT INTO rule_billing_entry(auth_id,plan_id,project_id,trace_id,fund_id,type,ref,delta,
                                               frozen_delta,balance,frozen,occur_time)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
                """, wallet.auth, wallet.plan, project, fund == null ? ref : null, fund, type, ref,
                delta, frozenDelta, balance, frozen, now);
        if (jdbc.update("""
                UPDATE rule_billing_wallet SET balance=?,frozen=?,update_time=? WHERE auth_id=? AND plan_id=?
                """, balance, frozen, now, wallet.auth, wallet.plan) != 1) throw BillingPricing.invalid();
    }
}
