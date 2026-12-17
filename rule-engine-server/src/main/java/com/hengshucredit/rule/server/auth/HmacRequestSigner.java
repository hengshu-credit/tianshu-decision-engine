package com.hengshucredit.rule.server.auth;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;

/** 项目 HMAC 请求的签名工具。发送和验证必须使用同一顺序、原始编码和报文字节。 */
public final class HmacRequestSigner {

    /** 仅提供无状态签名和报文摘要计算，无需创建实例。 */
    private HmacRequestSigner() {
    }

    /**
     * 使用凭据密钥对规范请求的 UTF-8 字节计算 HMAC-SHA256。
     *
     * @param secret 当前鉴权配置对应的签名密钥
     * @param method 实际 HTTP 方法
     * @param requestUri 已编码的请求路径，不含查询串
     * @param rawQuery 不含问号的原始查询串，保留编码与顺序
     * @param timestamp 签名请求头中的时间戳原文
     * @param nonce 本次请求随机串
     * @param body 签名覆盖的请求字节，null 按空报文处理
     * @return 小写十六进制签名
     */
    public static String signHex(String secret, String method, String requestUri, String rawQuery,
                                 String timestamp, String nonce, byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return toHex(mac.doFinal(canonical(method, requestUri, rawQuery, timestamp, nonce, body)
                    .getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Unable to sign project request", e);
        }
    }

    /**
     * 将方法、路径、原查询串、报文摘要、时间戳和随机串依次按换行分隔。
     *
     * @param method 实际 HTTP 方法
     * @param requestUri 已编码的请求路径，不含查询串
     * @param rawQuery 不含问号的原始查询串，保留编码与顺序
     * @param timestamp 签名请求头中的时间戳原文
     * @param nonce 本次请求随机串
     * @param body 签名覆盖的请求字节，null 按空报文处理
     * @return 供签名双方使用的规范请求文本
     */
    public static String canonical(String method, String requestUri, String rawQuery,
                                   String timestamp, String nonce, byte[] body) {
        return value(method) + "\n"
                + value(requestUri) + "\n"
                + value(rawQuery) + "\n"
                + sha256Hex(body == null ? new byte[0] : body) + "\n"
                + value(timestamp) + "\n"
                + value(nonce);
    }

    /**
     * 计算原始报文字节的固定长度摘要。
     *
     * @param value 已经确定编码的原始字节
     * @return 小写十六进制 SHA-256 值
     */
    public static String sha256Hex(byte[] value) {
        try {
            return toHex(MessageDigest.getInstance("SHA-256").digest(value));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Unable to hash project request body", e);
        }
    }

    /**
     * 在规范请求中为缺省字段保留空行。
     *
     * @param value 可能省略的请求段
     * @return 原文本或替代 null 的空串
     */
    private static String value(String value) {
        return value == null ? "" : value;
    }

    /**
     * 保留单字节的前导零并连接成签名文本。
     *
     * @param value 签名或摘要字节
     * @return 每字节占两位的小写十六进制字符串
     */
    private static String toHex(byte[] value) {
        StringBuilder builder = new StringBuilder(value.length * 2);
        for (byte b : value) {
            builder.append(String.format("%02x", b & 0xff));
        }
        return builder.toString();
    }
}
