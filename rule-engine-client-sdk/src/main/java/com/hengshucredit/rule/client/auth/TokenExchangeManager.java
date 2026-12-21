package com.hengshucredit.rule.client.auth;

import com.hengshucredit.rule.client.http.PlatformHttpResponses;
import com.hengshucredit.rule.client.http.RuleHttpException;
import com.alibaba.fastjson.JSONObject;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.Instant;
import java.util.concurrent.TimeUnit;

/**
 * 项目短期令牌的缓存与刷新管理。串行交换、提前刷新，失败后按宽限期决定能否继续使用旧令牌。
 */
public class TokenExchangeManager {

    private static final Logger log = LoggerFactory.getLogger(TokenExchangeManager.class);
    private static final MediaType JSON_TYPE = MediaType.parse("application/json; charset=utf-8");
    private static final long REFRESH_RETRY_BACKOFF_SECONDS = 5L;

    private final String tokenUrl;
    private final ClientAuthConfig authConfig;
    private final OkHttpClient httpClient;
    private final ClientRequestAuthenticator baseAuthenticator;
    private TokenState currentToken;
    private Instant nextRefreshAttemptAt;
    private IOException lastRefreshFailure;

    /**
     * 为项目创建独立的令牌缓存和 HTTP 客户端，交换请求使用基础认证。
     *
     * @param serverUrl 规则服务根地址
     * @param timeoutMs 连接、读取和整体请求超时，单位毫秒
     * @param authConfig 基础凭据及提前刷新秒数
     */
    public TokenExchangeManager(String serverUrl, int timeoutMs, ClientAuthConfig authConfig) {
        String baseUrl = serverUrl.endsWith("/")
                ? serverUrl.substring(0, serverUrl.length() - 1) : serverUrl;
        this.tokenUrl = baseUrl + "/api/rule/auth/token";
        this.authConfig = authConfig;
        this.httpClient = new OkHttpClient.Builder()
                .addInterceptor(new com.hengshucredit.rule.client.http.ServiceTraceInterceptor())
                .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .build();
        this.baseAuthenticator = new ClientRequestAuthenticator(authConfig, null);
    }

    /**
     * 串行刷新即将过期的令牌。刷新失败后退避 5 秒，宽限期内仍可使用旧令牌。
     *
     * @return 可直接拼入 Bearer 请求头的访问令牌
     * @throws IOException 刷新失败且没有处于宽限期内的旧令牌
     */
    public synchronized String getAccessToken() throws IOException {
        Instant now = currentInstant();
        int refreshAhead = Math.max(0, authConfig.getRefreshAheadSeconds());
        if (currentToken != null && now.isBefore(currentToken.getExpiresAt().minusSeconds(refreshAhead))) {
            return currentToken.getAccessToken();
        }
        if (nextRefreshAttemptAt != null && now.isBefore(nextRefreshAttemptAt)) {
            if (currentToken != null && !now.isAfter(currentToken.getGraceExpiresAt())) {
                return currentToken.getAccessToken();
            }
            throw lastRefreshFailure == null
                    ? new IOException("Project token refresh is temporarily unavailable")
                    : lastRefreshFailure;
        }
        try {
            TokenState refreshed = requestToken();
            if (refreshed == null || refreshed.getAccessToken() == null
                    || refreshed.getExpiresAt() == null || refreshed.getGraceExpiresAt() == null) {
                throw new IOException("Token endpoint returned an incomplete token");
            }
            currentToken = refreshed;
            nextRefreshAttemptAt = null;
            lastRefreshFailure = null;
            return currentToken.getAccessToken();
        } catch (IOException e) {
            Instant failureTime = currentInstant();
            nextRefreshAttemptAt = failureTime.plusSeconds(REFRESH_RETRY_BACKOFF_SECONDS);
            lastRefreshFailure = e;
            if (currentToken != null && !failureTime.isAfter(currentToken.getGraceExpiresAt())) {
                log.warn("Project token refresh failed; retaining the previous token during its grace period: {}",
                        e.getMessage());
                return currentToken.getAccessToken();
            }
            throw e;
        }
    }

    /**
     * 调用令牌端点并校验有效期与宽限期，均从发起请求的时刻起算。
     *
     * @return 包含访问令牌和两个截止时刻的快照
     * @throws IOException 调用失败或响应缺失有效的令牌及期限
     */
    protected TokenState requestToken() throws IOException {
        Instant requestStartedAt = currentInstant();
        Request request = new Request.Builder()
                .url(tokenUrl)
                .post(RequestBody.create("", JSON_TYPE))
                .build();
        request = baseAuthenticator.authenticateBase(request);
        try (Response response = httpClient.newCall(request).execute()) {
            JSONObject json = PlatformHttpResponses.read(response);
            PlatformHttpResponses.requireSuccess(response, json);
            if (!(json.get("data") instanceof JSONObject)) throw PlatformHttpResponses.invalid(response.code());
            JSONObject data = json.getJSONObject("data");
            Integer expiresInSeconds = data.getInteger("expiresInSeconds");
            Integer graceExpiresInSeconds = data.getInteger("graceExpiresInSeconds");
            if (expiresInSeconds != null && graceExpiresInSeconds != null
                    && expiresInSeconds > 0 && graceExpiresInSeconds >= expiresInSeconds
                    && data.get("accessToken") instanceof String token && !token.isBlank()) {
                return new TokenState(data.getString("accessToken"),
                        requestStartedAt.plusSeconds(expiresInSeconds),
                        requestStartedAt.plusSeconds(graceExpiresInSeconds));
            }
            throw PlatformHttpResponses.invalid(response.code());
        } catch (RuleHttpException e) {
            throw new ProjectTokenExchangeException(e.platformStatus(), e.getHttpStatus(), e.getTraceId()).mapExternal(e.externalMapping());
        } catch (IOException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new IOException("Unable to parse token endpoint response", e);
        }
    }

    /**
     * 为令牌到期、退避和宽限期判断提供统一时钟。
     *
     * @return 当前时刻
     */
    protected Instant currentInstant() {
        return Instant.now();
    }

    /**
     * 单次令牌交换产生的凭据及两个截止时刻，供提前刷新和失败退避判断。
     */
    public static class TokenState {
        private final String accessToken;
        private final Instant expiresAt;
        private final Instant graceExpiresAt;

        /**
         * 保存同一次交换返回的令牌及其使用期限。
         *
         * @param accessToken 上游签发的短期令牌
         * @param expiresAt 正常有效期截止时刻
         * @param graceExpiresAt 刷新失败时继续使用旧令牌的最晚时刻
         */
        public TokenState(String accessToken, Instant expiresAt, Instant graceExpiresAt) {
            this.accessToken = accessToken;
            this.expiresAt = expiresAt;
            this.graceExpiresAt = graceExpiresAt;
        }

        /**
         * 为业务请求读取本次交换的凭据。
         *
         * @return 不含 Bearer 前缀的访问令牌
         */
        public String getAccessToken() {
            return accessToken;
        }

        /**
         * 计算下一次提前刷新时间时读取常规期限。
         *
         * @return 正常有效期截止时刻
         */
        public Instant getExpiresAt() {
            return expiresAt;
        }

        /**
         * 判断刷新失败后旧令牌是否仍可使用。
         *
         * @return 允许继续使用旧令牌的最后时刻
         */
        public Instant getGraceExpiresAt() {
            return graceExpiresAt;
        }
    }
}
