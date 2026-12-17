package com.hengshucredit.rule.server.consolelogin;

import com.hengshucredit.rule.model.PlatformCode;
import com.hengshucredit.rule.model.PlatformException;
import jakarta.annotation.Resource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import java.util.List;
import java.util.Locale;

/** 对注册、重置及验证等敏感操作按来源与身份分别限频，Redis 无法确认计数时终止本次操作。 */
@Service
public class ConsoleAuthRateLimiter {
    private static final DefaultRedisScript<Long> ATTEMPT = new DefaultRedisScript<>(
            "local n=redis.call('INCR',KEYS[1]); if n==1 then redis.call('EXPIRE',KEYS[1],ARGV[1]); end; return n", Long.class);
    @Resource private StringRedisTemplate redis;
    @org.springframework.beans.factory.annotation.Value("${spring.session.redis.namespace:spring:session}")
    private String namespace = "spring:session";

    /**
     * 记录本次尝试并检查窗口上限，超过上限抛出请求过频错误，存储异常报告服务不可用。
     *
     * @param action 安全操作类别
     * @param identifier 可选的用户名、邮箱或账户标识
     * @param ip 本次请求的来源地址
     */
    public void check(String action, String identifier, String ip) {
        boolean mail = action.contains("mail") || action.equals("register");
        int window = mail ? 900 : 300;
        int identityLimit = mail ? 5 : 10;
        String normalized = identifier == null ? "" : identifier.trim().toLowerCase(Locale.ROOT);
        try {
            if (attempt(key(action, "ip", ip), window) > 30
                    || (!normalized.isEmpty() && attempt(key(action, "identity", normalized), window) > identityLimit)) {
                throw new PlatformException(PlatformCode.REQUEST_TOO_FREQUENT, "操作次数过多，请稍后重试");
            }
        } catch (PlatformException e) { throw e; }
        catch (RuntimeException e) { throw new PlatformException(PlatformCode.SERVICE_UNAVAILABLE, "账户安全校验暂不可用，请稍后重试", e); }
    }

    /**
     * 通过共享脚本增加一次尝试并设置计数窗口。
     *
     * @param key 独立维度的计数键
     * @param seconds 计数窗口秒数
     * @return 当前窗口内的累计尝试次数，脚本结果缺失时报错
     */
    protected long attempt(String key, int seconds) {
        Long count = redis.execute(ATTEMPT, List.of(key), String.valueOf(seconds));
        if (count == null) throw new IllegalStateException("安全计数未返回结果");
        return count;
    }

    /**
     * 将动作、限制维度和目标摘要组合为 Redis 计数键。
     *
     * @param action 安全操作编码
     * @param dimension 地址或身份维度
     * @param value 待摘要的原始地址或身份信息
     * @return 带会话命名空间且不暴露原始身份的键
     */
    private String key(String action, String dimension, String value) {
        return namespace + ":console:attempt:" + action + ":" + dimension + ":"
                + com.hengshucredit.rule.server.artifact.Sha256Digests.text(value == null ? "" : value);
    }
}
