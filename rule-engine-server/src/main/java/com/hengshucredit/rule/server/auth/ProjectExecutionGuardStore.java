package com.hengshucredit.rule.server.auth;

/** 按鉴权主键实施跨实例执行保护。申请、续期与释放按 permitId 原子执行，Redis 不可用时抛出 {@link DistributedUnavailable}，调用方不得静默退回本机限流。 */
public interface ProjectExecutionGuardStore {

    /**
     * 原子检查速率与并发上限，通过后登记本次执行许可。
     *
     * @param authId 鉴权配置主键
     * @param policy 当前鉴权配置的速率、并发和超时策略
     * @param permitId 本次执行许可的唯一标识
     * @return 是否获准执行、拒绝原因和续期所需时限
     */
    AcquireResult acquire(Long authId, ProjectAccessPolicy policy, String permitId);

    /**
     * 仅更新仍有效的同一执行许可，延长后的有效期受最终截止时间限制。
     *
     * @param authId 鉴权配置主键
     * @param permitId 本次执行许可的唯一标识
     * @param leaseMillis 每次续租的有效毫秒数
     * @param hardExpiryMillis 许可最终失效的毫秒时间戳，续租不得超过此时刻
     * @return 当前许可成功续期时为 true
     */
    boolean renew(Long authId, String permitId, long leaseMillis, long hardExpiryMillis);

    /**
     * 归还指定执行名额，重复调用不得删除其他持有者的许可。
     *
     * @param authId 鉴权配置主键
     * @param permitId 本次执行许可的唯一标识
     * @return 实际释放了对应许可时为 true
     */
    boolean release(Long authId, String permitId);

    /** 共享执行保护的一次准入判定，获准时附带续租所需的期限。 */
    final class AcquireResult {
        private final boolean allowed;
        private final ProjectExecutionGuard.Reason reason;
        private final long leaseMillis;
        private final long hardExpiryMillis;

        /**
         * 构造许可决定并记录相应的拒绝原因或租约参数。
         *
         * @param allowed 是否已取得许可
         * @param reason 限制执行的具体原因
         * @param leaseMillis 每次续租的有效毫秒数
         * @param hardExpiryMillis 许可最终失效的毫秒时间戳，续租不得超过此时刻
         */
        private AcquireResult(boolean allowed, ProjectExecutionGuard.Reason reason,
                              long leaseMillis, long hardExpiryMillis) {
            this.allowed = allowed;
            this.reason = reason;
            this.leaseMillis = leaseMillis;
            this.hardExpiryMillis = hardExpiryMillis;
        }

        /**
         * 生成准入成功结果，供持有方安排续期。
         *
         * @param leaseMillis 每次续租的有效毫秒数
         * @param hardExpiryMillis 许可最终失效的毫秒时间戳，续租不得超过此时刻
         * @return 带租约信息且无拒绝原因的判定
         */
        public static AcquireResult allowed(long leaseMillis, long hardExpiryMillis) {
            return new AcquireResult(true, null, leaseMillis, hardExpiryMillis);
        }

        /**
         * 生成拒绝判定，调用方无需创建续期任务。
         *
         * @param reason 限制执行的具体原因
         * @return 携带拒绝原因且租约为零的判定
         */
        public static AcquireResult rejected(ProjectExecutionGuard.Reason reason) {
            return new AcquireResult(false, reason, 0L, 0L);
        }

        /**
         * 判断能否继续业务执行。
         *
         * @return 共享存储已允许本次申请时为 true
         */
        public boolean isAllowed() { return allowed; }
        /**
         * 查看共享存储返回的拒绝类别。
         *
         * @return 限制原因，已放行时为空
         */
        public ProjectExecutionGuard.Reason getReason() { return reason; }
        /**
         * 获取计算续租周期所需的时长。
         *
         * @return 租约有效毫秒数，零表示无需续期
         */
        public long getLeaseMillis() { return leaseMillis; }
        /**
         * 查询不断续期时仍须遵守的最终时限。
         *
         * @return 共享存储返回的最晚到期时间戳，单位为毫秒
         */
        public long getHardExpiryMillis() { return hardExpiryMillis; }
    }

    /** Redis 连接、脚本执行或返回值异常时报告执行保护存储不可用。 */
    class DistributedUnavailable extends RuntimeException {
        /**
         * 记录影响分布式准入判定的原始故障。
         *
         * @param cause 连接、脚本或结果解析异常
         */
        public DistributedUnavailable(Throwable cause) {
            super("分布式执行保护存储不可用", cause);
        }
    }
}
