package com.hengshucredit.rule.server.auth;

import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;

/** 为项目凭据和受控配置提供加密存储。密文记录格式版本与密钥标识，轮换后仍按原密钥标识读取。 */
@Component
public class CredentialCipher {

    private static final String FORMAT_VERSION = "v1";
    private static final int IV_LENGTH = 12;

    private final ProjectAuthProperties properties;
    private final SecureRandom secureRandom = new SecureRandom();

    /**
     * 绑定部署提供的主密钥配置，供加密和历史数据读取使用。
     *
     * @param properties 项目鉴权配置
     */
    public CredentialCipher(ProjectAuthProperties properties) {
        this.properties = properties;
    }

    /**
     * 使用当前密钥和独立随机初始向量加密 UTF-8 文本，保存认证标签。
     *
     * @param value 需要持久化的原始凭据
     * @return 含版本、密钥标识及 Base64 载荷的密文，null 保持为空
     */
    public String encrypt(String value) {
        if (value == null) {
            return null;
        }
        String keyId = properties.getActiveKeyId();
        try {
            byte[] iv = new byte[IV_LENGTH];
            secureRandom.nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, keyForId(keyId), new GCMParameterSpec(128, iv));
            byte[] encrypted = cipher.doFinal(value.getBytes(StandardCharsets.UTF_8));
            byte[] payload = ByteBuffer.allocate(iv.length + encrypted.length)
                    .put(iv)
                    .put(encrypted)
                    .array();
            return FORMAT_VERSION + ":" + keyId + ":" + Base64.getEncoder().encodeToString(payload);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Unable to encrypt project credential", e);
        }
    }

    /**
     * 校验密文格式，按其中的密钥标识解密并验证完整性。未知格式或校验失败时拒绝使用。
     *
     * @param value 读取到的完整凭据密文
     * @return 还原的 UTF-8 文本，null 保持为空
     */
    public String decrypt(String value) {
        if (value == null) {
            return null;
        }
        String[] parts = value.split(":", 3);
        if (parts.length != 3 || !FORMAT_VERSION.equals(parts[0])) {
            throw new IllegalArgumentException("Unsupported credential ciphertext format");
        }
        try {
            byte[] payload = Base64.getDecoder().decode(parts[2]);
            if (payload.length <= IV_LENGTH) {
                throw new IllegalArgumentException("Invalid credential ciphertext");
            }
            byte[] iv = new byte[IV_LENGTH];
            byte[] encrypted = new byte[payload.length - IV_LENGTH];
            System.arraycopy(payload, 0, iv, 0, iv.length);
            System.arraycopy(payload, iv.length, encrypted, 0, encrypted.length);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, keyForId(parts[1]), new GCMParameterSpec(128, iv));
            return new String(cipher.doFinal(encrypted), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new IllegalArgumentException("Unable to decrypt project credential", e);
        }
    }

    /**
     * 为凭据检索生成定位摘要，鉴权类型参与区分同名标识。
     *
     * @param authType 鉴权方式编码
     * @param identifier 需要精确匹配的凭据标识
     * @return 类型及标识的 SHA-256 摘要，缺少任一项时为空
     */
    public String lookupKey(String authType, String identifier) {
        if (authType == null || identifier == null) {
            return null;
        }
        return sha256Hex(authType + ":" + identifier);
    }

    /**
     * 根据密文或当前配置中的标识读取主密钥材料，缺失时停止本次转换。
     *
     * @param keyId 已登记的主密钥标识
     * @return 供凭据读写使用的 AES 密钥
     */
    private SecretKeySpec keyForId(String keyId) {
        String material = properties.getMasterKeys().get(keyId);
        if (material == null || material.isEmpty()) {
            throw new IllegalStateException("Missing project authentication master key: " + keyId);
        }
        try {
            byte[] key = MessageDigest.getInstance("SHA-256")
                    .digest(material.getBytes(StandardCharsets.UTF_8));
            return new SecretKeySpec(key, "AES");
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Unable to initialize project authentication key", e);
        }
    }

    /**
     * 对凭据定位文本按 UTF-8 编码计算摘要。
     *
     * @param value 组合后的凭据定位文本
     * @return 小写十六进制 SHA-256 摘要
     */
    private String sha256Hex(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder builder = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                builder.append(String.format("%02x", b & 0xff));
            }
            return builder.toString();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Unable to hash project credential", e);
        }
    }
}
