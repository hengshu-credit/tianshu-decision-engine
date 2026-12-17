package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.model.entity.RuleExternalApiConfig;
import org.springframework.stereotype.Component;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.ObjectProvider;

import java.math.BigDecimal;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.UUID;

/** 按接口限制调用速率和并发量，执行结束后释放占用的许可。 */
@Component
public class ExternalApiGuardRegistry {

    private final ExternalCallProperties properties;
    private final ExternalApiGuardDistributedStore distributedStore;
    private final LinkedHashMap<Long, GuardState> states = new LinkedHashMap<>(16, 0.75F, true);

    /**
     * 使用默认配置完成外数限流的初始化。
     *
     * @param properties 当前环境的配置项
     */
    public ExternalApiGuardRegistry(ExternalCallProperties properties) {
        this(properties, (ExternalApiGuardDistributedStore) null);
    }

    /**
     * 使用默认配置完成外数限流的初始化。
     *
     * @param properties 当前环境的配置项
     * @param storeProvider 存储提供方
     */
    @Autowired
    public ExternalApiGuardRegistry(ExternalCallProperties properties,
                                    ObjectProvider<ExternalApiGuardDistributedStore> storeProvider) {
        this(properties, storeProvider == null ? null : storeProvider.getIfAvailable());
    }

    /**
     * 初始化外数限流所需的协作组件。
     *
     * @param properties 当前环境的配置项
     * @param distributedStore 外数接口防护分布式存储组件
     */
    ExternalApiGuardRegistry(ExternalCallProperties properties,
                             ExternalApiGuardDistributedStore distributedStore) {
        this.properties = properties;
        this.distributedStore = distributedStore;
    }

    /**
     * 先检查接口访问配额再为本次请求分配许可。调用入口见 {@code ExternalApiInvokeService.doInvoke}。
     *
     * @param config 外数接口的请求与响应配置
     * @return 访问许可
     */
    public Permit acquire(RuleExternalApiConfig config) {
        if (config == null || config.getId() == null) {
            throw new IllegalArgumentException("API configuration id must not be null");
        }
        if (distributedStore != null) {
            return acquireDistributed(config);
        }
        GuardState state = state(config);
        if (!state.rateLimiter.tryAcquire()) {
            throw new RejectedException("API_RATE_LIMITED", "外数API请求超过QPS限制");
        }
        int configuredWait = config.getConcurrentWaitTimeoutMs() == null
                ? 0 : Math.max(0, config.getConcurrentWaitTimeoutMs());
        int remaining = RequestDeadlineContext.remainingMillis();
        int waitMillis = remaining == Integer.MAX_VALUE ? configuredWait : Math.min(configuredWait, remaining);
        boolean acquired;
        try {
            acquired = waitMillis > 0
                    ? state.semaphore.tryAcquire(waitMillis, TimeUnit.MILLISECONDS)
                    : state.semaphore.tryAcquire();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RejectedException("API_MAX_CONCURRENT", "等待外数API并发许可时被中断");
        }
        if (!acquired) {
            throw new RejectedException("API_MAX_CONCURRENT", "外数API达到最大并发数");
        }
        synchronized (state) {
            state.active++;
        }
        return new Permit(state);
    }

    /**
     * 从共享存储申请并发额度。供 {@code acquire} 使用。
     *
     * @param config 外数接口的请求与响应配置
     * @return 访问许可
     */
    private Permit acquireDistributed(RuleExternalApiConfig config) {
        GuardSettings settings = GuardSettings.from(config);
        int configuredWait = config.getConcurrentWaitTimeoutMs() == null
                ? 0 : Math.max(0, config.getConcurrentWaitTimeoutMs());
        int remaining = RequestDeadlineContext.remainingMillis();
        long waitMillis = remaining == Integer.MAX_VALUE
                ? configuredWait : Math.min(configuredWait, Math.max(0, remaining));
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMillis);
        String permitId = UUID.randomUUID().toString();
        while (true) {
            ExternalApiGuardDistributedStore.AcquireResult result;
            try {
                result = distributedStore.tryAcquire(config.getId(), settings.qps, settings.burst,
                        settings.maxConcurrent, leaseMillis(config), permitId);
            } catch (RedisExternalApiGuardStore.DistributedUnavailable e) {
                throw new RejectedException("API_GUARD_DISTRIBUTED_UNAVAILABLE", "外数API分布式流控不可用");
            }
            if (result == ExternalApiGuardDistributedStore.AcquireResult.ACQUIRED) {
                return new Permit(distributedStore, config.getId(), permitId);
            }
            if (waitMillis <= 0 || System.nanoTime() >= deadline) {
                throw new RejectedException(result == ExternalApiGuardDistributedStore.AcquireResult.RATE_LIMITED
                        ? "API_RATE_LIMITED" : "API_MAX_CONCURRENT",
                        result == ExternalApiGuardDistributedStore.AcquireResult.RATE_LIMITED
                                ? "外数API请求超过QPS限制" : "外数API达到最大并发数");
            }
            try {
                Thread.sleep(Math.min(10L, Math.max(1L,
                        TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()))));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RejectedException("API_MAX_CONCURRENT", "等待外数API并发许可时被中断");
            }
        }
    }

    /**
     * 计算占用许可的租约毫秒数。供 {@code acquireDistributed} 使用。
     *
     * @param config 外数接口的请求与响应配置
     * @return 占用许可的租约毫秒数
     */
    private long leaseMillis(RuleExternalApiConfig config) {
        int timeout = config.getTimeoutMs() == null ? 3000 : Math.max(1, config.getTimeoutMs());
        return Math.min(600_000L, Math.max(30_000L, timeout + 5_000L));
    }

    /**
     * 清理接口上次配置的限流状态。调用入口见 {@code invalidateTrial}。
     *
     * @param apiConfigId 外数接口配置主键
     */
    public synchronized void invalidate(Long apiConfigId) {
        if (apiConfigId == null) return;
        GuardState state = states.get(apiConfigId);
        if (state == null) return;
        synchronized (state) {
            if (state.active == 0) states.remove(apiConfigId);
            else state.retired = true;
        }
    }

    /**
     * 清理试算使用的独立额度。调用入口见 {@code ExternalApiInvokeService.cleanTrialResources}。
     *
     * @param id 目标记录主键
     * @throws IllegalArgumentException 只允许清理试运行内部身份
     */
    void invalidateTrial(Long id) {
        if (id == null || id >= 0) throw new IllegalArgumentException("只允许清理试运行内部身份");
        invalidate(id);
        if (distributedStore != null) distributedStore.invalidateTrial(id);
    }

    /**
     * 取得对应接口的访问限制状态。供 {@code acquire} 使用。
     *
     * @param config 外数接口的请求与响应配置
     * @return 限流状态
     */
    private synchronized GuardState state(RuleExternalApiConfig config) {
        GuardSettings settings = GuardSettings.from(config);
        GuardState existing = states.get(config.getId());
        if (existing != null && existing.settings.equals(settings) && !existing.retired) {
            return existing;
        }
        if (existing != null) {
            synchronized (existing) {
                existing.retired = true;
                if (existing.active == 0) states.remove(config.getId());
            }
        }
        evictIdleIfNeeded();
        GuardState created = new GuardState(settings);
        states.put(config.getId(), created);
        return created;
    }

    /** 在容量不足时回收空闲的限流记录。供 {@code state} 使用。 */
    private void evictIdleIfNeeded() {
        int max = Math.max(1, properties.getApiGuardRegistryMaxEntries());
        Iterator<Map.Entry<Long, GuardState>> iterator = states.entrySet().iterator();
        while (states.size() >= max && iterator.hasNext()) {
            GuardState candidate = iterator.next().getValue();
            synchronized (candidate) {
                if (candidate.active == 0) iterator.remove();
            }
        }
        if (states.size() >= max) {
            throw new RejectedException("API_GUARD_REGISTRY_FULL", "外数API流控注册表已满");
        }
    }

    /**
     * 统计已登记的接口限流状态。
     *
     * @return 已登记的接口限流状态
     */
    synchronized int size() {
        return states.size();
    }

    /** 记录一次成功申请的并发许可，使用结束后应释放。 */
    public static final class Permit implements AutoCloseable {
        private GuardState state;
        private final ExternalApiGuardDistributedStore distributedStore;
        private final Long apiConfigId;
        private final String permitId;

        /**
         * 构造许可，供外数限流使用。
         *
         * @param state 限流状态
         */
        private Permit(GuardState state) {
            this.state = state;
            this.distributedStore = null;
            this.apiConfigId = null;
            this.permitId = null;
        }

        /**
         * 构造许可，供外数限流使用。
         *
         * @param distributedStore 外数接口防护分布式存储组件
         * @param apiConfigId 外数接口配置主键
         * @param permitId 许可主键
         */
        private Permit(ExternalApiGuardDistributedStore distributedStore, Long apiConfigId,
                       String permitId) {
            this.state = null;
            this.distributedStore = distributedStore;
            this.apiConfigId = apiConfigId;
            this.permitId = permitId;
        }

        /** 释放本次调用取得的并发许可。 */
        @Override
        public void close() {
            GuardState current = state;
            if (current != null) {
                state = null;
                current.semaphore.release();
                synchronized (current) {
                    if (current.active > 0) current.active--;
                }
                return;
            }
            if (distributedStore != null) {
                try {
                    distributedStore.release(apiConfigId, permitId);
                } catch (RuntimeException ignored) {
                    // The lease has a bounded TTL; release failure must not hide the request result.
                }
            }
        }
    }

    /** 在外数限流过程中报告已拒绝的问题，供调用方识别失败原因。 */
    public static class RejectedException extends IllegalStateException {
        private final String code;

        /**
         * 保留失败原因和相关上下文，供调用方识别异常并决定后续处理方式。
         *
         * @param code 业务编码
         * @param message 返回或记录的提示信息
         */
        RejectedException(String code, String message) {
            super(message);
            this.code = code;
        }

        /**
         * 读取编码。
         *
         * @return 业务编码
         */
        public String getCode() {
            return code;
        }
    }

    /** 外数限流使用的限流状态。 */
    private static final class GuardState {
        private final GuardSettings settings;
        private final TokenBucket rateLimiter;
        private final Semaphore semaphore;
        private int active;
        private boolean retired;

        /**
         * 构造限流状态，供外数限流使用。
         *
         * @param settings 限流策略
         */
        private GuardState(GuardSettings settings) {
            this.settings = settings;
            this.rateLimiter = new TokenBucket(settings.qps, settings.burst);
            this.semaphore = new Semaphore(settings.maxConcurrent, true);
        }
    }

    /** 外数限流使用的限流策略。 */
    private static final class GuardSettings {
        private final double qps;
        private final int burst;
        private final int maxConcurrent;

        /**
         * 构造限流策略，供外数限流使用。
         *
         * @param qps QPS
         * @param burst 突发
         * @param maxConcurrent 最大并发
         */
        private GuardSettings(double qps, int burst, int maxConcurrent) {
            this.qps = qps;
            this.burst = burst;
            this.maxConcurrent = maxConcurrent;
        }

        /**
         * 从接口配置解析速率和并发限制。
         *
         * @param config 外数接口的请求与响应配置
         * @return 限流策略
         */
        private static GuardSettings from(RuleExternalApiConfig config) {
            BigDecimal configuredQps = config.getQpsLimit();
            double qps = configuredQps == null || configuredQps.signum() <= 0
                    ? 0D : configuredQps.doubleValue();
            int burst = qps <= 0 ? Integer.MAX_VALUE : (config.getBurstCapacity() == null
                    ? Math.max(1, (int) Math.ceil(qps)) : Math.max(1, config.getBurstCapacity()));
            int maxConcurrent = config.getMaxConcurrent() == null ? 50 : Math.max(1, config.getMaxConcurrent());
            return new GuardSettings(qps, burst, maxConcurrent);
        }

        /**
         * 判断两个对象在当前比较规则下是否相同。
         *
         * @param other 另一方
         * @return 两个对象是否相等
         */
        @Override
        public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof GuardSettings)) return false;
            GuardSettings that = (GuardSettings) other;
            return Double.compare(qps, that.qps) == 0 && burst == that.burst
                    && maxConcurrent == that.maxConcurrent;
        }

        /**
         * 计算与相等性判断一致的散列值。
         *
         * @return 用于散列集合的哈希值
         */
        @Override
        public int hashCode() {
            long qpsBits = Double.doubleToLongBits(qps);
            int result = (int) (qpsBits ^ (qpsBits >>> 32));
            result = 31 * result + burst;
            return 31 * result + maxConcurrent;
        }
    }

    /** 记录接口当前可以使用的访问额度及补充时点。 */
    private static final class TokenBucket {
        private final double qps;
        private final double capacity;
        private double tokens;
        private long lastNanos;

        /**
         * 构造令牌桶，供外数限流使用。
         *
         * @param qps QPS
         * @param capacity 容量
         */
        private TokenBucket(double qps, int capacity) {
            this.qps = qps;
            this.capacity = capacity;
            this.tokens = capacity;
            this.lastNanos = System.nanoTime();
        }

        /**
         * 按令牌桶当前可用额度决定是否放行。
         *
         * @return 本次操作是否成功
         */
        private synchronized boolean tryAcquire() {
            if (qps <= 0D) return true;
            long now = System.nanoTime();
            tokens = Math.min(capacity, tokens + (now - lastNanos) / 1_000_000_000D * qps);
            lastNanos = now;
            if (tokens < 1D) return false;
            tokens -= 1D;
            return true;
        }
    }
}
