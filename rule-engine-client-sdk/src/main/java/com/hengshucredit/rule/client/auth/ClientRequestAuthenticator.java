package com.hengshucredit.rule.client.auth;

import com.hengshucredit.rule.model.security.GlobalAccessSignature;
import okhttp3.HttpUrl;
import okhttp3.Request;
import okio.Buffer;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.Locale;
import java.util.UUID;

/**
 * SDK 上游请求认证器。按配置直接签名、附带项目凭据或使用交换得到的 Bearer 令牌。
 */
public class ClientRequestAuthenticator {

    private final ClientAuthConfig authConfig;
    private final TokenExchangeManager tokenExchangeManager;

    /**
     * 按客户端认证配置决定是否创建短期令牌管理器，首次请求时再交换令牌。
     *
     * @param serverUrl 规则服务根地址
     * @param timeoutMs 令牌请求超时，单位毫秒
     * @param authConfig 上游凭据，传 null 时保留原请求
     */
    public ClientRequestAuthenticator(String serverUrl, int timeoutMs, ClientAuthConfig authConfig) {
        this(authConfig, authConfig != null && authConfig.isTokenExchangeEnabled()
                ? new TokenExchangeManager(serverUrl, timeoutMs, authConfig)
                : null);
    }

    /**
     * 注入认证依赖。令牌端点自身使用空管理器以避免递归交换。
     *
     * @param authConfig 基础认证类型和凭据
     * @param tokenExchangeManager 短期令牌管理器，传 null 时直接使用基础认证
     */
    ClientRequestAuthenticator(ClientAuthConfig authConfig, TokenExchangeManager tokenExchangeManager) {
        this.authConfig = authConfig;
        this.tokenExchangeManager = tokenExchangeManager;
    }

    /**
     * 在发送前为请求添加 Bearer 令牌或基础认证信息。
     *
     * @param request 已确定路径、查询参数和请求体的请求
     * @return 带认证信息的新请求，无认证配置时返回原请求
     * @throws IOException 令牌交换或请求签名失败
     */
    public Request authenticate(Request request) throws IOException {
        if (authConfig == null) return request;
        if (tokenExchangeManager != null) {
            return request.newBuilder()
                    .header("Authorization", "Bearer " + tokenExchangeManager.getAccessToken())
                    .build();
        }
        return authenticateBase(request);
    }

    /**
     * 直接使用配置的凭据构造认证请求，供令牌交换端点和关闭交换的客户端使用。
     *
     * @param request 尚未附加本次认证信息的请求
     * @return 按认证方式补入请求头或查询参数的请求
     * @throws IOException 认证配置缺失、类型不支持或签名失败
     */
    Request authenticateBase(Request request) throws IOException {
        String authType = required(authConfig.getAuthType(), "Authentication type is required")
                .toUpperCase(Locale.ROOT);
        Request.Builder builder = request.newBuilder();
        if (ClientAuthConfig.LEGACY_TOKEN.equals(authType)) {
            return builder.header("X-Rule-Token",
                    required(authConfig.getLegacyToken(), "Legacy token is required")).build();
        }
        if (ClientAuthConfig.BASIC.equals(authType)) {
            String credentials = required(authConfig.getUsername(), "Basic username is required") + ":"
                    + required(authConfig.getPassword(), "Basic password is required");
            String encoded = Base64.getEncoder().encodeToString(credentials.getBytes(StandardCharsets.UTF_8));
            return builder.header("Authorization", "Basic " + encoded).build();
        }
        if (ClientAuthConfig.API_KEY.equals(authType)) {
            String name = required(authConfig.getApiKeyParameterName(), "API key parameter name is required");
            String value = required(authConfig.getApiKey(), "API key is required");
            if ("QUERY".equalsIgnoreCase(authConfig.getApiKeyPlacement())) {
                HttpUrl url = request.url().newBuilder().addQueryParameter(name, value).build();
                return builder.url(url).build();
            }
            return builder.header(name, value).build();
        }
        if (ClientAuthConfig.HMAC_SHA256.equals(authType)) {
            String accessKey = required(authConfig.getAccessKey(), "HMAC access key is required");
            String secret = required(authConfig.getHmacSecret(), "HMAC secret is required");
            String timestamp = String.valueOf(currentEpochSeconds());
            String nonce = generateNonce();
            String signature = sign(secret, request, timestamp, nonce);
            return builder.header("X-Rule-Access-Key", accessKey)
                    .header("X-Rule-Timestamp", timestamp)
                    .header("X-Rule-Nonce", nonce)
                    .header("X-Rule-Signature", signature)
                    .build();
        }
        if (ClientAuthConfig.GLOBAL_KEY.equals(authType)) {
            String keyId = required(authConfig.getGlobalKeyId(), "Global access key id is required");
            String privateKey = required(authConfig.getGlobalPrivateKey(), "Global access private key is required");
            String timestamp = String.valueOf(currentEpochSeconds());
            String nonce = generateNonce();
            String signature = signGlobal(privateKey, request, timestamp, nonce);
            return builder.header(GlobalAccessSignature.KEY_ID_HEADER, keyId)
                    .header(GlobalAccessSignature.TIMESTAMP_HEADER, timestamp)
                    .header(GlobalAccessSignature.NONCE_HEADER, nonce)
                    .header(GlobalAccessSignature.SIGNATURE_HEADER, signature)
                    .build();
        }
        throw new IOException("Unsupported authentication type: " + authType);
    }

    /**
     * 为本次请求签名取时间戳。
     *
     * @return 自 Unix 纪元起的秒数
     */
    protected long currentEpochSeconds() {
        return Instant.now().getEpochSecond();
    }

    /**
     * 为每次签名生成独立的随机串。
     *
     * @return 去掉连字符的 UUID
     */
    protected String generateNonce() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    /**
     * 按请求方法、编码路径、查询串、正文摘要、时间和随机串的顺序计算项目签名。
     *
     * @param secret 以 UTF-8 编码的共享密钥
     * @param request 待签名请求，正文须可重复写出
     * @param timestamp 时间戳请求头中的秒数文本
     * @param nonce 与请求头一致的一次性随机串
     * @return 小写十六进制 HMAC-SHA256 签名
     * @throws IOException 正文读取、摘要或签名计算失败
     */
    private String sign(String secret, Request request, String timestamp, String nonce) throws IOException {
        byte[] body = new byte[0];
        if (request.body() != null) {
            Buffer buffer = new Buffer();
            request.body().writeTo(buffer);
            body = buffer.readByteArray();
        }
        String canonical = request.method() + "\n"
                + request.url().encodedPath() + "\n"
                + valueOrEmpty(request.url().encodedQuery()) + "\n"
                + sha256Hex(body) + "\n"
                + timestamp + "\n"
                + nonce;
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return toHex(mac.doFinal(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IOException("Unable to sign HMAC request", e);
        }
    }

    /**
     * 使用全局访问协议签名，空请求体按零字节处理。
     *
     * @param privateKey Ed25519 签名私钥
     * @param request 待签名请求，正文须可重复写出
     * @param timestamp 时间戳请求头中的秒数文本
     * @param nonce 与请求头一致的一次性随机串
     * @return 可直接写入全局签名请求头的值
     * @throws IOException 读取正文或生成签名失败
     */
    private String signGlobal(String privateKey, Request request, String timestamp, String nonce) throws IOException {
        byte[] body = new byte[0];
        if (request.body() != null) {
            Buffer buffer = new Buffer();
            request.body().writeTo(buffer);
            body = buffer.readByteArray();
        }
        try {
            return GlobalAccessSignature.sign(privateKey, request.method(), request.url().encodedPath(),
                    valueOrEmpty(request.url().encodedQuery()), timestamp, nonce, body);
        } catch (RuntimeException e) {
            throw new IOException("Unable to sign global access request", e);
        }
    }

    /**
     * 为项目签名计算请求正文摘要。
     *
     * @param value 实际发送的正文原始字节
     * @return 小写十六进制 SHA-256 摘要
     * @throws IOException 无法计算摘要
     */
    private String sha256Hex(byte[] value) throws IOException {
        try {
            return toHex(MessageDigest.getInstance("SHA-256").digest(value));
        } catch (Exception e) {
            throw new IOException("Unable to hash request body", e);
        }
    }

    /**
     * 将摘要或签名字节编码为固定宽度的十六进制文本。
     *
     * @param value 待编码的字节序列
     * @return 每字节两位的小写十六进制串
     */
    private String toHex(byte[] value) {
        StringBuilder hex = new StringBuilder(value.length * 2);
        for (byte b : value) hex.append(String.format("%02x", b & 0xff));
        return hex.toString();
    }

    /**
     * 组装签名原文时为空查询部分保留占位。
     *
     * @param value URL 中已编码的查询串
     * @return 原查询串，null 时返回空串
     */
    private String valueOrEmpty(String value) {
        return value == null ? "" : value;
    }

    /**
     * 生成认证信息前检查必填凭据。
     *
     * @param value 待验证的配置值
     * @param message 校验失败时使用的提示
     * @return 未经裁剪的原值
     * @throws IOException 配置为 null 或仅含空白
     */
    private String required(String value, String message) throws IOException {
        if (value == null || value.trim().isEmpty()) throw new IOException(message);
        return value;
    }
}
