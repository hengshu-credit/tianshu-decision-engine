package com.hengshucredit.rule.client.auth;

import lombok.Data;

/**
 * SDK 向规则服务端发起请求时使用的凭据与短期令牌策略。按鉴权类型使用对应的工厂方法初始化。
 */
@Data
public class ClientAuthConfig {

    public static final String LEGACY_TOKEN = "LEGACY_TOKEN";
    public static final String BASIC = "BASIC";
    public static final String API_KEY = "API_KEY";
    public static final String HMAC_SHA256 = "HMAC_SHA256";
    public static final String GLOBAL_KEY = "GLOBAL_KEY";

    private String authType;
    private String legacyToken;
    private String username;
    private String password;
    private String apiKey;
    private String apiKeyPlacement = "HEADER";
    private String apiKeyParameterName = "X-Rule-Api-Key";
    private String accessKey;
    private String hmacSecret;
    private String globalKeyId = "default";
    private String globalPrivateKey;
    private boolean tokenExchangeEnabled = true;
    private int refreshAheadSeconds = 60;

    /**
     * 沿用项目令牌直接发送 X-Rule-Token，关闭令牌交换。
     *
     * @param token 服务端签发的项目访问令牌
     * @return 兼容旧接入方式的认证配置
     */
    public static ClientAuthConfig legacyToken(String token) {
        ClientAuthConfig config = new ClientAuthConfig();
        config.setAuthType(LEGACY_TOKEN);
        config.setLegacyToken(token);
        config.setTokenExchangeEnabled(false);
        return config;
    }

    /**
     * 配置 Basic 凭据，默认用它向服务端交换短期令牌。
     *
     * @param username 项目认证用户名
     * @param password 对应的认证密码
     * @return 供请求认证器使用的 Basic 配置
     */
    public static ClientAuthConfig basic(String username, String password) {
        ClientAuthConfig config = new ClientAuthConfig();
        config.setAuthType(BASIC);
        config.setUsername(username);
        config.setPassword(password);
        return config;
    }

    /**
     * 指定 API Key 的传输位置和参数名，默认启用令牌交换。
     *
     * @param parameterName 请求头名或查询参数名
     * @param apiKey 项目访问密钥
     * @param placement QUERY 表示查询参数，HEADER 表示请求头
     * @return 携带 API Key 的认证配置
     */
    public static ClientAuthConfig apiKey(String parameterName, String apiKey, String placement) {
        ClientAuthConfig config = new ClientAuthConfig();
        config.setAuthType(API_KEY);
        config.setApiKeyParameterName(parameterName);
        config.setApiKey(apiKey);
        config.setApiKeyPlacement(placement);
        return config;
    }

    /**
     * 配置项目请求签名，默认在令牌交换时使用。
     *
     * @param accessKey 服务端识别项目凭据的访问标识
     * @param hmacSecret 双方共享的签名密钥
     * @return 采用 HMAC-SHA256 的认证配置
     */
    public static ClientAuthConfig hmac(String accessKey, String hmacSecret) {
        ClientAuthConfig config = new ClientAuthConfig();
        config.setAuthType(HMAC_SHA256);
        config.setAccessKey(accessKey);
        config.setHmacSecret(hmacSecret);
        return config;
    }

    /**
     * 使用 Ed25519 私钥访问服务端配置的全部规则。
     *
     * @param keyId 上游查找验签公钥的密钥标识
     * @param privateKey 客户端持有的 Ed25519 签名私钥
     * @return 每次请求直接签名且关闭令牌交换的全局认证配置
     */
    public static ClientAuthConfig globalKey(String keyId, String privateKey) {
        ClientAuthConfig config = new ClientAuthConfig();
        config.setAuthType(GLOBAL_KEY);
        config.setGlobalKeyId(keyId);
        config.setGlobalPrivateKey(privateKey);
        config.setTokenExchangeEnabled(false);
        return config;
    }

    /**
     * 使用默认密钥标识配置全局签名。
     *
     * @param privateKey 客户端持有的 Ed25519 签名私钥
     * @return 密钥标识为 default 的全局认证配置
     */
    public static ClientAuthConfig globalKey(String privateKey) {
        return globalKey("default", privateKey);
    }
}
