package com.hengshucredit.rule.server.auth;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.function.LongSupplier;
import java.util.UUID;

/** 按鉴权配置限制请求速率和在途数量。启用共享存储后以分布式判定为准，取得的许可须在执行结束时关闭。 */
@Component
public class ProjectExecutionGuard {
    private final int maxEntries;
    private final LongSupplier nanoTime;
    private final LinkedHashMap<Long, State> states = new LinkedHashMap<>(16, 0.75f, true);

    private static final ScheduledExecutorService RENEW_EXECUTOR =
            Executors.newScheduledThreadPool(
                    Math.max(2, Math.min(8, Runtime.getRuntime().availableProcessors() / 2)),
                    new RenewThreadFactory());
    private final ProjectExecutionGuardStore distributedStore;

    /**
     * 从鉴权配置读取本地容量，并绑定多实例执行保护存储。
     *
     * @param properties 项目鉴权配置
     * @param distributedStore 跨服务实例共享的执行保护存储
     */
    @Autowired
    public ProjectExecutionGuard(ProjectAuthProperties properties,
                                 ProjectExecutionGuardStore distributedStore) {
        this(properties.getGuardRegistryMaxEntries(), System::nanoTime, distributedStore);
    }

    /**
     * 创建仅使用进程内令牌桶和并发许可的执行保护器。
     *
     * @param maxEntries 本地最多保留的鉴权状态数，须大于零
     * @param nanoTime 计算令牌补充时间的单调纳秒时钟
     */
    public ProjectExecutionGuard(int maxEntries, LongSupplier nanoTime) {
        this(maxEntries, nanoTime, null);
    }

    /**
     * 设置注册表容量和计时时钟，提供共享存储时以其准入判定为准。
     *
     * @param maxEntries 本地最多保留的鉴权状态数，须大于零
     * @param nanoTime 计算令牌补充时间的单调纳秒时钟
     * @param distributedStore 跨服务实例共享的执行保护存储
     */
    public ProjectExecutionGuard(int maxEntries, LongSupplier nanoTime,
                                 ProjectExecutionGuardStore distributedStore) {
        if (maxEntries <= 0) throw new IllegalArgumentException("guard registry maxEntries 必须大于 0");
        this.maxEntries = maxEntries;
        this.nanoTime = nanoTime;
        this.distributedStore = distributedStore;
    }

    /**
     * 校验策略后申请执行名额，拒绝时抛出带原因的异常，共享存储故障时不会降级放行。
     *
     * @param authId 鉴权配置主键
     * @param policy 当前鉴权配置的速率、并发和超时策略
     * @return 本次执行独占的许可，使用结束须调用 close
     */
    public Permit acquire(Long authId, ProjectAccessPolicy policy) {
        if (authId == null) throw new IllegalArgumentException("authId 不能为空");
        ProjectAccessPolicy effective = policy == null ? new ProjectAccessPolicy() : policy;
        effective.validate();
        if (distributedStore != null) {
            String permitId = UUID.randomUUID().toString();
            ProjectExecutionGuardStore.AcquireResult result;
            try {
                result = distributedStore.acquire(authId, effective, permitId);
            } catch (ProjectExecutionGuardStore.DistributedUnavailable e) {
                throw new Rejected(Reason.DISTRIBUTED_UNAVAILABLE, e);
            }
            if (result == null || !result.isAllowed()) {
                throw new Rejected(result == null || result.getReason() == null
                        ? Reason.DISTRIBUTED_UNAVAILABLE : result.getReason());
            }
            return new Permit(distributedStore, authId, permitId,
                    result.getLeaseMillis(), result.getHardExpiryMillis());
        }
        State state = state(authId, effective);
        if (!state.tryToken(nanoTime.getAsLong())) throw new Rejected(Reason.RATE_LIMITED);
        if (!state.tryConcurrent()) throw new Rejected(Reason.CONCURRENT_LIMITED);
        return new Permit(state);
    }

    /**
     * 读取本地注册表的占用情况。
     *
     * @return 当前保存的鉴权状态数量
     */
    synchronized int registrySize() {
        return states.size();
    }

    /**
     * 按凭据和策略指纹复用本地状态，空间不足时尝试移除空闲记录。
     *
     * @param authId 鉴权配置主键
     * @param policy 当前鉴权配置的速率、并发和超时策略
     * @return 可申请令牌和并发名额的本地状态，无法腾出空间时拒绝
     */
    private synchronized State state(Long authId, ProjectAccessPolicy policy) {
        String fingerprint = fingerprint(policy);
        State state = states.get(authId);
        if (state != null && state.fingerprint.equals(fingerprint)) return state;
        if (state != null && state.active.get() == 0) states.remove(authId);
        if (!states.containsKey(authId) && states.size() >= maxEntries) evictInactive();
        if (states.size() >= maxEntries) throw new Rejected(Reason.REGISTRY_FULL);
        state = new State(fingerprint, policy, nanoTime.getAsLong());
        states.put(authId, state);
        return state;
    }

    /** 从本地注册表中移除首个没有在途请求的条目，所有条目繁忙时保持原样。 */
    private void evictInactive() {
        Iterator<Map.Entry<Long, State>> iterator = states.entrySet().iterator();
        while (iterator.hasNext()) {
            if (iterator.next().getValue().active.get() == 0) {
                iterator.remove();
                return;
            }
        }
    }

    /**
     * 为速率、突发、并发和超时配置生成比较值。
     *
     * @param policy 当前鉴权配置的速率、并发和超时策略
     * @return 用于判断本地状态能否复用的策略指纹
     */
    private String fingerprint(ProjectAccessPolicy policy) {
        return policy.getQps() + ":" + policy.getBurst() + ":" + policy.getMaxConcurrent()
                + ":" + policy.getRequestTimeoutMs();
    }

    /** 执行准入失败的原因，用于区分速率、并发、注册表容量与共享存储故障。 */
    public enum Reason { RATE_LIMITED, CONCURRENT_LIMITED, REGISTRY_FULL, DISTRIBUTED_UNAVAILABLE }

    /** 执行保护拒绝请求时携带的异常，调用方通过原因枚举选择响应与重试策略。 */
    public static class Rejected extends RuntimeException {
        private final Reason reason;

        /**
         * 记录准入策略拒绝请求的原因。
         *
         * @param reason 本次准入失败的分类
         */
        private Rejected(Reason reason) {
            super(reason.name());
            this.reason = reason;
        }

        /**
         * 保留执行保护失败的原始异常和拒绝分类。
         *
         * @param reason 本次准入失败的分类
         * @param cause 共享存储异常等底层原因
         */
        private Rejected(Reason reason, Throwable cause) {
            super(reason.name(), cause);
            this.reason = reason;
        }

        /**
         * 读取此次执行未能进入的原因。
         *
         * @return 供入口分类处理的拒绝枚举
         */
        public Reason getReason() { return reason; }
    }

    /** 一次执行持有的名额。分布式模式下按租约续期，任务完成或异常退出后由持有人关闭。 */
    public static class Permit implements AutoCloseable {
        private final State state;
        private final ProjectExecutionGuardStore distributedStore;
        private final Long authId;
        private final String permitId;
        private final Thread ownerThread;
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private final AtomicBoolean lost = new AtomicBoolean(false);
        private final Object lifecycle = new Object();
        private final ScheduledFuture<?> renewTask;

        /**
         * 包装已经取得的本地并发许可，不启动远程续租。
         *
         * @param state 需在关闭时归还名额的本地状态
         */
        private Permit(State state) {
            this.state = state;
            this.distributedStore = null;
            this.authId = null;
            this.permitId = null;
            this.ownerThread = null;
            this.renewTask = null;
        }

        /**
         * 绑定当前执行线程并为有时限的分布式许可调度续租，续租失败时标记租约丢失。
         *
         * @param distributedStore 跨服务实例共享的执行保护存储
         * @param authId 鉴权配置主键
         * @param permitId 本次执行许可的唯一标识
         * @param leaseMillis 每次续租的有效毫秒数
         * @param hardExpiryMillis 许可最终失效的毫秒时间戳，续租不得超过此时刻
         */
        private Permit(ProjectExecutionGuardStore distributedStore, Long authId, String permitId,
                       long leaseMillis, long hardExpiryMillis) {
            this.state = null;
            this.distributedStore = distributedStore;
            this.authId = authId;
            this.permitId = permitId;
            this.ownerThread = Thread.currentThread();
            long period = Math.max(250L, Math.max(1L, leaseMillis) / 3L);
            this.renewTask = distributedStore == null || leaseMillis <= 0L
                    ? null : RENEW_EXECUTOR.scheduleAtFixedRate(() -> {
                        if (closed.get()) return;
                        try {
                            if (!distributedStore.renew(authId, permitId, leaseMillis, hardExpiryMillis)) {
                                markLost();
                            }
                        } catch (RuntimeException ignored) {
                            markLost();
                        }
                    }, period, period, java.util.concurrent.TimeUnit.MILLISECONDS);
        }

        /** 只释放一次许可，先停止续租再归还本地或分布式名额。存储不可用时由租约到期回收。 */
        @Override
        public void close() {
            synchronized (lifecycle) {
                if (!closed.compareAndSet(false, true)) return;
            }
            if (renewTask != null) renewTask.cancel(false);
            if (distributedStore != null) {
                try {
                    distributedStore.release(authId, permitId);
                } catch (ProjectExecutionGuardStore.DistributedUnavailable ignored) {
                    // 释放按 permitId 幂等；Redis 恢复后租约自动过期。
                }
            } else if (state != null) {
                state.release();
            }
        }

        /** 只在首次确认未关闭的许可丢失时通知持有线程中断，避免继续占用执行资源。 */
        private void markLost() {
            synchronized (lifecycle) {
                if (closed.get() || !lost.compareAndSet(false, true)) return;
                // 让正在阻塞的 Servlet/开放执行线程尽快结束；规则代码若继续计算，
                // 也不能再续租该 permit，Redis 侧会在有界租约后自动回收。
                Thread owner = ownerThread;
                if (owner != null && owner != Thread.currentThread()) owner.interrupt();
            }
        }
    }

    /** 为分布式许可续租创建独立的后台守护线程。 */
    private static final class RenewThreadFactory implements ThreadFactory {
        /**
         * 创建带固定名称的续租线程，交由调度器启动。
         *
         * @param runnable 负责许可续期的任务
         * @return 尚未启动的守护线程
         */
        @Override
        public Thread newThread(Runnable runnable) {
            Thread thread = new Thread(runnable, "rule-auth-guard-renew");
            thread.setDaemon(true);
            return thread;
        }
    }

    /** 单项凭据的进程内执行状态，合并管理令牌余额、补充时刻、并发信号量和活动计数。 */
    private static class State {
        private final String fingerprint;
        private final int qps;
        private final int burst;
        private final Semaphore semaphore;
        private final AtomicInteger active = new AtomicInteger();
        private double tokens;
        private long lastRefill;

        /**
         * 按策略初始化满额令牌桶，仅在配置并发上限时建立信号量。
         *
         * @param fingerprint 用于校验状态能否复用的策略指纹
         * @param policy 当前鉴权配置的速率、并发和超时策略
         * @param now 初始补充时刻，单位为纳秒
         */
        private State(String fingerprint, ProjectAccessPolicy policy, long now) {
            this.fingerprint = fingerprint;
            this.qps = policy.getQps();
            this.burst = policy.getBurst();
            this.tokens = qps <= 0 ? 0 : burst;
            this.lastRefill = now;
            this.semaphore = policy.getMaxConcurrent() <= 0 ? null : new Semaphore(policy.getMaxConcurrent());
        }

        /**
         * 按经过时间补充令牌并尝试消费一个，余额不超过突发容量。
         *
         * @param now 当前单调时钟的纳秒值
         * @return 未启用限速或已取得令牌时为 true
         */
        private synchronized boolean tryToken(long now) {
            if (qps <= 0) return true;
            long elapsed = Math.max(0L, now - lastRefill);
            tokens = Math.min(burst, tokens + elapsed / 1_000_000_000D * qps);
            lastRefill = now;
            if (tokens < 1D) return false;
            tokens -= 1D;
            return true;
        }

        /**
         * 非阻塞申请并发名额，成功后递增活动计数。
         *
         * @return 本次执行可以进入时为 true
         */
        private boolean tryConcurrent() {
            if (semaphore != null && !semaphore.tryAcquire()) return false;
            active.incrementAndGet();
            return true;
        }

        /** 在持有者退出时递减活动数并归还已分配的信号量许可。 */
        private void release() {
            active.decrementAndGet();
            if (semaphore != null) semaphore.release();
        }
    }
}
