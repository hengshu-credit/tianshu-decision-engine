package com.hengshucredit.rule.client.spring;

import com.hengshucredit.rule.client.auth.ClientAuthConfig;
import com.hengshucredit.rule.client.log.LogReportTransport;
import lombok.Data;

/**
 * 规则引擎客户端Spring配置属性
 * Redis配置完全由客户端服务的spring.data.redis.*提供，无需额外配置
 */
@Data
public class RuleEngineClientProperties {
    private String serverUrl;
    private String appName = "default";
    private String projectCode;

    /**
     * 访问Token，用于服务端身份认证
     */
    private String token;
    private String authType;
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
    private int tokenRefreshAheadSeconds = 60;

    private int l1CacheMaxSize = 1000;
    private int httpTimeoutMs = 3000;
    private boolean logReportEnabled = true;
    private LogReportTransport logReportTransport = LogReportTransport.HTTP;
    private int logBufferSize = 500;
    private int logBatchSize = 50;
    private int logFlushIntervalMs = 5000;
    private String kafkaLogTopic = "rule-execution-log";
    private boolean kafkaHttpFallbackEnabled = true;
    /** 项目 ID，启动时自动从服务端同步函数定义（0 表示不同步函数） */
    private long projectId = 0;
    /** 是否开启表达式追踪，默认 true；关闭可提升执行性能 */
    private boolean traceEnabled = true;
    private boolean serverSideExecution = false;

    /**
     * 将 Spring 属性转换为上游身份，对非旧版令牌方式应用令牌交换开关。
     *
     * @return 包含提前刷新时间的认证配置，未选择有效身份时可为 null
     */
    public ClientAuthConfig toAuthConfig() {
        ClientAuthConfig auth;
        if (ClientAuthConfig.BASIC.equalsIgnoreCase(authType)) {
            auth = ClientAuthConfig.basic(username, password);
        } else if (ClientAuthConfig.API_KEY.equalsIgnoreCase(authType)) {
            auth = ClientAuthConfig.apiKey(apiKeyParameterName, apiKey, apiKeyPlacement);
        } else if (ClientAuthConfig.HMAC_SHA256.equalsIgnoreCase(authType)) {
            auth = ClientAuthConfig.hmac(accessKey, hmacSecret);
        } else if (ClientAuthConfig.GLOBAL_KEY.equalsIgnoreCase(authType)) {
            auth = ClientAuthConfig.globalKey(globalKeyId, globalPrivateKey);
        } else if (token != null && !token.isEmpty()) {
            auth = ClientAuthConfig.legacyToken(token);
        } else {
            return null;
        }
        if (!ClientAuthConfig.LEGACY_TOKEN.equals(auth.getAuthType())) {
            auth.setTokenExchangeEnabled(tokenExchangeEnabled);
        }
        auth.setRefreshAheadSeconds(tokenRefreshAheadSeconds);
        return auth;
    }
}
