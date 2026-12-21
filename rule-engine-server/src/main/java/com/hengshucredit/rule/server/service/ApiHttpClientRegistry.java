package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.core.trace.ServiceTrace;
import com.hengshucredit.rule.model.entity.RuleExternalApiConfig;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.pool.PoolStats;
import org.apache.hc.core5.util.TimeValue;
import org.apache.hc.core5.util.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;

import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/** 按外数调用配置复用 HTTP 客户端及连接池，统一管理超时和资源回收。 */
@Component
public class ApiHttpClientRegistry {
    // 仅向部署方明确接入的下游发出内部追踪头。第三方仍保留本端的每次调用记录。
    private static final java.util.Set<String> TRACE_HOSTS = java.util.Arrays.stream(
            System.getenv().getOrDefault("TIANSHU_TRACE_HOSTS", "hengshu-supplier,example-supplier,server,router").split(","))
            .map(String::trim).map(s -> s.toLowerCase(java.util.Locale.ROOT)).collect(java.util.stream.Collectors.toUnmodifiableSet());

    private final ExternalCallProperties properties;
    private final LinkedHashMap<String, ClientEntry> clients = new LinkedHashMap<>(16, 0.75F, true);

    /** 使用默认配置完成外数HTTP连接池的初始化。 */
    public ApiHttpClientRegistry() {
        this(new ExternalCallProperties());
    }

    /**
     * 初始化外数HTTP连接池的运行参数。
     *
     * @param properties 外数调用共用的连接池容量与超时配置
     */
    @Autowired
    public ApiHttpClientRegistry(ExternalCallProperties properties) {
        this.properties = properties;
    }

    /**
     * 按连接参数租用HTTP客户端，使用结束后关闭租约。调用入口见 {@code ExternalApiInvokeService.exchangeHttp}。
     *
     * @param key 区分连接池的客户端缓存键
     * @param connectTimeoutMs 连接超时，单位为毫秒
     * @param readTimeoutMs 读取超时，单位为毫秒
     * @return 本次独占的客户端租约，使用后需要关闭
     */
    public ClientLease acquire(String key, int connectTimeoutMs, int readTimeoutMs) {
        return acquire(key, ClientSettings.defaults(properties, connectTimeoutMs, readTimeoutMs));
    }

    /**
     * 按连接参数租用HTTP客户端，使用结束后关闭租约。调用入口见 {@code ExternalApiInvokeService.exchangeHttp}。
     *
     * @param key 区分连接池的客户端缓存键
     * @param settings 本次租用要求的连接和超时设置
     * @return 本次独占的客户端租约，使用后需要关闭
     */
    public synchronized ClientLease acquire(String key, ClientSettings settings) {
        if (key == null || key.trim().isEmpty()) {
            throw new IllegalArgumentException("HTTP client key must not be blank");
        }
        ClientSettings normalized = settings.normalized();
        ClientEntry entry = clients.get(key);
        if (entry != null && entry.matches(normalized)) {
            entry.activeCount++;
            return new ClientLease(this, entry);
        }
        if (entry != null) {
            clients.remove(key);
            retire(entry);
        }
        if (!makeRoomForClient()) {
            throw new PoolBusyException();
        }
        ClientEntry created = createEntry(key, normalized);
        clients.put(key, created);
        created.activeCount++;
        return new ClientLease(this, created);
    }

    /**
     * 使指定连接池停止接受新租用，已借出的客户端由归还流程处理。
     * <p>调用入口见 {@code RuleExternalApiConfigService.removeApiConfig}。
     *
     * @param key 区分连接池的客户端缓存键
     */
    public synchronized void invalidate(String key) {
        ClientEntry entry = clients.remove(key);
        if (entry != null) {
            retire(entry);
        }
    }

    /**
     * 汇总当前组件的运行指标。
     *
     * @param key 区分连接池的客户端缓存键
     * @return 连接池指标
     */
    public synchronized PoolMetrics metrics(String key) {
        ClientEntry entry = clients.get(key);
        if (entry == null) {
            return new PoolMetrics(0, 0, 0, 0);
        }
        PoolStats stats = entry.connectionManager.getTotalStats();
        return new PoolMetrics(stats.getLeased(), stats.getAvailable(), stats.getPending(), stats.getMax());
    }

    /**
     * 读取当前缓存的客户端数量。
     *
     * @return 当前缓存的客户端数量
     */
    synchronized int size() {
        return clients.size();
    }

    /**
     * 在达到容量上限时尝试腾出客户端槽位。供 {@code acquire} 使用。
     *
     * @return 本次操作是否成功
     */
    private boolean makeRoomForClient() {
        int maxEntries = Math.max(1, properties.getHttpClientRegistryMaxEntries());
        if (clients.size() < maxEntries) {
            return true;
        }
        Iterator<Map.Entry<String, ClientEntry>> iterator = clients.entrySet().iterator();
        while (iterator.hasNext()) {
            ClientEntry candidate = iterator.next().getValue();
            if (candidate.activeCount == 0) {
                iterator.remove();
                retire(candidate);
                return true;
            }
        }
        return false;
    }

    /**
     * 按超时与连接限制创建客户端及池记录。供 {@code acquire} 使用。
     *
     * @param key 区分连接池的客户端缓存键
     * @param settings 本次租用要求的连接和超时设置
     * @return 客户端条目
     */
    private ClientEntry createEntry(String key, ClientSettings settings) {
        ConnectionConfig connectionConfig = ConnectionConfig.custom()
                .setConnectTimeout(Timeout.ofMilliseconds(settings.connectTimeoutMs))
                .setSocketTimeout(Timeout.ofMilliseconds(settings.readTimeoutMs))
                .setTimeToLive(TimeValue.ofSeconds(settings.connectionTtlSeconds))
                .build();
        PoolingHttpClientConnectionManager connectionManager =
                PoolingHttpClientConnectionManagerBuilder.create()
                        .setMaxConnTotal(settings.maxConnections)
                        .setMaxConnPerRoute(settings.maxConnectionsPerRoute)
                        .setDefaultConnectionConfig(connectionConfig)
                        .build();
        RequestConfig requestConfig = RequestConfig.custom()
                .setConnectionRequestTimeout(Timeout.ofMilliseconds(settings.connectionRequestTimeoutMs))
                .setResponseTimeout(Timeout.ofMilliseconds(settings.readTimeoutMs))
                .build();
        CloseableHttpClient client = HttpClients.custom()
                .setConnectionManager(connectionManager)
                .setDefaultRequestConfig(requestConfig)
                .addRequestInterceptorLast((request, entity, context) -> {
                    var target = org.apache.hc.client5.http.protocol.HttpClientContext.castOrCreate(context).getHttpRoute();
                    if (ServiceTrace.requestId() != null && target != null
                            && TRACE_HOSTS.contains(target.getTargetHost().getHostName().toLowerCase(java.util.Locale.ROOT))) {
                        request.setHeader(ServiceTrace.HEADER, ServiceTrace.requestId());
                        request.setHeader(ServiceTrace.PARENT, ServiceTrace.spanId());
                    }
                })
                .disableAutomaticRetries()
                .evictExpiredConnections()
                .evictIdleConnections(TimeValue.ofSeconds(settings.idleConnectionTimeoutSeconds))
                .build();
        RestTemplate restTemplate = new RestTemplate(new HttpComponentsClientHttpRequestFactory(client));
        return new ClientEntry(key, settings, connectionManager, client, restTemplate);
    }

    /**
     * 释放本次操作占用的资源。供 {@code close} 使用。
     *
     * @param entry 当前条目
     */
    private synchronized void release(ClientEntry entry) {
        if (entry.activeCount > 0) {
            entry.activeCount--;
        }
        if (entry.retired && entry.activeCount == 0) {
            shutdown(entry);
        }
    }

    /**
     * 将移出缓存的连接池转入回收流程。供 {@code acquire} 使用。
     *
     * @param entry 当前条目
     */
    private void retire(ClientEntry entry) {
        entry.retired = true;
        if (entry.activeCount == 0) {
            shutdown(entry);
        }
    }

    /**
     * 停止后台任务并释放持有的资源。供 {@code close} 使用。
     *
     * @param entry 当前条目
     */
    private void shutdown(ClientEntry entry) {
        if (entry.closed) {
            return;
        }
        entry.closed = true;
        try {
            entry.client.close();
        } catch (IOException ignored) {
            // Closing an obsolete pool must not affect request processing.
        }
        entry.connectionManager.close();
    }

    /** 关闭外数HTTP连接池，释放运行期间持有的资源。 */
    @PreDestroy
    public synchronized void close() {
        for (ClientEntry entry : clients.values()) {
            entry.retired = true;
            shutdown(entry);
        }
        clients.clear();
    }

    /** 供单次调用借用的HTTP客户端，使用后应关闭租约以归还连接。 */
    public static final class ClientLease implements AutoCloseable {
        private final ApiHttpClientRegistry registry;
        private ClientEntry entry;

        /**
         * 构造客户端租约，供外数HTTP连接池使用。
         *
         * @param registry 当前注册表
         * @param entry 当前条目
         */
        private ClientLease(ApiHttpClientRegistry registry, ClientEntry entry) {
            this.registry = registry;
            this.entry = entry;
        }

        /**
         * 返回当前租约关联的HTTP调用组件。
         *
         * @return 租约内可用的HTTP客户端
         */
        public RestTemplate getRestTemplate() {
            if (entry == null) {
                throw new IllegalStateException("HTTP client lease has been closed");
            }
            return entry.restTemplate;
        }

        /** 结束外数HTTP连接池的使用，释放本次调用占用的资源。 */
        @Override
        public void close() {
            ClientEntry current = entry;
            if (current != null) {
                entry = null;
                registry.release(current);
            }
        }
    }

    /** 描述复用同一HTTP客户端所需的连接参数。 */
    public static final class ClientSettings {
        private final int maxConnections;
        private final int maxConnectionsPerRoute;
        private final int connectionRequestTimeoutMs;
        private final int connectTimeoutMs;
        private final int readTimeoutMs;
        private final int idleConnectionTimeoutSeconds;
        private final int connectionTtlSeconds;

        /**
         * 构造客户端设置，供外数HTTP连接池使用。
         *
         * @param maxConnections 最大连接
         * @param maxConnectionsPerRoute 最大连接每路由
         * @param connectionRequestTimeoutMs 连接请求超时，单位为毫秒
         * @param connectTimeoutMs 连接超时，单位为毫秒
         * @param readTimeoutMs 读取超时，单位为毫秒
         * @param idleConnectionTimeoutSeconds 空闲连接超时，单位为秒
         * @param connectionTtlSeconds 连接有效期，单位为秒
         */
        public ClientSettings(int maxConnections, int maxConnectionsPerRoute,
                              int connectionRequestTimeoutMs, int connectTimeoutMs, int readTimeoutMs,
                              int idleConnectionTimeoutSeconds, int connectionTtlSeconds) {
            this.maxConnections = maxConnections;
            this.maxConnectionsPerRoute = maxConnectionsPerRoute;
            this.connectionRequestTimeoutMs = connectionRequestTimeoutMs;
            this.connectTimeoutMs = connectTimeoutMs;
            this.readTimeoutMs = readTimeoutMs;
            this.idleConnectionTimeoutSeconds = idleConnectionTimeoutSeconds;
            this.connectionTtlSeconds = connectionTtlSeconds;
        }

        /**
         * 根据外数调用配置生成客户端参数。
         *
         * @param config 外数接口的请求与响应配置
         * @param remainingTimeoutMs 剩余超时，单位为毫秒
         * @return 客户端配置
         */
        public static ClientSettings from(RuleExternalApiConfig config, int remainingTimeoutMs) {
            int remaining = positive(remainingTimeoutMs, 3000);
            return new ClientSettings(
                    value(config.getMaxConnections(), 100),
                    value(config.getMaxConnectionsPerRoute(), 100),
                    Math.min(value(config.getConnectionRequestTimeoutMs(), 100), remaining),
                    Math.min(value(config.getConnectTimeoutMs(), 500), remaining),
                    Math.min(value(config.getReadTimeoutMs(), value(config.getTimeoutMs(), 3000)), remaining),
                    value(config.getIdleConnectionTimeoutSeconds(), 30),
                    value(config.getConnectionTtlSeconds(), 300));
        }

        /**
         * 取得默认连接与读取限制。
         *
         * @param properties 外数调用共用的连接池容量与超时配置
         * @param connectTimeoutMs 连接超时，单位为毫秒
         * @param readTimeoutMs 读取超时，单位为毫秒
         * @return 客户端配置
         */
        private static ClientSettings defaults(ExternalCallProperties properties,
                                               int connectTimeoutMs, int readTimeoutMs) {
            int max = Math.max(1, properties.getHttpMaxRequests());
            return new ClientSettings(max, Math.max(1, Math.min(properties.getHttpMaxRequestsPerHost(), max)),
                    Math.max(1, connectTimeoutMs), Math.max(1, connectTimeoutMs), Math.max(1, readTimeoutMs),
                    (int) Math.max(1L, properties.getHttpKeepAliveSeconds()), 300);
        }

        /**
         * 将连接参数整理到支持的取值范围。
         *
         * @return 客户端配置
         */
        private ClientSettings normalized() {
            int max = clamp(maxConnections, 1, 10000);
            return new ClientSettings(max, clamp(maxConnectionsPerRoute, 1, max),
                    clamp(connectionRequestTimeoutMs, 1, 600000), clamp(connectTimeoutMs, 1, 600000),
                    clamp(readTimeoutMs, 1, 600000), clamp(idleConnectionTimeoutSeconds, 1, 3600),
                    clamp(connectionTtlSeconds, 1, 86400));
        }

        /**
         * 读取当前字段的值。
         *
         * @param value 待处理的数值
         * @param defaultValue 未指定时采用的默认值
         * @return 当前字段的值
         */
        private static int value(Integer value, int defaultValue) {
            return value == null ? defaultValue : value;
        }

        /**
         * 检查数值是否大于零。
         *
         * @param value 待处理的数值
         * @param defaultValue 未指定时采用的默认值
         * @return 有效的正数，非正数时使用默认值
         */
        private static int positive(int value, int defaultValue) {
            return value <= 0 ? defaultValue : value;
        }

        /**
         * 把给定数值限制在上下界之内。
         *
         * @param value 待处理的数值
         * @param min 最小
         * @param max 最大
         * @return 限制在上下界内的数值
         */
        private static int clamp(int value, int min, int max) {
            return Math.max(min, Math.min(value, max));
        }

        /**
         * 判断两个对象在当前比较规则下是否相同。
         *
         * @param other 另一方
         * @return 两个对象是否相等
         */
        @Override
        public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof ClientSettings)) return false;
            ClientSettings that = (ClientSettings) other;
            return maxConnections == that.maxConnections
                    && maxConnectionsPerRoute == that.maxConnectionsPerRoute
                    && connectionRequestTimeoutMs == that.connectionRequestTimeoutMs
                    && connectTimeoutMs == that.connectTimeoutMs
                    && readTimeoutMs == that.readTimeoutMs
                    && idleConnectionTimeoutSeconds == that.idleConnectionTimeoutSeconds
                    && connectionTtlSeconds == that.connectionTtlSeconds;
        }

        /**
         * 计算与相等性判断一致的散列值。
         *
         * @return 用于散列集合的哈希值
         */
        @Override
        public int hashCode() {
            int result = maxConnections;
            result = 31 * result + maxConnectionsPerRoute;
            result = 31 * result + connectionRequestTimeoutMs;
            result = 31 * result + connectTimeoutMs;
            result = 31 * result + readTimeoutMs;
            result = 31 * result + idleConnectionTimeoutSeconds;
            return 31 * result + connectionTtlSeconds;
        }
    }

    /** 外数HTTP连接池使用的连接池指标。 */
    public static final class PoolMetrics {
        private final int leased;
        private final int available;
        private final int pending;
        private final int max;

        /**
         * 构造连接池指标，供外数HTTP连接池使用。
         *
         * @param leased 当前借用数量
         * @param available 可用
         * @param pending 待处理
         * @param max 最大
         */
        private PoolMetrics(int leased, int available, int pending, int max) {
            this.leased = leased;
            this.available = available;
            this.pending = pending;
            this.max = max;
        }

        /**
         * 读取正在使用的连接数。
         *
         * @return 已借出的连接数
         */
        public int getLeased() { return leased; }
        /**
         * 读取仍可借用的连接数。
         *
         * @return 当前可借用的连接数
         */
        public int getAvailable() { return available; }
        /**
         * 读取等待连接的请求数。
         *
         * @return 等待连接的请求数
         */
        public int getPending() { return pending; }
        /**
         * 读取连接池配置的容量上限。
         *
         * @return 允许建立的最大连接数
         */
        public int getMax() { return max; }
    }

    /** 可借用的连接不足时向调用方报告容量问题。 */
    public static final class PoolBusyException extends IllegalStateException {
        /** 保留失败原因和相关上下文，供调用方识别异常并决定后续处理方式。 */
        private PoolBusyException() {
            super("HTTP client registry is full of active pools");
        }

        /**
         * 读取错误类型。
         *
         * @return 错误类型
         */
        public String getErrorType() {
            return "API_CONNECTION_POOL_BUSY";
        }
    }

    /** 关联HTTP客户端、配置和当前租用状态。 */
    private static final class ClientEntry {
        private final String key;
        private final ClientSettings settings;
        private final PoolingHttpClientConnectionManager connectionManager;
        private final CloseableHttpClient client;
        private final RestTemplate restTemplate;
        private int activeCount;
        private boolean retired;
        private boolean closed;

        /**
         * 构造客户端条目，供外数HTTP连接池使用。
         *
         * @param key 区分连接池的客户端缓存键
         * @param settings 本次租用要求的连接和超时设置
         * @param connectionManager 连接管理器
         * @param client 调用客户端
         * @param restTemplate REST模板
         */
        private ClientEntry(String key, ClientSettings settings,
                            PoolingHttpClientConnectionManager connectionManager,
                            CloseableHttpClient client, RestTemplate restTemplate) {
            this.key = key;
            this.settings = settings;
            this.connectionManager = connectionManager;
            this.client = client;
            this.restTemplate = restTemplate;
        }

        /**
         * 判断输入与当前条件是否匹配。
         *
         * @param settings 本次租用要求的连接和超时设置
         * @return 输入与当前条件是否匹配
         */
        private boolean matches(ClientSettings settings) {
            return !retired && !closed && this.settings.equals(settings);
        }
    }
}
