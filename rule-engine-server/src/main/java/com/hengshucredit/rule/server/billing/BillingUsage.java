package com.hengshucredit.rule.server.billing;

import com.alibaba.fastjson.JSONObject;
import com.hengshucredit.rule.model.PlatformCode;
import com.hengshucredit.rule.model.PlatformException;
import com.hengshucredit.rule.server.auth.ProjectAuthProperties;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.LocalDate;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/** 汇总账户已发生的调用，供计费策略检查用量和额度。 */
@Component
final class BillingUsage {
    private final JdbcTemplate jdbc;
    private final ProjectAuthProperties keys;

    /**
     * 初始化账户用量所需的协作组件。
     *
     * @param jdbc 在指定数据源上执行SQL的模板
     * @param keys 项目鉴权配置项
     */
    BillingUsage(JdbcTemplate jdbc, ProjectAuthProperties keys) {
        this.jdbc = jdbc;
        this.keys = keys;
    }

    /**
     * 封装账户用量使用的分桶。
     *
     * @param calls 调用
     * @param paid 已计费调用的信息
     * @param pending 待处理
     * @param hits 命中
     * @param people 涉及的主体数量
     * @param keyId 密钥标识
     */
    record Bucket(long calls, long paid, long pending, long hits, long people, String keyId) {
        /**
         * 按计费主体和周期汇总用量。
         *
         * @return 包含{@code calls}、{@code paid}、{@code pending}、{@code hits}等字段的映射
         */
        Map<String, Long> totals() {
            return Map.of("calls", calls, "paid", paid, "pending", pending, "hits", hits, "people", people);
        }
    }

    /**
     * 封装账户用量使用的计费主体。
     *
     * @param hash 哈希
     * @param rank 当前项的排序位置
     * @param fresh 是否为本次新加载的结果
     */
    record Person(String hash, long rank, boolean fresh) {}

    /**
     * 读取已保存的周期用量。调用入口见 {@code BillingEngine.finish}。
     *
     * @param pool 供当前操作借用资源的池实例
     * @param month 业务归属月份
     * @param lock 是否控制并发访问的锁
     * @return 分桶
     */
    Bucket read(String pool, LocalDate month, boolean lock) {
        if (lock) jdbc.update("""
                INSERT INTO rule_billing_usage(pool_key,month_start,key_id) VALUES (?,?,?)
                ON DUPLICATE KEY UPDATE key_id=key_id
                """, pool, month, keys.getActiveKeyId());
        List<Bucket> rows = jdbc.query("""
                SELECT calls,paid,pending,hits,people,key_id FROM rule_billing_usage
                WHERE pool_key=? AND month_start=?
                """ + (lock ? " FOR UPDATE" : ""), (rs, n) -> new Bucket(rs.getLong(1),
                rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getLong(5), rs.getString(6)), pool, month);
        return rows.isEmpty() ? new Bucket(0, 0, 0, 0, 0, keys.getActiveKeyId()) : rows.get(0);
    }

    /**
     * 取得执行限额检查所依据的主体。调用入口见 {@code BillingEngine.evaluate}。
     *
     * @param pool 供当前操作借用资源的池实例
     * @param month 业务归属月份
     * @param bucket 分桶
     * @param field 当前处理的字段
     * @param value 待处理的原值
     * @param lock 是否控制并发访问的锁
     * @return 计费主体
     * @throws PlatformException 缺少有效的人员识别字段
     */
    Person subject(String pool, LocalDate month, Bucket bucket, String field, Object value, boolean lock) {
        if (field == null || field.isBlank()) return new Person(null, 0, false);
        if (!(value instanceof String || value instanceof Number) || value.toString().isBlank())
            throw new PlatformException(PlatformCode.REQUIRED_FIELD_MISSING, "缺少有效的人员识别字段");
        String normalized = value.toString().strip();
        String hash = digest(bucket.keyId(), pool + "/" + month, field, normalized);
        // 计数池已独占，同池现有主体的序号必然不大于 people。先按唯一键尝试占位，
        // 避免不同池同时对空区间 FOR UPDATE 再插入导致间隙锁死锁；拒绝时随接单事务回滚。
        if (lock) jdbc.update("""
                INSERT INTO rule_billing_subject(pool_key,month_start,subject_hash,rank_no) VALUES (?,?,?,?)
                ON DUPLICATE KEY UPDATE rank_no=rank_no
                """, pool, month, hash, bucket.people() + 1);
        var ranks = jdbc.queryForList("""
                SELECT rank_no FROM rule_billing_subject WHERE pool_key=? AND month_start=? AND subject_hash=?
                """ + (lock ? " FOR UPDATE" : ""), Long.class, pool, month, hash);
        if (ranks.isEmpty() && lock) throw BillingPricing.invalid();
        long rank = ranks.isEmpty() ? bucket.people() + 1 : ranks.get(0);
        // 自然月计数到期重置。订单报表按账户和产品隔离，季度、年度去重不可沿用每月不同的摘要。
        String reportHash = pool.startsWith("A/")
                ? digest(bucket.keyId(), "report/" + pool, field, normalized) : null;
        return new Person(reportHash, rank, rank > bucket.people());
    }

    // 固定当月密钥，轮换后不改变已有主体的排名。旧密钥不可用时暂停受理以免重复占用人数。
    /**
     * 计算同一计费主体的稳定摘要。供 {@code subject} 使用。
     *
     * @param keyId 密钥标识
     * @param pool 供当前操作借用资源的池实例
     * @param field 当前处理的字段
     * @param value 待处理的原值
     * @return 内容摘要
     */
    private String digest(String keyId, String pool, String field, String value) {
        String secret = keys.getMasterKeys().get(keyId);
        if (secret == null || secret.isBlank())
            throw new PlatformException(PlatformCode.SERVICE_UNAVAILABLE, "本月计费主体摘要密钥不可用");
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            String scope = "tianshu.billing.subject.v1/" + pool + "/" + field;
            byte[] derived = mac.doFinal(scope.getBytes(StandardCharsets.UTF_8));
            mac.init(new SecretKeySpec(derived, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(value.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new PlatformException(PlatformCode.SERVICE_UNAVAILABLE, "无法计算计费主体摘要", e);
        }
    }

    /**
     * 检查接受当前请求是否会触发额度限制。调用入口见 {@code BillingEngine.evaluate}。
     *
     * @param rule 当前规则配置
     * @param scope 业务作用域
     * @param bucket 分桶
     * @param person 计费主体
     * @param pending 是否待处理
     * @param admission 是否准入
     * @param reasons 原因
     * @param warnings 警告集合
     * @return 接受当前请求是否会触发额度限制
     */
    static boolean check(JSONObject rule, String scope, Bucket bucket, Person person, boolean pending, boolean admission,
                         List<String> reasons, List<String> warnings) {
        boolean hard = !Boolean.FALSE.equals(rule.getBoolean("hard"));
        List<String> messages = hard ? reasons : warnings;
        int before = messages.size();
        // 实际受理只在软指标越线时写一次预警，试算持续提示已超限的指标。
        boolean crossing = admission && !hard;
        if (exceeded(bucket.calls(), rule.getLong("calls"), crossing))
            messages.add(scope + "调用次数超限");
        if (pending && exceeded(bucket.paid() + bucket.pending(), rule.getLong("paid"), crossing))
            messages.add(scope + "计费次数超限" + (bucket.pending() > 0 ? "（含在途占用）" : ""));
        if (person.fresh() && exceeded(bucket.people(), rule.getLong("people"), crossing))
            messages.add(scope + "查询人数超限");
        return hard && before != messages.size();
    }

    /**
     * 判断本次使用量是否超出合同规定。供 {@code check} 使用。
     *
     * @param used 已用
     * @param limit 本次读取的数量上限
     * @param crossing 是否跨越
     * @return 本次使用量是否超出合同规定
     */
    private static boolean exceeded(long used, Long limit, boolean crossing) {
        return limit != null && (crossing ? used == limit : used >= limit);
    }

    /**
     * 受理时登记本次调用占用的额度。调用入口见 {@code BillingEngine.evaluate}。
     *
     * @param pool 供当前操作借用资源的池实例
     * @param month 业务归属月份
     * @param person 计费主体
     * @param pending 是否待处理
     */
    void admit(String pool, LocalDate month, Person person, boolean pending) {
        if (jdbc.update("""
                UPDATE rule_billing_usage SET calls=calls+1,pending=pending+?,people=people+?
                WHERE pool_key=? AND month_start=?
                """, pending ? 1 : 0, person.fresh() ? 1 : 0, pool, month) != 1) throw BillingPricing.invalid();
    }

    /**
     * 根据结局更新实际用量并清算预留。调用入口见 {@code BillingEngine.finish}。
     *
     * @param pool 供当前操作借用资源的池实例
     * @param month 业务归属月份
     * @param pending 是否待处理
     * @param hit 是否命中
     * @param paid 是否已经计费
     */
    void settle(String pool, LocalDate month, boolean pending, boolean hit, boolean paid) {
        if (!pending && !hit && !paid) return;
        int release = pending ? 1 : 0;
        if (jdbc.update("""
                UPDATE rule_billing_usage SET hits=hits+?,paid=paid+?,pending=pending-?
                WHERE pool_key=? AND month_start=? AND pending>=?
                """, hit ? 1 : 0, paid ? 1 : 0, release, pool, month, release) != 1) throw BillingPricing.invalid();
    }
}
