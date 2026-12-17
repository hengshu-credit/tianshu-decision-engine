package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.model.entity.RuleExternalApiConfig;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.LongSupplier;
import java.util.LinkedHashMap;

/** 跟踪外数接口的失败和恢复状态，控制熔断期间的放行和探测。 */
@Component
public class ExternalApiCircuitBreakerRegistry {

    private final ExternalCallProperties properties;
    private final LongSupplier currentTimeMillis;
    private final ExternalApiCircuitBreakerDistributedStore distributedStore;
    private final LinkedHashMap<Long, CircuitState> states = new LinkedHashMap<>(16, 0.75F, true);

    /**
     * 使用默认配置完成外数熔断策略的初始化。
     *
     * @param properties 当前环境的配置项
     */
    public ExternalApiCircuitBreakerRegistry(ExternalCallProperties properties) {
        this(properties, System::currentTimeMillis,
                (ExternalApiCircuitBreakerDistributedStore) null);
    }

    /**
     * 使用默认配置完成外数熔断策略的初始化。
     *
     * @param properties 当前环境的配置项
     * @param currentTimeMillis 当前时间毫秒
     */
    ExternalApiCircuitBreakerRegistry(ExternalCallProperties properties, LongSupplier currentTimeMillis) {
        this(properties, currentTimeMillis, null);
    }

    /**
     * 使用默认配置完成外数熔断策略的初始化。
     *
     * @param properties 当前环境的配置项
     * @param storeProvider 存储提供方
     */
    @Autowired
    public ExternalApiCircuitBreakerRegistry(ExternalCallProperties properties,
                                             ObjectProvider<ExternalApiCircuitBreakerDistributedStore> storeProvider) {
        this(properties, System::currentTimeMillis,
                storeProvider == null ? null : storeProvider.getIfAvailable());
    }

    /**
     * 初始化外数熔断策略所需的协作组件。
     *
     * @param properties 当前环境的配置项
     * @param currentTimeMillis 当前时间毫秒
     * @param distributedStore 外数接口熔断器分布式存储组件
     */
    ExternalApiCircuitBreakerRegistry(ExternalCallProperties properties, LongSupplier currentTimeMillis,
                                      ExternalApiCircuitBreakerDistributedStore distributedStore) {
        this.properties = properties;
        this.currentTimeMillis = currentTimeMillis;
        this.distributedStore = distributedStore;
    }

    /**
     * 根据熔断状态决定本次请求能否发送。调用入口见 {@code ExternalApiInvokeService.doInvoke}。
     *
     * @param config 外数接口的请求与响应配置
     * @return 需要反馈调用结果的熔断许可
     */
    public CircuitPermit acquire(RuleExternalApiConfig config) {
        if (config == null || config.getId() == null
                || Integer.valueOf(0).equals(config.getCircuitBreakerEnabled())) {
            return CircuitPermit.disabled();
        }
        if (distributedStore != null) {
            CircuitSettings settings = CircuitSettings.from(config);
            ExternalApiCircuitBreakerDistributedStore.AcquireResult result;
            try {
                result = distributedStore.acquire(config.getId(), settings.failureRate, settings.minCalls,
                        settings.windowSize, settings.openSeconds, settings.halfOpenCalls);
            } catch (RedisExternalApiCircuitBreakerStore.DistributedUnavailable e) {
                throw new OpenException("UNAVAILABLE");
            }
            if (result == ExternalApiCircuitBreakerDistributedStore.AcquireResult.OPEN) {
                throw new OpenException("OPEN");
            }
            return CircuitPermit.distributed(distributedStore, config.getId(),
                    result == ExternalApiCircuitBreakerDistributedStore.AcquireResult.HALF_OPEN,
                    settings, currentTimeMillis);
        }
        CircuitState state = state(config);
        return state.acquire(currentTimeMillis.getAsLong());
    }

    /**
     * 清除接口的旧熔断记录。调用入口见 {@code invalidateTrial}。
     *
     * @param apiConfigId 外数接口配置主键
     */
    public synchronized void invalidate(Long apiConfigId) {
        if (apiConfigId != null) states.remove(apiConfigId);
    }

    /**
     * 清理试算独立使用的熔断状态。调用入口见 {@code ExternalApiInvokeService.cleanTrialResources}。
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
     * 汇总接口当前熔断情况。
     *
     * @return 接口当前熔断情况
     */
    public synchronized Map<String, Object> snapshot() {
        int open = 0;
        int halfOpen = 0;
        int closed = 0;
        for (CircuitState value : states.values()) {
            if ("OPEN".equals(value.state)) open++;
            else if ("HALF_OPEN".equals(value.state)) halfOpen++;
            else closed++;
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("registeredApis", states.size());
        result.put("open", open);
        result.put("halfOpen", halfOpen);
        result.put("closed", closed);
        return result;
    }

    /**
     * 查找当前接口关联的熔断状态。供 {@code acquire} 使用。
     *
     * @param config 外数接口的请求与响应配置
     * @return 熔断状态
     */
    private synchronized CircuitState state(RuleExternalApiConfig config) {
        CircuitSettings settings = CircuitSettings.from(config);
        CircuitState existing = states.get(config.getId());
        if (existing != null && existing.settings.equals(settings)) return existing;
        if (states.size() >= Math.max(1, properties.getApiGuardRegistryMaxEntries())) {
            Iterator<Map.Entry<Long, CircuitState>> iterator = states.entrySet().iterator();
            if (iterator.hasNext()) {
                iterator.next();
                iterator.remove();
            }
        }
        CircuitState created = new CircuitState(settings, currentTimeMillis);
        states.put(config.getId(), created);
        return created;
    }

    /** 标记一次已获熔断器许可的调用，用于反馈本次请求结果。 */
    public static final class CircuitPermit {
        private CircuitState state;
        private final boolean halfOpen;
        private final LongSupplier currentTimeMillis;
        private final ExternalApiCircuitBreakerDistributedStore distributedStore;
        private final Long apiConfigId;
        private final CircuitSettings settings;

        /**
         * 构造熔断许可，供外数熔断策略使用。
         *
         * @param state 熔断状态
         * @param halfOpen 是否半开打开
         * @param currentTimeMillis 当前时间毫秒
         */
        private CircuitPermit(CircuitState state, boolean halfOpen, LongSupplier currentTimeMillis) {
            this(state, halfOpen, currentTimeMillis, null, null, null);
        }

        /**
         * 构造熔断许可，供外数熔断策略使用。
         *
         * @param state 熔断状态
         * @param halfOpen 是否半开打开
         * @param currentTimeMillis 当前时间毫秒
         * @param distributedStore 外数接口熔断器分布式存储组件
         * @param apiConfigId 外数接口配置主键
         * @param settings 熔断设置
         */
        private CircuitPermit(CircuitState state, boolean halfOpen, LongSupplier currentTimeMillis,
                              ExternalApiCircuitBreakerDistributedStore distributedStore,
                              Long apiConfigId, CircuitSettings settings) {
            this.state = state;
            this.halfOpen = halfOpen;
            this.currentTimeMillis = currentTimeMillis;
            this.distributedStore = distributedStore;
            this.apiConfigId = apiConfigId;
            this.settings = settings;
        }

        /**
         * 在未启用熔断时创建可直接完成的许可。
         *
         * @return 熔断许可
         */
        private static CircuitPermit disabled() {
            return new CircuitPermit(null, false, System::currentTimeMillis);
        }

        /**
         * 为共享熔断状态建立本次调用许可。
         *
         * @param store 存储
         * @param apiConfigId 外数接口配置主键
         * @param halfOpen 是否半开打开
         * @param settings 熔断设置
         * @param clock 时钟
         * @return 熔断许可
         */
        private static CircuitPermit distributed(ExternalApiCircuitBreakerDistributedStore store,
                                                 Long apiConfigId, boolean halfOpen,
                                                 CircuitSettings settings, LongSupplier clock) {
            return new CircuitPermit(null, halfOpen, clock, store, apiConfigId, settings);
        }

        /** 把本次调用成功反馈给熔断器。 */
        public void success() {
            complete(true);
        }

        /** 记录失败以便评估后续请求是否应被阻断。 */
        public void failure() {
            complete(false);
        }

        /**
         * 读取本次调用所处的熔断状态。
         *
         * @return 本次调用所处的熔断状态
         */
        public String getState() {
            if (state == null) {
                return distributedStore == null ? "DISABLED" : (halfOpen ? "HALF_OPEN" : "CLOSED");
            }
            return halfOpen ? "HALF_OPEN" : "CLOSED";
        }

        /**
         * 根据本次调用结论更新熔断状态。
         *
         * @param success 本次处理是否成功
         */
        private void complete(boolean success) {
            CircuitState current = state;
            if (current == null && distributedStore == null) return;
            state = null;
            if (distributedStore != null) {
                try {
                    distributedStore.record(apiConfigId, halfOpen, success, settings.failureRate,
                            settings.minCalls, settings.windowSize, settings.openSeconds,
                            settings.halfOpenCalls);
                } catch (RuntimeException ignored) {
                    // The next acquire fails closed if Redis remains unavailable; do not turn a
                    // successful provider response into an unrelated circuit error.
                }
                return;
            }
            current.record(success, halfOpen, currentTimeMillis.getAsLong());
        }
    }

    /** 在外数熔断策略过程中报告打开问题，供调用方识别失败原因。 */
    public static class OpenException extends IllegalStateException {
        private final String state;

        /**
         * 保留失败原因和相关上下文，供调用方识别异常并决定后续处理方式。
         *
         * @param state 当前处理状态
         */
        OpenException(String state) {
            super("外数API熔断器处于" + state + "状态");
            this.state = state;
        }

        /**
         * 读取本次调用所处的熔断状态。
         *
         * @return 本次调用所处的熔断状态
         */
        public String getState() {
            return state;
        }
    }

    /** 外数熔断策略使用的熔断状态。 */
    private static final class CircuitState {
        private final CircuitSettings settings;
        private final LongSupplier currentTimeMillis;
        private final Deque<Boolean> outcomes = new ArrayDeque<>();
        private String state = "CLOSED";
        private long openUntil;
        private int halfOpenInFlight;
        private int halfOpenSuccesses;

        /**
         * 构造熔断状态，供外数熔断策略使用。
         *
         * @param settings 熔断设置
         * @param currentTimeMillis 当前时间毫秒
         */
        private CircuitState(CircuitSettings settings, LongSupplier currentTimeMillis) {
            this.settings = settings;
            this.currentTimeMillis = currentTimeMillis;
        }

        /**
         * 根据熔断状态决定本次请求能否发送。
         *
         * @param now 判断时效所使用的当前时间
         * @return 需要反馈调用结果的熔断许可
         */
        private synchronized CircuitPermit acquire(long now) {
            if ("OPEN".equals(state)) {
                if (now < openUntil) throw new OpenException("OPEN");
                state = "HALF_OPEN";
                halfOpenInFlight = 0;
                halfOpenSuccesses = 0;
            }
            if ("HALF_OPEN".equals(state)) {
                if (halfOpenInFlight >= settings.halfOpenCalls) throw new OpenException("HALF_OPEN");
                halfOpenInFlight++;
                return new CircuitPermit(this, true, currentTimeMillis);
            }
            return new CircuitPermit(this, false, currentTimeMillis);
        }

        /**
         * 按调用结果更新熔断计数器。
         *
         * @param success 本次处理是否成功
         * @param halfOpen 是否半开打开
         * @param now 判断时效所使用的当前时间
         */
        private synchronized void record(boolean success, boolean halfOpen, long now) {
            if (halfOpen) {
                if (halfOpenInFlight > 0) halfOpenInFlight--;
                if (!success) {
                    open(now);
                } else if (++halfOpenSuccesses >= settings.halfOpenCalls) {
                    close();
                }
                return;
            }
            if (!"CLOSED".equals(state)) return;
            outcomes.addLast(success);
            while (outcomes.size() > settings.windowSize) outcomes.removeFirst();
            if (outcomes.size() < settings.minCalls) return;
            int failures = 0;
            for (Boolean outcome : outcomes) if (!outcome) failures++;
            if (failures * 100D / outcomes.size() >= settings.failureRate) open(now);
        }

        /**
         * 打开外数熔断策略。
         *
         * @param now 判断时效所使用的当前时间
         */
        private void open(long now) {
            state = "OPEN";
            openUntil = now + settings.openSeconds * 1000L;
            halfOpenInFlight = 0;
            halfOpenSuccesses = 0;
        }

        /** 结束外数熔断策略的使用，释放本次调用占用的资源。 */
        private void close() {
            state = "CLOSED";
            outcomes.clear();
            halfOpenInFlight = 0;
            halfOpenSuccesses = 0;
        }
    }

    /** 外数熔断策略使用的熔断设置。 */
    private static final class CircuitSettings {
        private final int failureRate;
        private final int minCalls;
        private final int windowSize;
        private final int openSeconds;
        private final int halfOpenCalls;

        /**
         * 构造熔断设置，供外数熔断策略使用。
         *
         * @param failureRate 失败频率
         * @param minCalls 最小调用
         * @param windowSize 窗口大小
         * @param openSeconds 打开，单位为秒
         * @param halfOpenCalls 半开打开调用
         */
        private CircuitSettings(int failureRate, int minCalls, int windowSize,
                                int openSeconds, int halfOpenCalls) {
            this.failureRate = failureRate;
            this.minCalls = minCalls;
            this.windowSize = windowSize;
            this.openSeconds = openSeconds;
            this.halfOpenCalls = halfOpenCalls;
        }

        /**
         * 从接口配置提取熔断阈值和恢复参数。
         *
         * @param config 外数接口的请求与响应配置
         * @return 熔断设置
         */
        private static CircuitSettings from(RuleExternalApiConfig config) {
            int minCalls = value(config.getCircuitMinCalls(), 20);
            return new CircuitSettings(value(config.getCircuitFailureRate(), 50), minCalls,
                    Math.max(minCalls, value(config.getCircuitWindowSize(), 50)),
                    value(config.getCircuitOpenSeconds(), 10), value(config.getCircuitHalfOpenCalls(), 5));
        }

        /**
         * 读取当前字段的值。
         *
         * @param value 待处理的数值
         * @param defaultValue 未指定时采用的默认值
         * @return 当前字段的值
         */
        private static int value(Integer value, int defaultValue) {
            return value == null ? defaultValue : Math.max(1, value);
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
            if (!(other instanceof CircuitSettings)) return false;
            CircuitSettings that = (CircuitSettings) other;
            return failureRate == that.failureRate && minCalls == that.minCalls
                    && windowSize == that.windowSize && openSeconds == that.openSeconds
                    && halfOpenCalls == that.halfOpenCalls;
        }

        /**
         * 计算与相等性判断一致的散列值。
         *
         * @return 用于散列集合的哈希值
         */
        @Override
        public int hashCode() {
            int result = failureRate;
            result = 31 * result + minCalls;
            result = 31 * result + windowSize;
            result = 31 * result + openSeconds;
            return 31 * result + halfOpenCalls;
        }
    }
}
