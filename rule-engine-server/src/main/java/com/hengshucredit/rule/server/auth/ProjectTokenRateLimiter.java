package com.hengshucredit.rule.server.auth;

import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import jakarta.annotation.Resource;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

/** 同时按客户端地址和凭据指纹记录换取令牌的失败次数，达到阈值后在共享存储中限时锁定。 */
@Slf4j
@Component
public class ProjectTokenRateLimiter {

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    @Resource
    private ProjectAuthProperties properties;

    /**
     * 在签发前查询两个维度的锁定状态，无法读取共享状态时拒绝。
     *
     * @param clientIp 已解析的调用方地址
     * @param credentialFingerprint 凭据定位指纹，不传入秘密原文
     * @return 两个维度均未锁定时为 true
     */
    public boolean isAllowed(String clientIp, String credentialFingerprint) {
        try {
            return !hasKey(lockKey("ip", clientIp))
                    && !hasKey(lockKey("credential", credentialFingerprint));
        } catch (RuntimeException e) {
            log.error("Unable to read project token rate limit state", e);
            return false;
        }
    }

    /**
     * 换取令牌失败后分别累加来源和凭据维度的失败数。
     *
     * @param clientIp 已解析的调用方地址
     * @param credentialFingerprint 凭据定位指纹，不传入秘密原文
     */
    public void recordFailure(String clientIp, String credentialFingerprint) {
        recordDimensionFailure("ip", clientIp);
        recordDimensionFailure("credential", credentialFingerprint);
    }

    /**
     * 成功后清除两个维度的累计失败次数，清理异常仅记日志。
     *
     * @param clientIp 已解析的调用方地址
     * @param credentialFingerprint 凭据定位指纹，不传入秘密原文
     */
    public void clearFailures(String clientIp, String credentialFingerprint) {
        try {
            stringRedisTemplate.delete(Arrays.asList(
                    countKey("ip", clientIp), countKey("credential", credentialFingerprint)));
        } catch (RuntimeException e) {
            log.warn("Unable to clear project token failures", e);
        }
    }

    /**
     * 在配置的时间窗口中增加单项失败次数，达到阈值时写入带有效期的锁定标记。
     *
     * @param dimension 客户端地址或凭据维度
     * @param value 该维度对应的地址或指纹
     */
    private void recordDimensionFailure(String dimension, String value) {
        try {
            String countKey = countKey(dimension, value);
            Long failures = stringRedisTemplate.opsForValue().increment(countKey);
            if (failures != null && failures == 1L) {
                stringRedisTemplate.expire(countKey, properties.getTokenFailureWindowSeconds(), TimeUnit.SECONDS);
            }
            if (failures != null && failures >= properties.getTokenFailureLimit()) {
                stringRedisTemplate.opsForValue().set(lockKey(dimension, value), "1",
                        properties.getTokenLockSeconds(), TimeUnit.SECONDS);
                stringRedisTemplate.delete(countKey);
            }
        } catch (RuntimeException e) {
            log.error("Unable to update project token rate limit state", e);
        }
    }

    /**
     * 检查共享存储中是否存在指定限制标记。
     *
     * @param key 已组合的锁定键
     * @return 仅 Redis 明确确认存在时为 true
     */
    private boolean hasKey(String key) {
        return Boolean.TRUE.equals(stringRedisTemplate.hasKey(key));
    }

    /**
     * 为一个限制维度定位失败计数。
     *
     * @param dimension 客户端地址或凭据维度
     * @param value 该维度对应的地址或指纹
     * @return 该地址或凭据的计数键
     */
    private String countKey(String dimension, String value) {
        return "rule:auth:token:fail:" + dimension + ":" + value;
    }

    /**
     * 构造独立于失败计数的临时锁定键。
     *
     * @param dimension 客户端地址或凭据维度
     * @param value 该维度对应的地址或指纹
     * @return 该维度当前的限制标识
     */
    private String lockKey(String dimension, String value) {
        return "rule:auth:token:lock:" + dimension + ":" + value;
    }
}
