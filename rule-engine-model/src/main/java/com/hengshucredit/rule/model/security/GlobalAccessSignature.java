package com.hengshucredit.rule.model.security;

import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;

/** 服务端、Java SDK 和独立运行时共用的 Ed25519 请求签名。发送端按实际报文签名，服务端还需单独核对密钥标识、时间窗口和随机串。 */
public final class GlobalAccessSignature {

    /** 生成密钥、签名和验签共用的算法名。 */
    public static final String ALGORITHM = "Ed25519";
    /** 未指定密钥标识时使用的配置默认值。 */
    public static final String DEFAULT_KEY_ID = "default";
    /** 随请求传递公钥标识的请求头。 */
    public static final String KEY_ID_HEADER = "X-Rule-Global-Key-Id";
    /** 携带签名时间戳的请求头，单位为秒。 */
    public static final String TIMESTAMP_HEADER = "X-Rule-Global-Timestamp";
    /** 携带本次请求随机串的请求头，供服务端查重。 */
    public static final String NONCE_HEADER = "X-Rule-Global-Nonce";
    /** 携带 Base64 签名值的请求头。 */
    public static final String SIGNATURE_HEADER = "X-Rule-Global-Signature";

    /** 签名工具无需实例，调用静态方法时传入本次请求及密钥。 */
    private GlobalAccessSignature() {
    }

    /**
     * 为全局调用生成一对新的 Ed25519 密钥。调用方负责将私钥和公钥分别配置到签名端和验签端。
     *
     * @return 包含两个 Base64 字符串的密钥对，不写入配置文件
     * @throws IllegalStateException 当前加密提供方无法生成密钥
     */
    public static AccessKeyPair generateKeyPair() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance(ALGORITHM);
            java.security.KeyPair pair = generator.generateKeyPair();
            return new AccessKeyPair(encode(pair.getPrivate()), encode(pair.getPublic()));
        } catch (Exception e) {
            throw new IllegalStateException("Unable to generate global access key pair", e);
        }
    }

    /**
     * 发送前用私钥签署规范请求，将结果写入 {@link #SIGNATURE_HEADER}。
     *
     * @param privateKey Base64 编码的 PKCS#8 私钥
     * @param method 实际发送的 HTTP 方法，保留原始大小写
     * @param requestUri 已编码的请求路径，不含查询串
     * @param rawQuery 问号后的原始查询串，保留编码和顺序，无参数可传 null
     * @param timestamp 时间戳请求头原文，采用 Unix 秒
     * @param nonce 本次请求随机串，与请求头保持一致
     * @param body 实际发送的请求体字节，null 按空报文处理
     * @return 标准 Base64 编码的签名
     * @throws IllegalArgumentException 私钥无效或无法完成签名
     */
    public static String sign(String privateKey, String method, String requestUri, String rawQuery,
                              String timestamp, String nonce, byte[] body) {
        try {
            Signature signature = Signature.getInstance(ALGORITHM);
            signature.initSign(decodePrivateKey(privateKey));
            signature.update(canonical(method, requestUri, rawQuery, timestamp, nonce, body)
                    .getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(signature.sign());
        } catch (Exception e) {
            throw new IllegalArgumentException("Unable to sign global access request", e);
        }
    }

    /**
     * 按接收的原始请求重建签名内容并使用公钥验证。调用方另行检查时间窗口和随机串是否已用。
     *
     * @param publicKey Base64 编码的 X.509 公钥
     * @param method 实际发送的 HTTP 方法，保留原始大小写
     * @param requestUri 已编码的请求路径，不含查询串
     * @param rawQuery 问号后的原始查询串，保留编码和顺序，无参数可传 null
     * @param timestamp 时间戳请求头原文，采用 Unix 秒
     * @param nonce 本次请求随机串，与请求头保持一致
     * @param body 实际发送的请求体字节，null 按空报文处理
     * @param encodedSignature 签名请求头中的 Base64 文本
     * @return 仅签名匹配时为 true，签名缺失、编码错误或验签异常均返回 false
     */
    public static boolean verify(String publicKey, String method, String requestUri, String rawQuery,
                                 String timestamp, String nonce, byte[] body, String encodedSignature) {
        if (encodedSignature == null || encodedSignature.isBlank()) return false;
        try {
            Signature signature = Signature.getInstance(ALGORITHM);
            signature.initVerify(decodePublicKey(publicKey));
            signature.update(canonical(method, requestUri, rawQuery, timestamp, nonce, body)
                    .getBytes(StandardCharsets.UTF_8));
            return signature.verify(Base64.getDecoder().decode(encodedSignature));
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 以换行符依次连接方法、路径、原始查询串、请求体摘要、时间戳和随机串。签名与验签共用此顺序。
     *
     * @param method 实际发送的 HTTP 方法，保留原始大小写
     * @param requestUri 已编码的请求路径，不含查询串
     * @param rawQuery 问号后的原始查询串，保留编码和顺序，无参数可传 null
     * @param timestamp 时间戳请求头原文，采用 Unix 秒
     * @param nonce 本次请求随机串，与请求头保持一致
     * @param body 实际发送的请求体字节，null 按空报文处理
     * @return 待按 UTF-8 编码的六段文本，缺省文本按空串处理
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
     * 从客户端配置还原签名用私钥。
     *
     * @param encoded Base64 编码的 PKCS#8 数据，可带首尾空白
     * @return 可用于 Ed25519 签名的私钥
     * @throws IllegalArgumentException 配置为空、编码无效或私钥格式不匹配
     */
    public static PrivateKey decodePrivateKey(String encoded) {
        if (encoded == null || encoded.isBlank()) throw new IllegalArgumentException("Key is required");
        try {
            KeyFactory factory = KeyFactory.getInstance(ALGORITHM);
            return factory.generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(encoded.trim())));
        } catch (Exception e) {
            throw new IllegalArgumentException("Invalid Ed25519 private key", e);
        }
    }

    /**
     * 从服务端配置还原验签用公钥。
     *
     * @param encoded Base64 编码的 X.509 公钥数据，可带首尾空白
     * @return 可用于 Ed25519 验签的公钥
     * @throws IllegalArgumentException 配置为空、编码无效或公钥格式不匹配
     */
    public static PublicKey decodePublicKey(String encoded) {
        if (encoded == null || encoded.isBlank()) throw new IllegalArgumentException("Key is required");
        try {
            KeyFactory factory = KeyFactory.getInstance(ALGORITHM);
            return factory.generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(encoded.trim())));
        } catch (Exception e) {
            throw new IllegalArgumentException("Invalid Ed25519 public key", e);
        }
    }

    /**
     * 将生成的密钥编码成可由对应解码方法读取的配置值。
     *
     * @param key 新生成的公钥或私钥
     * @return 密钥原生编码的标准 Base64 文本
     */
    private static String encode(java.security.Key key) {
        return Base64.getEncoder().encodeToString(key.getEncoded());
    }

    /**
     * 计算规范请求中的报文摘要，输出时保留每个字节的前导零。
     *
     * @param value 非空引用的请求体字节数组，允许长度为零
     * @return 64 位小写十六进制 SHA-256 摘要
     * @throws IllegalStateException 无法计算摘要
     */
    private static String sha256Hex(byte[] value) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(value);
            StringBuilder result = new StringBuilder(digest.length * 2);
            for (byte item : digest) result.append(String.format("%02x", item & 0xff));
            return result.toString();
        } catch (Exception e) {
            throw new IllegalStateException("Unable to hash global access request", e);
        }
    }

    /**
     * 为规范请求保留缺失字段所在行。
     *
     * @param value 方法、路径、查询串或签名请求头原文
     * @return 原始文本，null 替换为空串
     */
    private static String value(String value) {
        return value == null ? "" : value;
    }

    /**
     * 全局访问签名使用的密钥对。部署时只向验签端分发公钥。
     *
     * @param privateKey 签名端保管的 PKCS#8 私钥，采用 Base64 编码
     * @param publicKey 验签端配置的 X.509 公钥，采用 Base64 编码
     */
    public record AccessKeyPair(String privateKey, String publicKey) {
    }
}
