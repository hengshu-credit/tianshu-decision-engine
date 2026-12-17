package com.hengshucredit.rule.server.auth;

import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import jakarta.annotation.Resource;
import java.util.concurrent.TimeUnit;

/** 使用 Redis 在签名有效窗口内原子登记随机串，重复使用或无法确认共享状态时拒绝请求。 */
@Slf4j
@Component
public class ProjectAuthReplayGuard {

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    /**
     * 为项目 HMAC 调用登记该鉴权配置下的随机串。
     *
     * @param authId 鉴权配置主键
     * @param nonce 请求签名携带的随机串
     * @param windowSeconds 随机串占用窗口，单位为秒
     * @return 仅本次在窗口内首次登记成功时为 true
     */
    public boolean claim(Long authId, String nonce, long windowSeconds) {
        try {
            Boolean claimed = stringRedisTemplate.opsForValue().setIfAbsent(
                    "rule:auth:hmac:nonce:" + authId + ":" + nonce,
                    "1", windowSeconds, TimeUnit.SECONDS);
            return Boolean.TRUE.equals(claimed);
        } catch (RuntimeException e) {
            log.error("Unable to verify HMAC nonce replay state", e);
            return false;
        }
    }

    /**
     * 按全局密钥标识和随机串的组合摘要登记防重放记录。
     *
     * @param keyId 已确认的全局签名密钥标识
     * @param nonce 请求签名携带的随机串
     * @param windowSeconds 随机串占用窗口，单位为秒
     * @return 原子登记成功时为 true，重复或存储异常时为 false
     */
    public boolean claimGlobal(String keyId, String nonce, long windowSeconds) {
        try {
            String fingerprint = HmacRequestSigner.sha256Hex(
                    (String.valueOf(keyId) + ":" + nonce).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            Boolean claimed = stringRedisTemplate.opsForValue().setIfAbsent(
                    "rule:auth:global:nonce:" + fingerprint,
                    "1", windowSeconds, TimeUnit.SECONDS);
            return Boolean.TRUE.equals(claimed);
        } catch (RuntimeException e) {
            log.error("Unable to verify global access nonce replay state", e);
            return false;
        }
    }
}
