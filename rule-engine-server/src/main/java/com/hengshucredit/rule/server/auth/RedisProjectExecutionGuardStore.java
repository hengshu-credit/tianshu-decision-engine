package com.hengshucredit.rule.server.auth;

import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.List;

/** 用 Redis 脚本在同一鉴权主键下原子管理令牌桶和并发租约，多个服务实例共享判定。 */
@Component
public class RedisProjectExecutionGuardStore implements ProjectExecutionGuardStore {

    private static final long DEFAULT_LEASE_MILLIS = 30_000L;
    private static final long MAX_LEASE_MILLIS = 600_000L;
    private static final long MIN_LEASE_MILLIS = 1_000L;

    private static final DefaultRedisScript<List> ACQUIRE_SCRIPT = script(
            "redis/project-guard-acquire.lua", List.class);
    private static final DefaultRedisScript<Long> RENEW_SCRIPT = script(
            "redis/project-guard-renew.lua", Long.class);
    private static final DefaultRedisScript<Long> RELEASE_SCRIPT = script(
            "redis/project-guard-release.lua", Long.class);

    private final StringRedisTemplate redisTemplate;

    /**
     * 注入用于执行保护脚本的 Redis 模板。
     *
     * @param redisTemplate 承载字符串键和脚本参数的 Redis 客户端
     */
    public RedisProjectExecutionGuardStore(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    /**
     * 原子检查速率和并发，申请时限定许可最长存活时间。脚本异常会转为存储不可用错误。
     *
     * @param authId 鉴权配置主键
     * @param policy 当前鉴权配置的速率、并发和超时策略
     * @param permitId 本次执行许可的唯一标识
     * @return 准入及租约信息，或速率和并发的拒绝分类
     */
    @Override
    public AcquireResult acquire(Long authId, ProjectAccessPolicy policy, String permitId) {
        if (authId == null || policy == null || permitId == null) {
            throw new IllegalArgumentException("authId、policy、permitId 不能为空");
        }
        long leaseMillis = leaseMillis(policy.getRequestTimeoutMs());
        // 即使业务没有配置 requestTimeout，也给 permit 一个硬上限；续租只能在该
        // 上限内延长，防止一个失控请求无限占用全局并发名额。
        long hardLifetime = Math.min(MAX_LEASE_MILLIS,
                policy.getRequestTimeoutMs() > 0
                        ? Math.max(leaseMillis, policy.getRequestTimeoutMs() + 1000L)
                        : MAX_LEASE_MILLIS);
        try {
            List<?> result = redisTemplate.execute(ACQUIRE_SCRIPT,
                    keys(authId, "bucket", "permits"),
                    String.valueOf(policy.getQps()), String.valueOf(policy.getBurst()),
                    String.valueOf(policy.getMaxConcurrent()), permitId,
                    String.valueOf(leaseMillis), String.valueOf(hardLifetime));
            if (result == null || result.isEmpty()) throw new IllegalStateException("Redis 执行保护脚本返回为空");
            if (number(result.get(0)) == 0L) {
                String reason = result.size() > 1 ? String.valueOf(result.get(1)) : "RATE_LIMITED";
                return AcquireResult.rejected("CONCURRENT_LIMITED".equals(reason)
                        ? ProjectExecutionGuard.Reason.CONCURRENT_LIMITED
                        : ProjectExecutionGuard.Reason.RATE_LIMITED);
            }
            long hardExpiry = result.size() > 3 ? number(result.get(3)) : 0L;
            long expiry = result.size() > 2 ? number(result.get(2)) : 0L;
            long effectiveLease = policy.getMaxConcurrent() > 0 && expiry > 0 && result.size() > 1
                    ? Math.max(MIN_LEASE_MILLIS, expiry - number(result.get(1))) : 0L;
            return AcquireResult.allowed(effectiveLease, hardExpiry);
        } catch (ProjectExecutionGuardStore.DistributedUnavailable e) {
            throw e;
        } catch (RuntimeException e) {
            throw new DistributedUnavailable(e);
        }
    }

    /**
     * 使用原许可标识执行续租脚本，不越过申请时确定的到期上限。
     *
     * @param authId 鉴权配置主键
     * @param permitId 本次执行许可的唯一标识
     * @param leaseMillis 每次续租的有效毫秒数
     * @param hardExpiryMillis 许可最终失效的毫秒时间戳，续租不得超过此时刻
     * @return 脚本确认续租成功时为 true
     */
    @Override
    public boolean renew(Long authId, String permitId, long leaseMillis, long hardExpiryMillis) {
        try {
            Long value = redisTemplate.execute(RENEW_SCRIPT,
                    Collections.singletonList(key(authId, "permits")), permitId,
                    String.valueOf(leaseMillis), String.valueOf(hardExpiryMillis));
            return Long.valueOf(1L).equals(value);
        } catch (RuntimeException e) {
            throw new DistributedUnavailable(e);
        }
    }

    /**
     * 从对应凭据的并发集合中释放单项执行许可。
     *
     * @param authId 鉴权配置主键
     * @param permitId 本次执行许可的唯一标识
     * @return 脚本确认移除许可时为 true
     */
    @Override
    public boolean release(Long authId, String permitId) {
        try {
            Long value = redisTemplate.execute(RELEASE_SCRIPT,
                    Collections.singletonList(key(authId, "permits")), permitId);
            return Long.valueOf(1L).equals(value);
        } catch (RuntimeException e) {
            throw new DistributedUnavailable(e);
        }
    }

    /**
     * 根据请求超时预留一秒缓冲，并以最小和最大租约约束结果。
     *
     * @param requestTimeoutMs 请求时限，单位为毫秒
     * @return 首轮租约毫秒数，未配置超时时使用默认值
     */
    private long leaseMillis(int requestTimeoutMs) {
        if (requestTimeoutMs <= 0) return DEFAULT_LEASE_MILLIS;
        return Math.min(MAX_LEASE_MILLIS, Math.max(MIN_LEASE_MILLIS, requestTimeoutMs + 1000L));
    }

    /**
     * 为原子准入脚本生成同一哈希槽中的两个键。
     *
     * @param authId 鉴权配置主键
     * @param bucket 速率桶后缀
     * @param permits 并发许可集合后缀
     * @return 按令牌桶、并发集合顺序排列的键列表
     */
    private List<String> keys(Long authId, String bucket, String permits) {
        return java.util.Arrays.asList(key(authId, bucket), key(authId, permits));
    }

    /**
     * 将鉴权主键放入 Redis 哈希标签，保证同一凭据的脚本键位于同一槽。
     *
     * @param authId 鉴权配置主键
     * @param kind 要访问的状态类别
     * @return 带执行保护命名空间的键
     */
    private String key(Long authId, String kind) {
        return "rule:auth:guard:{" + authId + "}:" + kind;
    }

    /**
     * 兼容脚本结果中的数值和十进制文本。
     *
     * @param value 脚本返回的时刻或状态值
     * @return 解析后的长整数，格式无效时抛出解析异常
     */
    private long number(Object value) {
        if (value instanceof Number) return ((Number) value).longValue();
        return Long.parseLong(String.valueOf(value));
    }

    /**
     * 根据类路径资源与结果类型创建脚本描述，具体执行由 Redis 模板完成。
     *
     * @param <T> 预期脚本返回的 Java 类型
     * @param location 脚本在类路径中的位置
     * @param resultType 反序列化脚本结果使用的类型
     * @return 绑定结果类型的脚本实例
     */
    private static <T> DefaultRedisScript<T> script(String location, Class<T> resultType) {
        DefaultRedisScript<T> script = new DefaultRedisScript<>();
        script.setLocation(new ClassPathResource(location));
        script.setResultType(resultType);
        return script;
    }
}
