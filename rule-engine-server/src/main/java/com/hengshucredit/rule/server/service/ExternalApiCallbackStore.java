package com.hengshucredit.rule.server.service;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.alibaba.fastjson.JSONPath;
import com.hengshucredit.rule.server.auth.CredentialCipher;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** 以本次调用的随机 ID 隔离回调，Redis 支持回调落在其他服务实例。 */
@Service
public class ExternalApiCallbackStore {
    private static final String PREFIX = "rule:external-callback:";
    private final StringRedisTemplate redis;
    private final CredentialCipher cipher;
    @jakarta.annotation.Resource @org.springframework.context.annotation.Lazy
    private ExternalApiInvokeService invokeService;

    /**
     * 初始化外数回调所需的协作组件。
     *
     * @param redis Redis读写模板
     * @param cipher 加密器
     */
    public ExternalApiCallbackStore(StringRedisTemplate redis, CredentialCipher cipher) {
        this.redis = redis;
        this.cipher = cipher;
    }

    /**
     * 为本次调用登记独立的回调标识。调用入口见 {@code ExternalApiWorkflow.execute}。
     *
     * @param config 当前业务配置的字段和值
     * @return 本次调用对应的回调登记信息
     */
    public String register(JSONObject config) { return register(config, false); }

    /**
     * 为本次调用登记独立的回调标识。调用入口见 {@code ExternalApiWorkflow.execute}。
     *
     * @param config 当前业务配置的字段和值
     * @param durable 是否持久化
     * @return 本次调用对应的回调登记信息
     */
    String register(JSONObject config, boolean durable) {
        ExternalApiTrialContext.check();
        String id = UUID.randomUUID().toString();
        ExternalApiTrialContext trial = ExternalApiTrialContext.current();
        long ttl = Math.max(1, RequestDeadlineContext.remainingMillis()) + 30000L;
        if (durable) ttl = Math.max(ttl, TimeUnit.DAYS.toMillis(1));
        if (trial != null) ttl = Math.max(1, trial.expiresAt - System.currentTimeMillis());
        redis.opsForValue().set(PREFIX + id, cipher.encrypt(config.toJSONString()), ttl, TimeUnit.MILLISECONDS);
        if (trial != null) {
            try { trial.callback(id); }
            catch (RuntimeException failure) { close(id); throw failure; }
        }
        return id;
    }

    /**
     * 核验回调数据并关联到原来的调用。
     *
     * @param id 目标记录的标识
     * @param headers 请求或响应的头字段
     * @param body 请求内容
     * @throws SecurityException 回调签名校验失败
     */
    public void accept(String id, HttpHeaders headers, byte[] body) {
        if (body.length > 1048576) throw new IllegalArgumentException("回调内容不能超过 1MB");
        String saved = redis.opsForValue().get(PREFIX + id);
        if (saved == null) throw new IllegalArgumentException("回调等待已结束或不存在");
        JSONObject config = JSON.parseObject(cipher.decrypt(saved));
        String signature = headers.getFirst(config.getString("signatureHeader"));
        if (!validSignature(config.getString("signatureSecret"), body, signature)) {
            throw new SecurityException("回调签名校验失败");
        }
        final Object parsed;
        try {
            parsed = JSON.parse(new String(body, StandardCharsets.UTF_8));
        } catch (RuntimeException invalidJson) {
            throw new IllegalArgumentException("回调内容必须是合法 JSON", invalidJson);
        }
        if (!(parsed instanceof Map<?, ?>)) {
            throw new IllegalArgumentException("回调内容必须是 JSON 对象");
        }
        Map<String, Object> envelope = new java.util.LinkedHashMap<>();
        envelope.put("httpStatus", 200);
        envelope.put("body", parsed);
        envelope.put("headers", headers);
        envelope.put("response", Map.of("httpStatus", 200, "headers", headers, "body", parsed));
        boolean continueOnFailure = "CONTINUE".equalsIgnoreCase(config.getString("failureMode"));
        boolean tree = ExternalApiExecutionConfig.hasCondition(config.get("successCondition"));
        boolean failure = false;
        if (tree) {
            boolean success = invokeService.matchesResponseCondition(JSON.toJSONString(config.get("successCondition")), envelope);
            failure = ExternalApiExecutionConfig.hasCondition(config.get("failureCondition"))
                    && invokeService.matchesResponseCondition(JSON.toJSONString(config.get("failureCondition")), envelope);
            if (!success && !failure) return;
        } else {
            Object status = path(envelope, config.getString("statusPath"));
            if (status == null) throw new IllegalArgumentException("回调缺少状态字段");
            boolean success = String.valueOf(status).equals(config.getString("successValue"));
            failure = ExternalApiExecutionConfig.hasCondition(config.get("failureCondition"))
                    ? invokeService.matchesResponseCondition(JSON.toJSONString(config.get("failureCondition")), envelope)
                    : String.valueOf(status).equals(config.getString("failureValue"));
            if (!success && !failure) return;
        }
        Long ttl = redis.getExpire(PREFIX + id, TimeUnit.MILLISECONDS);
        if (ttl == null || ttl <= 0) throw new IllegalArgumentException("回调等待已结束");
        envelope.put("success", !failure);
        String encoded = cipher.encrypt(JSON.toJSONString(envelope));
        redis.opsForValue().set(PREFIX + id + ":latest", encoded, ttl, TimeUnit.MILLISECONDS);
        if (!failure || !continueOnFailure) {
            redis.opsForValue().setIfAbsent(PREFIX + id + ":result", encoded, ttl, TimeUnit.MILLISECONDS);
        }
    }

    /**
     * 读取已接收的回调结果。调用入口见 {@code ExternalApiWorkflow.execute}。
     *
     * @param id 目标记录的标识
     * @return 已接收的回调结果
     */
    public Map<String, Object> result(String id) {
        String value = redis.opsForValue().get(PREFIX + id + ":result");
        return value == null ? null : JSON.parseObject(cipher.decrypt(value));
    }

    /**
     * 最近一次未达终态的回调，仅供追踪/诊断，不会驱动后续规则继续执行。
     *
     * @param id 目标记录的标识
     * @return 当前回调保存的最近响应
     */
    public Map<String, Object> latest(String id) {
        String value = redis.opsForValue().get(PREFIX + id + ":latest");
        return value == null ? null : JSON.parseObject(cipher.decrypt(value));
    }

    /**
     * 关闭外数回调，释放运行期间持有的资源。
     *
     * @param id 目标记录的标识
     */
    public void close(String id) {
        redis.delete(List.of(PREFIX + id, PREFIX + id + ":result", PREFIX + id + ":latest"));
    }

    /**
     * 按配置路径从回调报文提取字段。调用入口见 {@code accept}。
     *
     * @param root 遍历的根节点
     * @param path 需要定位的路径
     * @return 指定路径的值
     */
    static Object path(Object root, String path) {
        return path == null || path.isBlank() ? null : JSONPath.eval(root, path.startsWith("$") ? path : "$." + path);
    }

    /**
     * 核对回调签名与约定的签名规则。调用入口见 {@code accept}。
     *
     * @param secret 密钥
     * @param body 请求内容
     * @param supplied 调用方显式提供的值
     * @return 满足条件时返回 true，否则返回 false
     */
    static boolean validSignature(String secret, byte[] body, String supplied) {
        if (secret == null || secret.isBlank() || supplied == null) return false;
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            String value = supplied.startsWith("sha256=") ? supplied.substring(7) : supplied;
            return MessageDigest.isEqual(mac.doFinal(body), HexFormat.of().parseHex(value));
        } catch (java.security.GeneralSecurityException | IllegalArgumentException e) {
            return false;
        }
    }
}
