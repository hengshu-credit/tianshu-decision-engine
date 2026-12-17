package com.hengshucredit.rule.core.function;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;

/** 决策引擎不可逆字段摘要函数。 */
public class DigestBuiltinFunctions {

    private static final char[] HEX = "0123456789abcdef".toCharArray();

    /**
     * 按 UTF-8 字节计算字段的 MD5 摘要。
     *
     * @param text 字段原文
     * @return 小写十六进制摘要，原文为 null 时返回 null
     */
    public String md5(String text) {
        return digest("MD5", text);
    }

    /**
     * 按 UTF-8 字节计算字段的 SHA-1 摘要。
     *
     * @param text 字段原文
     * @return 小写十六进制摘要，原文为 null 时返回 null
     */
    public String sha1(String text) {
        return digest("SHA-1", text);
    }

    /**
     * 按 UTF-8 字节计算字段的 SHA-256 摘要。
     *
     * @param text 字段原文
     * @return 小写十六进制摘要，原文为 null 时返回 null
     */
    public String sha256(String text) {
        return digest("SHA-256", text);
    }

    /**
     * 将正文和密钥按 UTF-8 编码后计算 HMAC-SHA256。
     *
     * @param text 参与计算的原文
     * @param key 共享密钥文本
     * @return 小写十六进制结果，正文缺失或密钥为空时为 null
     */
    public String hmacSha256(String text, String key) {
        if (text == null || key == null || key.isEmpty()) {
            return null;
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return toHex(mac.doFinal(text.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("当前运行环境不支持 HMAC-SHA256", e);
        }
    }

    /**
     * 为多个摘要入口统一处理文本编码和算法不可用的错误。
     *
     * @param algorithm Java 摘要算法名
     * @param text 字段原文
     * @return 摘要文本，输入为 null 时返回 null
     * @throws IllegalStateException 运行环境不支持指定算法
     */
    private static String digest(String algorithm, String text) {
        if (text == null) {
            return null;
        }
        try {
            MessageDigest digest = MessageDigest.getInstance(algorithm);
            return toHex(digest.digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("当前运行环境不支持摘要算法: " + algorithm, e);
        }
    }

    /**
     * 逐字节取高低四位编码，保留前导零。
     *
     * @param bytes 摘要字节数组
     * @return 每字节两位的小写十六进制串
     */
    private static String toHex(byte[] bytes) {
        char[] chars = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int value = bytes[i] & 0xff;
            chars[i * 2] = HEX[value >>> 4];
            chars[i * 2 + 1] = HEX[value & 0x0f];
        }
        return new String(chars);
    }
}
