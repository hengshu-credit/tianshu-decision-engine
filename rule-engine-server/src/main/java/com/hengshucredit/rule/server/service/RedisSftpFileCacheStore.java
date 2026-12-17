package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.server.auth.CredentialCipher;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/** Redis 中的 SFTP 文件缓存，内容使用项目主密钥加密后再保存。 */
@Component
public class RedisSftpFileCacheStore implements SftpFileDistributedCache {
    private static final String PREFIX = "rule:sftp-file-cache:";

    private final StringRedisTemplate redisTemplate;
    private final CredentialCipher credentialCipher;

    /**
     * 初始化RedisSFTP文件缓存所需的协作组件。
     *
     * @param redisTemplate Redis模板
     * @param credentialCipher 凭据加密器
     */
    public RedisSftpFileCacheStore(StringRedisTemplate redisTemplate, CredentialCipher credentialCipher) {
        this.redisTemplate = redisTemplate;
        this.credentialCipher = credentialCipher;
    }

    /**
     * 读取当前文件的共享缓存。
     *
     * @param cacheKey 缓存读写使用的键
     * @return 已缓存的文件，无可用值时返回 null
     */
    @Override
    public CachedFile get(String cacheKey) {
        String key = key(cacheKey);
        String value = redisTemplate.opsForValue().get(key);
        if (value == null) return null;
        int separator = value.indexOf(':');
        if (separator <= 0) return null;
        try {
            long expiresAt = Long.parseLong(value.substring(0, separator));
            if (expiresAt <= System.currentTimeMillis()) {
                redisTemplate.delete(key);
                return null;
            }
            byte[] content = Base64.getDecoder().decode(
                    credentialCipher.decrypt(value.substring(separator + 1)));
            return new CachedFile(content, expiresAt);
        } catch (RuntimeException failure) {
            redisTemplate.delete(key);
            return null;
        }
    }

    /**
     * 写入已读取的文件数据。
     *
     * @param cacheKey 缓存读写使用的键
     * @param value 已缓存的文件
     */
    @Override
    public void put(String cacheKey, CachedFile value) {
        if (value == null || value.content() == null) return;
        long ttlMillis = value.expiresAtMillis() - System.currentTimeMillis();
        if (ttlMillis <= 0) return;
        String redisKey = key(cacheKey);
        String payload = Base64.getEncoder().encodeToString(value.content());
        String encoded = value.expiresAtMillis() + ":" + credentialCipher.encrypt(payload);
        redisTemplate.opsForValue().set(redisKey, encoded, ttlMillis, TimeUnit.MILLISECONDS);
        Long datasourceId = datasourceId(cacheKey);
        if (datasourceId != null) {
            String index = indexKey(datasourceId);
            redisTemplate.opsForSet().add(index, redisKey);
            redisTemplate.expire(index, ttlMillis, TimeUnit.MILLISECONDS);
        }
    }

    /**
     * 清除指定数据源下所有已登记的文件缓存。
     *
     * @param datasourceId 数据源主键
     */
    @Override
    public void invalidateDatasource(Long datasourceId) {
        if (datasourceId == null) return;
        String index = indexKey(datasourceId);
        Set<String> keys = redisTemplate.opsForSet().members(index);
        if (keys != null && !keys.isEmpty()) redisTemplate.delete(keys);
        redisTemplate.delete(index);
    }

    /**
     * 构造文件内容的缓存键。供 {@code put} 使用。
     *
     * @param cacheKey 缓存读写使用的键
     * @return 文件内容的缓存键
     */
    private String key(String cacheKey) {
        return PREFIX + sha256(cacheKey);
    }

    /**
     * 生成按数据源清理文件缓存的索引键。供 {@code put} 使用。
     *
     * @param datasourceId 数据源主键
     * @return 索引键
     */
    private String indexKey(Long datasourceId) {
        return PREFIX + "datasource:" + datasourceId + ":index";
    }

    /**
     * 从缓存标识中确定来源数据源的主键。供 {@code put} 使用。
     *
     * @param cacheKey 缓存读写使用的键
     * @return 数据源主键，无可用值时返回 null
     */
    private Long datasourceId(String cacheKey) {
        if (cacheKey == null || !cacheKey.startsWith("SFTP:")) return null;
        int separator = cacheKey.indexOf(':', 5);
        if (separator <= 5) return null;
        try {
            return Long.parseLong(cacheKey.substring(5, separator));
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    /**
     * 计算输入内容的SHA-256摘要。
     *
     * @param value 待处理的原值
     * @return 计算所得的SHA-256摘要
     * @throws IllegalStateException SFTP Redis缓存键摘要计算失败
     */
    private String sha256(String value) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder(digest.length * 2);
            for (byte item : digest) result.append(String.format("%02x", item & 0xff));
            return result.toString();
        } catch (Exception e) {
            throw new IllegalStateException("SFTP Redis缓存键摘要计算失败", e);
        }
    }
}
