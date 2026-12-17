package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.server.auth.CredentialCipher;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collections;
import java.util.concurrent.TimeUnit;

/** 通过 Redis 共享外数令牌，协调并发刷新期间的访问。 */
@Component
public class RedisExternalTokenStore implements ExternalTokenDistributedStore {

    private static final String CACHE_PREFIX = "rule:external-token:cache:";
    private static final String LOCK_PREFIX = "rule:external-token:lock:";
    private static final DefaultRedisScript<Long> UNLOCK_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long.class);

    private final StringRedisTemplate redisTemplate;
    private final CredentialCipher credentialCipher;

    /**
     * 初始化Redis外数访问令牌所需的协作组件。
     *
     * @param redisTemplate Redis模板
     * @param credentialCipher 凭据加密器
     */
    public RedisExternalTokenStore(StringRedisTemplate redisTemplate, CredentialCipher credentialCipher) {
        this.redisTemplate = redisTemplate;
        this.credentialCipher = credentialCipher;
    }

    /**
     * 读取外数授权令牌的缓存记录。
     *
     * @param cacheKey 缓存读写使用的键
     * @return 已缓存的令牌，无可用值时返回 null
     */
    @Override
    public ExternalTokenCache.CachedToken get(String cacheKey) {
        String value = redisTemplate.opsForValue().get(cacheKey(cacheKey));
        if (value == null) {
            return null;
        }
        int firstSeparator = value.indexOf(':');
        int secondSeparator = firstSeparator < 0 ? -1 : value.indexOf(':', firstSeparator + 1);
        if (firstSeparator <= 0 || secondSeparator <= firstSeparator) {
            redisTemplate.delete(cacheKey(cacheKey));
            return null;
        }
        try {
            long expiresAt = Long.parseLong(value.substring(0, firstSeparator));
            long usableExpiresAt = Long.parseLong(value.substring(firstSeparator + 1, secondSeparator));
            if (expiresAt <= System.currentTimeMillis()) {
                redisTemplate.delete(cacheKey(cacheKey));
                return null;
            }
            String token = credentialCipher.decrypt(value.substring(secondSeparator + 1));
            return new ExternalTokenCache.CachedToken(token, expiresAt, usableExpiresAt);
        } catch (RuntimeException e) {
            redisTemplate.delete(cacheKey(cacheKey));
            return null;
        }
    }

    /**
     * 写入令牌和有效期。
     *
     * @param cacheKey 缓存读写使用的键
     * @param token 用于核验访问身份的令牌
     */
    @Override
    public void put(String cacheKey, ExternalTokenCache.CachedToken token) {
        long ttlMillis = token.getExpiresAtMillis() - System.currentTimeMillis();
        if (ttlMillis <= 0) {
            return;
        }
        String payload = token.getExpiresAtMillis() + ":" + token.getUsableExpiresAtMillis()
                + ":" + credentialCipher.encrypt(token.getToken());
        redisTemplate.opsForValue().set(cacheKey(cacheKey), payload, ttlMillis, TimeUnit.MILLISECONDS);
    }

    /**
     * 清除目标令牌的共享缓存。
     *
     * @param cacheKey 缓存读写使用的键
     */
    @Override
    public void invalidate(String cacheKey) {
        redisTemplate.delete(cacheKey(cacheKey));
    }

    /**
     * 尝试获得令牌刷新锁。
     *
     * @param cacheKey 缓存读写使用的键
     * @param owner 资源归属方
     * @param lockSeconds 锁，单位为秒
     * @return 本次操作是否成功
     */
    @Override
    public boolean tryLock(String cacheKey, String owner, long lockSeconds) {
        return Boolean.TRUE.equals(redisTemplate.opsForValue().setIfAbsent(
                lockKey(cacheKey), owner, Math.max(1L, lockSeconds), TimeUnit.SECONDS));
    }

    /**
     * 仅释放当前请求持有的锁。
     *
     * @param cacheKey 缓存读写使用的键
     * @param owner 资源归属方
     */
    @Override
    public void unlock(String cacheKey, String owner) {
        redisTemplate.execute(UNLOCK_SCRIPT, Collections.singletonList(lockKey(cacheKey)), owner);
    }

    /**
     * 构造供缓存读写使用的标识。供 {@code put} 使用。
     *
     * @param sourceKey 来源标识键
     * @return 缓存键
     */
    private String cacheKey(String sourceKey) {
        return CACHE_PREFIX + sha256(sourceKey);
    }

    /**
     * 构造刷新锁的Redis键。供 {@code unlock} 使用。
     *
     * @param sourceKey 来源标识键
     * @return 刷新锁的Redis键
     */
    private String lockKey(String sourceKey) {
        return LOCK_PREFIX + sha256(sourceKey);
    }

    /**
     * 计算输入内容的SHA-256摘要。
     *
     * @param value 待处理的原值
     * @return 计算所得的SHA-256摘要
     */
    private String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder(digest.length * 2);
            for (byte item : digest) {
                result.append(String.format("%02x", item & 0xff));
            }
            return result.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }
}
