package com.hengshucredit.rule.server.artifact;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** 为制品原件、组件和业务快照统一生成小写十六进制 SHA-256 摘要。 */
public final class Sha256Digests {
    /** 仅通过静态方法对指定内容计算摘要。 */
    private Sha256Digests() {
    }

    /**
     * 核验二进制原件或规范化内容时计算哈希。
     *
     * @param value 参与摘要计算的完整字节
     * @return 64 位小写十六进制摘要
     */
    public static String bytes(byte[] value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("当前 JVM 不支持 SHA-256", e);
        }
    }

    /**
     * 为文本快照固定采用 UTF-8 编码后计算摘要。
     *
     * @param value 需要核对的文本原文
     * @return 与对应 UTF-8 字节一致的 SHA-256 摘要
     */
    public static String text(String value) {
        return bytes(value.getBytes(StandardCharsets.UTF_8));
    }
}
