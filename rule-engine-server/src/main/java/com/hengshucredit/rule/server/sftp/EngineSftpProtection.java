package com.hengshucredit.rule.server.sftp;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/** 认证计数和解封共用 MySQL 行锁。文件包频率按独立 SFTP 实例内的真实账户合并计算。 */
@Service
public class EngineSftpProtection {
    /**
     * 定义来源地址、真实账户及传输速率的监管策略，按修订号防止并发覆盖。
     *
     * @param ipAttemptsPerMinute 单个IP每分钟登录尝试上限
     * @param fileRequestsPerSecond 每个主体每秒文件请求上限
     * @param failureThreshold 触发封禁的失败次数
     * @param failureWindowSeconds 累计失败的时间窗口秒数
     * @param banSeconds 触发封禁后持续的秒数
     * @param revision 读取策略时的修订号
     */
    public record Policy(int ipAttemptsPerMinute, int fileRequestsPerSecond, int failureThreshold,
                         int failureWindowSeconds, int banSeconds, long revision) {
        static final Policy DEFAULT = new Policy(120, 256, 8, 300, 900, 0);
        /** 持久化前检查请求频率、失败阈值和封禁时长处于支持范围。 */
        void validate() {
            range(ipAttemptsPerMinute, 1, 60000);
            range(fileRequestsPerSecond, 1, 100000);
            range(failureThreshold, 1, 1000);
            range(failureWindowSeconds, 1, 86400);
            range(banSeconds, 1, 604800);
        }
        /**
         * 校验单个策略数值是否落在闭区间内，越界时拒绝保存。
         *
         * @param value 配置值
         * @param min 最小允许值
         * @param max 最大允许值
         */
        private static void range(int value, int min, int max) {
            if (value < min || value > max) throw new IllegalArgumentException("SFTP 策略参数超出允许范围");
        }
    }
    /**
     * 为管理员展示仍然有效的封禁及后续解封所需依据。
     *
     * @param subject 按实际身份归并的限流对象标识
     * @param reason 封禁触发原因
     * @param failures 窗口内累计失败次数
     * @param blockedUntil 封禁截止时间戳，单位毫秒
     */
    public record Ban(String subject, String reason, int failures, long blockedUntil) {}
    /**
     * 保存单个主体在当前整秒内的传输请求量。
     *
     * @param second 当前时间戳对应的整秒
     * @param count 已收到的文件请求数
     */
    private record Window(long second, int count) {}

    private final JdbcTemplate db;
    private final TransactionTemplate transaction;
    private final LongSupplier clock;
    private final AtomicLong nextCleanup = new AtomicLong();
    private final Cache<String,Window> transfers = Caffeine.newBuilder().expireAfterAccess(Duration.ofSeconds(3)).build();
    private final Cache<Integer,Policy> filePolicy = Caffeine.newBuilder().expireAfterWrite(Duration.ofSeconds(1)).build();

    /**
     * 生产环境使用系统毫秒时钟统计认证和传输窗口。
     *
     * @param db 账户与访问状态查询模板
     * @param manager 用于串行更新认证状态的事务管理器
     */
    @org.springframework.beans.factory.annotation.Autowired
    public EngineSftpProtection(JdbcTemplate db, PlatformTransactionManager manager) {
        this(db, manager, System::currentTimeMillis);
    }
    /**
     * 注入可控时钟以确定统计窗口起点、到期以及回执有效期。
     *
     * @param db 账户与访问状态查询模板
     * @param manager 用于串行更新认证状态的事务管理器
     * @param clock 提供当前毫秒时间戳的时钟
     */
    EngineSftpProtection(JdbcTemplate db, PlatformTransactionManager manager, LongSupplier clock) {
        this.db = db;
        this.transaction = new TransactionTemplate(manager);
        this.clock = clock;
    }

    /**
     * 认证或展示配置时查询当前有效策略。
     *
     * @return 数据库策略，未初始化时返回默认值
     */
    public Policy policy() {
        var rows = db.query("SELECT * FROM engine_sftp_policy WHERE policy_id=1", (r,i) -> new Policy(
                r.getInt("ip_attempts_per_minute"), r.getInt("file_requests_per_second"), r.getInt("failure_threshold"),
                r.getInt("failure_window_seconds"), r.getInt("ban_seconds"), r.getLong("revision")));
        return rows.isEmpty() ? Policy.DEFAULT : rows.get(0);
    }

    /**
     * 验证策略后按旧修订号更新，发现他人已保存时报告冲突。
     *
     * @param input 待写入且带原修订号的策略
     * @return 保存后的新策略及修订号
     */
    public Policy save(Policy input) {
        input.validate();
        return transaction.execute(tx -> {
            db.update("INSERT INTO engine_sftp_policy(policy_id) VALUES(1) ON DUPLICATE KEY UPDATE policy_id=1");
            if (db.update("UPDATE engine_sftp_policy SET ip_attempts_per_minute=?,file_requests_per_second=?,failure_threshold=?,"
                            + "failure_window_seconds=?,ban_seconds=?,revision=revision+1 WHERE policy_id=1 AND revision=?",
                    input.ipAttemptsPerMinute(), input.fileRequestsPerSecond(), input.failureThreshold(),
                    input.failureWindowSeconds(), input.banSeconds(), input.revision()) != 1)
                throw new IllegalStateException("策略已被其他管理员更新，请刷新后再保存");
            return policy();
        });
    }

    /** 表示一个受保护主体的认证计数、失败窗口及封禁期限，在同一事务持锁期间修改。 */
    private static final class State {
        final String subject;
        long rateStart, failureStart, until;
        int attempts, failures;
        String reason;
        /**
         * 从锁定的数据库行恢复各时间窗口及其计数。
         *
         * @param row 已定位到该主体的查询结果
         * @throws SQLException 访问SFTP防护状态失败
         */
        State(ResultSet row) throws SQLException {
            subject = row.getString("subject_key");
            rateStart = row.getLong("attempt_start_ms");
            attempts = row.getInt("attempts");
            failureStart = row.getLong("failure_start_ms");
            failures = row.getInt("failures");
            until = row.getLong("blocked_until_ms");
            reason = row.getString("block_reason");
        }
        /**
         * 更新封禁原因和截止时间，并记录不含认证内容的告警。
         *
         * @param cause 封禁原因码
         * @param expiry 封禁失效的毫秒时间戳
         */
        void block(String cause, long expiry) {
            reason = cause;
            until = expiry;
            org.slf4j.LoggerFactory.getLogger(EngineSftpProtection.class).warn(
                    "SFTP authentication blocked subject={} reason={} until={}", subject, cause, expiry);
        }
        /**
         * 到期时清空封禁信息和历史计数，重新开启速率与失败窗口。
         *
         * @param now 当前Unix时间戳，单位毫秒
         */
        void expire(long now) {
            if (until > 0 && until <= now) {
                attempts = 0;
                failures = 0;
                rateStart = now;
                failureStart = now;
                until = 0;
                reason = "";
            }
        }
        /**
         * 记录一次失败。跨越统计窗口时先归零，达到阈值后按策略设置封禁期限。
         *
         * @param now 当前Unix时间戳，单位毫秒
         * @param policy 当前认证保护策略
         */
        void failure(long now, Policy policy) {
            if (now - failureStart >= 1000L * policy.failureWindowSeconds()) {
                failureStart = now;
                failures = 0;
            }
            if (++failures >= policy.failureThreshold()) block("FAILURE",now+1000L*policy.banSeconds());
        }
    }

    /**
     * 幂等初始化主体状态并加行锁，读取后先处理已到期封禁。
     *
     * @param key IP地址或真实账户对应的主体键
     * @param now 当前Unix时间戳，单位毫秒
     * @return 当前事务中可修改的认证状态
     */
    private State lock(String key, long now) {
        db.update("INSERT INTO engine_sftp_auth_state(subject_key,last_seen_ms) VALUES(?,?) "
                + "ON DUPLICATE KEY UPDATE subject_key=engine_sftp_auth_state.subject_key", key, now);
        State state = db.queryForObject("SELECT * FROM engine_sftp_auth_state WHERE subject_key=? FOR UPDATE", (rs,i)->new State(rs), key);
        state.expire(now);
        return state;
    }
    /**
     * 将更新后的计数、期限和最近访问时刻写回锁定行。
     *
     * @param s 已更新的主体认证状态
     * @param now 当前Unix时间戳，单位毫秒
     */
    private void store(State s, long now) {
        db.update("UPDATE engine_sftp_auth_state SET attempt_start_ms=?,attempts=?,failure_start_ms=?,failures=?,"
                + "blocked_until_ms=?,block_reason=?,last_seen_ms=? WHERE subject_key=?",
                s.rateStart,s.attempts,s.failureStart,s.failures,s.until,s.reason,now,s.subject);
    }

    /**
     * 对普通登录执行来源与账户双重检查，合格后才进入实际认证。
     *
     * @param ip 连接来源IP地址
     * @param subject 按实际身份归并的限流对象标识
     * @param credential 执行实际凭据核验的回调
     * @return 本次请求是否可获准登录
     */
    boolean authenticate(String ip, String subject, BooleanSupplier credential) {
        return authenticate(ip, subject, credential, null);
    }

    /**
     * 在单个事务内按来源、真实账户顺序核对频率与封禁，并记录失败。服务连接可提供会话标识供确认拒绝原因。
     *
     * @param ip 连接来源IP地址
     * @param subject 按实际身份归并的限流对象标识
     * @param credential 执行实际凭据核验的回调
     * @param sessionId 本次SSH会话标识
     * @return 策略允许且凭据校验成功时为真
     */
    boolean authenticate(String ip, String subject, BooleanSupplier credential, byte[] sessionId) {
        long before = clock.getAsLong();
        long next = nextCleanup.get();
        if (before >= next && nextCleanup.compareAndSet(next, before + 60000)) {
            db.update("DELETE FROM engine_sftp_auth_state WHERE subject_key LIKE 'PROOF:%' AND last_seen_ms<? LIMIT 1000", before - 60000);
            db.update("DELETE FROM engine_sftp_auth_state WHERE last_seen_ms<? AND blocked_until_ms<=? LIMIT 1000",
                    before - Duration.ofDays(7).toMillis(), before);
        }
        return Boolean.TRUE.equals(transaction.execute(tx -> {
            Policy p = policy();
            State source = lock("IP:" + ip, clock.getAsLong());
            long now = clock.getAsLong();
            if (source.until > now) return denied(subject, credential, sessionId, now);
            if (now - source.rateStart >= 60000) {
                source.rateStart = now;
                source.attempts = 0;
            }
            if (++source.attempts > p.ipAttemptsPerMinute()) {
                source.block("RATE", source.rateStart + 60000);
                store(source, now);
                return denied(subject, credential, sessionId, now);
            }
            // 只为真实开通的账户创建状态；同一账户的个人和各项目登录共用一个计数。
            State account = known(subject) ? lock(subject, now) : null;
            if (account != null && account.until > now) {
                store(source, now);
                return denied(subject, credential, sessionId, now);
            }
            boolean accepted = credential.getAsBoolean();
            if (!accepted) {
                source.failure(now,p);
                if (account != null) account.failure(now,p);
            }
            store(source,now);
            if (account != null) store(account,now);
            return accepted;
        }));
    }

    /**
     * 拒绝已封禁连接，仅对凭据正确的服务账户登记当前会话的一次性拒绝回执。
     *
     * @param subject 按实际身份归并的限流对象标识
     * @param credential 执行实际凭据核验的回调
     * @param sessionId 本次SSH会话标识
     * @param now 当前Unix时间戳，单位毫秒
     * @return 始终为假，回执不授予文件访问权限
     */
    private boolean denied(String subject, BooleanSupplier credential, byte[] sessionId, long now) {
        // 即使输入了正确的系统服务密码也拒绝文件访问。用本次 SSH 会话的摘要给管理节点一次性回执。
        if (sessionId != null && "SERVICE".equals(subject) && credential.getAsBoolean()) {
            db.update("INSERT INTO engine_sftp_auth_state(subject_key,last_seen_ms) VALUES(?,?) "
                    + "ON DUPLICATE KEY UPDATE last_seen_ms=?", proofKey(sessionId), now, now);
        }
        return false;
    }

    /**
     * 服务客户端确认封禁原因时消费对应会话最近一分钟内的回执。
     *
     * @param sessionId 本次SSH会话标识
     * @return 是否删除了匹配且有效的一次性回执
     */
    boolean consumeServiceDenial(byte[] sessionId) {
        return sessionId != null && db.update("DELETE FROM engine_sftp_auth_state WHERE subject_key=? AND last_seen_ms>=?",
                proofKey(sessionId), clock.getAsLong() - 60000) == 1;
    }

    /**
     * 用会话摘要标识本次服务拒绝，避免直接保存 SSH 会话内容。
     *
     * @param sessionId 本次SSH会话标识
     * @return 拒绝回执的专用存储键
     */
    private static String proofKey(byte[] sessionId) {
        return "PROOF:" + com.hengshucredit.rule.server.artifact.Sha256Digests.bytes(sessionId);
    }

    /**
     * 决定是否需要为登录主体持久化失败状态，限制未知请求创建账户记录。
     *
     * @param subject 按实际身份归并的限流对象标识
     * @return 是否可识别为服务、凭据或已开通的账户
     */
    private boolean known(String subject) {
        if (subject == null) return false;
        if ("SERVICE".equals(subject)) return true;
        // AUTH 的真实主键已经过唯一登录名查询，未知请求不会生成任意账户封禁行。
        if (subject.startsWith("AUTH:")) return true;
        return Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM engine_sftp_account WHERE account_id=?)",
                Boolean.class, Long.parseLong(subject.substring("USER:".length()))));
    }

    /**
     * 仅在 SSH 会话实际认证完成后重置未封禁账户的失败计数，公钥探测不触发重置。
     *
     * @param subject 按实际身份归并的限流对象标识
     */
    void authenticated(String subject) {
        // SSH 公钥探测会先调用认证器。只有 SSHD 确认签名并完成认证才重置账户的失败计数。
        if (subject != null) db.update("UPDATE engine_sftp_auth_state SET failures=0,failure_start_ms=0 "
                + "WHERE subject_key=? AND blocked_until_ms=0",subject);
    }

    /**
     * 在本节点按主体合并所有连接的文件请求并检查每秒配额。
     *
     * @param subject 按实际身份归并的限流对象标识
     * @return 本秒剩余额度是否允许当前请求
     */
    boolean allowFileRequest(String subject) {
        int limit = filePolicy.get(1, k -> policy()).fileRequestsPerSecond();
        long second = clock.getAsLong() / 1000;
        Window window = transfers.asMap().compute(subject, (k,old) -> old == null || old.second()!=second
                ? new Window(second,1) : new Window(second,Math.min(100001,old.count()+1)));
        return window.count() <= limit;
    }

    /**
     * 按截止时间倒序列出仍在封禁期内的来源或账户。
     *
     * @param page 从1开始的页码
     * @param size 每页记录数，最多100条
     * @return 当前有效的封禁记录页
     */
    public Page<Ban> bans(int page, int size) {
        int limit = Math.max(1, Math.min(size,100));
        int current = Math.max(1,page);
        long now = clock.getAsLong();
        long total = db.queryForObject("SELECT COUNT(*) FROM engine_sftp_auth_state WHERE blocked_until_ms>?",Long.class,now);
        List<Ban> rows = db.query("SELECT subject_key,block_reason,failures,blocked_until_ms FROM engine_sftp_auth_state "
                + "WHERE blocked_until_ms>? ORDER BY blocked_until_ms DESC,subject_key LIMIT ? OFFSET ?",
                (r,i)->new Ban(r.getString(1),r.getString(2),r.getInt(3),r.getLong(4)), now,limit,(long)(current-1)*limit);
        return new Page<Ban>(current,limit,total).setRecords(rows);
    }

    /**
     * 解封前核对原截止时间，避免过期的管理操作误删同一主体的新封禁。
     *
     * @param subject 按实际身份归并的限流对象标识
     * @param blockedUntil 封禁截止时间戳，单位毫秒
     */
    public void unblock(String subject, long blockedUntil) {
        if (db.update("DELETE FROM engine_sftp_auth_state WHERE subject_key=? AND blocked_until_ms=? AND blocked_until_ms>?",
                subject,blockedUntil,clock.getAsLong()) != 1) throw new IllegalStateException("该封禁已到期或发生变化，请刷新列表");
    }
}
