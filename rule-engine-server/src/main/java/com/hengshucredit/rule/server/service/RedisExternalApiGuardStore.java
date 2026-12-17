package com.hengshucredit.rule.server.service;

import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.Collections;

/** 使用Redis在多个节点之间共享接口令牌桶和并发许可。 */
@Component
public class RedisExternalApiGuardStore implements ExternalApiGuardDistributedStore {

    private static final long MIN_LEASE_MILLIS = 1000L;
    private static final long MAX_LEASE_MILLIS = 600_000L;
    private static final DefaultRedisScript<Long> ACQUIRE = script(
            "redis/external-api-guard-acquire.lua", Long.class);
    private static final DefaultRedisScript<Long> RELEASE = script(
            "redis/external-api-guard-release.lua", Long.class);

    private final StringRedisTemplate redisTemplate;

    /**
     * 初始化Redis外数接口防护所需的协作组件。
     *
     * @param redisTemplate Redis模板
     */
    public RedisExternalApiGuardStore(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    /**
     * 尝试原子申请接口访问额度。
     *
     * @param apiConfigId 外数接口配置主键
     * @param qps QPS
     * @param burstCapacity 突发容量
     * @param maxConcurrent 最大并发
     * @param leaseMillis 租约毫秒
     * @param permitId 许可主键
     * @return 获取结果
     * @throws IllegalArgumentException apiConfigId、permitId 不能为空
     */
    @Override
    public AcquireResult tryAcquire(Long apiConfigId, double qps, int burstCapacity,
                                    int maxConcurrent, long leaseMillis, String permitId) {
        if (apiConfigId == null || permitId == null) {
            throw new IllegalArgumentException("apiConfigId、permitId 不能为空");
        }
        long lease = Math.max(MIN_LEASE_MILLIS, Math.min(MAX_LEASE_MILLIS, leaseMillis));
        try {
            Long result = redisTemplate.execute(ACQUIRE,
                    Arrays.asList(key(apiConfigId, "state"), key(apiConfigId, "permits")),
                    Double.toString(Math.max(0D, qps)), Integer.toString(Math.max(1, burstCapacity)),
                    Integer.toString(Math.max(1, maxConcurrent)), Long.toString(lease), permitId);
            if (result == null) throw new DistributedUnavailable("Redis guard acquire 返回为空");
            if (result == 1L) return AcquireResult.ACQUIRED;
            return result == -1L ? AcquireResult.RATE_LIMITED : AcquireResult.CONCURRENCY_LIMITED;
        } catch (DistributedUnavailable e) {
            throw e;
        } catch (RuntimeException e) {
            throw new DistributedUnavailable("Redis 外数 API 守卫不可用", e);
        }
    }

    /**
     * 释放本次操作占用的资源。
     *
     * @param apiConfigId 外数接口配置主键
     * @param permitId 许可主键
     */
    @Override
    public void release(Long apiConfigId, String permitId) {
        try {
            redisTemplate.execute(RELEASE,
                    Collections.singletonList(key(apiConfigId, "permits")), permitId);
        } catch (RuntimeException e) {
            throw new DistributedUnavailable("Redis 外数 API 守卫释放失败", e);
        }
    }

    /**
     * 构造限流记录的Redis键。供 {@code release} 使用。
     *
     * @param id 目标记录主键
     * @param kind 业务类别
     * @return 限流记录的Redis键
     */
    private String key(Long id, String kind) {
        return "rule:external-api:guard:{" + id + "}:" + kind;
    }

    /**
     * 清理试算使用的限流键。
     *
     * @param id 目标记录主键
     * @throws IllegalArgumentException 只允许清理试运行内部身份
     */
    @Override public void invalidateTrial(Long id) {
        if (id == null || id >= 0) throw new IllegalArgumentException("只允许清理试运行内部身份");
        redisTemplate.delete(Arrays.asList(key(id, "state"), key(id, "permits")));
    }

    /**
     * 准备原子领取和释放许可的Redis脚本。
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
