package com.hengshucredit.rule.server.service;

import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.Arrays;

/** 通过Redis协调多个执行节点对同一外数接口的熔断状态。 */
@Component
public class RedisExternalApiCircuitBreakerStore implements ExternalApiCircuitBreakerDistributedStore {

    private static final DefaultRedisScript<Long> ACQUIRE = script(
            "redis/external-api-circuit-acquire.lua", Long.class);
    private static final DefaultRedisScript<Long> RECORD = script(
            "redis/external-api-circuit-record.lua", Long.class);
    private final StringRedisTemplate redisTemplate;

    /**
     * 初始化Redis外数接口熔断器所需的协作组件。
     *
     * @param redisTemplate Redis模板
     */
    public RedisExternalApiCircuitBreakerStore(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    /**
     * 按接口共享状态尝试取得熔断器许可。
     *
     * @param apiConfigId 外数接口配置主键
     * @param failureRate 失败频率
     * @param minCalls 最小调用
     * @param windowSize 窗口大小
     * @param openSeconds 打开，单位为秒
     * @param halfOpenCalls 半开打开调用
     * @return 获取结果
     */
    @Override
    public AcquireResult acquire(Long apiConfigId, int failureRate, int minCalls,
                                 int windowSize, int openSeconds, int halfOpenCalls) {
        try {
            Long result = redisTemplate.execute(ACQUIRE,
                    java.util.Collections.singletonList(key(apiConfigId, "state")),
                    Integer.toString(failureRate), Integer.toString(minCalls),
                    Integer.toString(windowSize), Integer.toString(openSeconds),
                    Integer.toString(halfOpenCalls));
            if (result == null) throw new DistributedUnavailable("Redis circuit acquire 返回为空");
            return result == 2L ? AcquireResult.HALF_OPEN
                    : result == 1L ? AcquireResult.CLOSED : AcquireResult.OPEN;
        } catch (DistributedUnavailable e) {
            throw e;
        } catch (RuntimeException e) {
            throw new DistributedUnavailable("Redis 外数 API 熔断器不可用", e);
        }
    }

    /**
     * 将一次请求结果记入共享熔断状态。
     *
     * @param apiConfigId 外数接口配置主键
     * @param halfOpen 是否半开打开
     * @param success 本次处理是否成功
     * @param failureRate 失败频率
     * @param minCalls 最小调用
     * @param windowSize 窗口大小
     * @param openSeconds 打开，单位为秒
     * @param halfOpenCalls 半开打开调用
     */
    @Override
    public void record(Long apiConfigId, boolean halfOpen, boolean success, int failureRate,
                       int minCalls, int windowSize, int openSeconds, int halfOpenCalls) {
        try {
            redisTemplate.execute(RECORD,
                    Arrays.asList(key(apiConfigId, "state"), key(apiConfigId, "outcomes")),
                    halfOpen ? "1" : "0", success ? "1" : "0", Integer.toString(failureRate),
                    Integer.toString(minCalls), Integer.toString(windowSize),
                    Integer.toString(openSeconds), Integer.toString(halfOpenCalls));
        } catch (RuntimeException e) {
            throw new DistributedUnavailable("Redis 外数 API 熔断记录失败", e);
        }
    }

    /**
     * 构造接口熔断信息的Redis键。供 {@code record} 使用。
     *
     * @param id 目标记录主键
     * @param kind 业务类别
     * @return 接口熔断信息的Redis键
     */
    private String key(Long id, String kind) {
        return "rule:external-api:circuit:{" + id + "}:" + kind;
    }

    /**
     * 清理指定试算的独立熔断状态。
     *
     * @param id 目标记录主键
     * @throws IllegalArgumentException 只允许清理试运行内部身份
     */
    @Override public void invalidateTrial(Long id) {
        if (id == null || id >= 0) throw new IllegalArgumentException("只允许清理试运行内部身份");
        redisTemplate.delete(Arrays.asList(key(id, "state"), key(id, "outcomes")));
    }

    /**
     * 创建原子更新熔断状态的Redis脚本。
     *
     * @param <T> 调用方约定的返回值类型
     * @param location 位置
     * @param resultType 结果类型
     * @return {@code DefaultRedisScript<T>} 实例
     */
    private static <T> DefaultRedisScript<T> script(String location, Class<T> resultType) {
        DefaultRedisScript<T> script = new DefaultRedisScript<>();
        script.setLocation(new ClassPathResource(location));
        script.setResultType(resultType);
        return script;
    }

    /** 表示本次调用无法从共享存储中获取有效状态。 */
    public static class DistributedUnavailable extends IllegalStateException {
        /**
         * 保留失败原因和相关上下文，供调用方识别异常并决定后续处理方式。
         *
         * @param message 返回或记录的提示信息
         */
        public DistributedUnavailable(String message) { super(message); }
        /**
         * 保留失败原因和相关上下文，供调用方识别异常并决定后续处理方式。
         *
         * @param message 返回或记录的提示信息
         * @param cause 捕获的{@code Throwable}，用于保留原始失败原因
         */
        public DistributedUnavailable(String message, Throwable cause) { super(message, cause); }
    }
}
