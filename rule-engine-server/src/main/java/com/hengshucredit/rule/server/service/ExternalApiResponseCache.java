package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.hengshucredit.rule.model.entity.RuleExternalApiConfig;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/** 管理外数响应复用和有效期，区分已缓存响应与需要真实发出的请求。 */
@Component
public class ExternalApiResponseCache {

    private final ExternalCallProperties properties;
    private final ExternalResponseDistributedStore distributedStore;
    private final LongSupplier currentTimeMillis;
    private final LinkedHashMap<Long, ApiCache> caches = new LinkedHashMap<>(16, 0.75F, true);
    private final AtomicLong hits = new AtomicLong();
    private final AtomicLong staleHits = new AtomicLong();
    private final AtomicLong misses = new AtomicLong();
    private final AtomicLong coalesced = new AtomicLong();
    private final AtomicLong puts = new AtomicLong();

    /**
     * 使用默认配置完成外数接口响应缓存的初始化。
     *
     * @param properties 当前环境的配置项
     * @param storeProvider 存储提供方
     */
    @Autowired
    public ExternalApiResponseCache(ExternalCallProperties properties,
                                    ObjectProvider<RedisExternalResponseCacheStore> storeProvider) {
        this(properties, storeProvider.getIfAvailable(), System::currentTimeMillis);
    }

    /**
     * 初始化外数接口响应缓存所需的协作组件。
     *
     * @param properties 当前环境的配置项
     * @param distributedStore 外数响应分布式存储组件
     * @param currentTimeMillis 当前时间毫秒
     */
    ExternalApiResponseCache(ExternalCallProperties properties,
                             ExternalResponseDistributedStore distributedStore,
                             LongSupplier currentTimeMillis) {
        this.properties = properties;
        this.distributedStore = distributedStore;
        this.currentTimeMillis = currentTimeMillis;
    }

    /**
     * 按缓存键读取仍可用的响应。调用入口见 {@code ExternalApiInvokeService.invokeSelected}。
     *
     * @param config 外数接口的请求与响应配置
     * @param cacheKey 缓存读写使用的键
     * @return 缓存查询结果及其可用状态
     */
    public Lookup get(RuleExternalApiConfig config, String cacheKey) {
        if (config == null || config.getId() == null || cacheKey == null) return null;
        ApiCache apiCache = apiCache(config);
        CachedResponse cached = apiCache.cache.getIfPresent(cacheKey);
        long now = currentTimeMillis.getAsLong();
        if (cached == null && apiCache.settings.redisEnabled && distributedStore != null) {
            try {
                cached = distributedStore.get(config.getId(), cacheKey);
                if (cached != null) apiCache.cache.put(cacheKey, cached);
            } catch (RuntimeException ignored) {
                cached = null;
            }
        }
        if (cached == null) {
            misses.incrementAndGet();
            return null;
        }
        if (cached.staleUntilMillis < now) {
            apiCache.cache.invalidate(cacheKey);
            misses.incrementAndGet();
            return null;
        }
        boolean stale = now > cached.expiresAtMillis;
        if (stale) staleHits.incrementAndGet(); else hits.incrementAndGet();
        return new Lookup(copy(cached.response), stale);
    }

    /**
     * 保存本次调用的响应供后续复用。调用入口见 {@code ExternalApiInvokeService.invokeAndRecord}。
     *
     * @param config 外数接口的请求与响应配置
     * @param cacheKey 缓存读写使用的键
     * @param response 本次响应的字段和值
     */
    public void put(RuleExternalApiConfig config, String cacheKey, Map<String, Object> response) {
        if (config == null || config.getId() == null || cacheKey == null || response == null) return;
        int ttlSeconds = config.getResponseCacheSeconds() == null
                ? 0 : Math.max(0, config.getResponseCacheSeconds());
        if (ttlSeconds <= 0) return;
        ApiCache apiCache = apiCache(config);
        Map<String, Object> copied = copy(response);
        byte[] serialized = CanonicalJson.writeBytes(copied);
        if (serialized.length > apiCache.settings.maxBytes) return;
        long now = currentTimeMillis.getAsLong();
        long expiresAt = now + ttlSeconds * 1000L;
        long staleUntil = expiresAt + Math.max(0, config.getStaleCacheSeconds() == null
                ? 0 : config.getStaleCacheSeconds()) * 1000L;
        CachedResponse cached = new CachedResponse(copied, expiresAt, staleUntil);
        apiCache.cache.put(cacheKey, cached);
        puts.incrementAndGet();
        if (apiCache.settings.redisEnabled && distributedStore != null) {
            try {
                distributedStore.put(config.getId(), cacheKey, cached);
            } catch (RuntimeException ignored) {
                // Redis cache failures do not affect the provider result.
            }
        }
    }

    /**
     * 相同缓存键的并发请求共享一次回源。调用入口见 {@code ExternalApiInvokeService.invokeSelected}。
     *
     * @param config 外数接口的请求与响应配置
     * @param cacheKey 缓存读写使用的键
     * @param loader 需要调度执行且会返回结果的任务
     * @return 加载结果
     * @throws Exception 读取共享的回源结果失败
     */
    public LoadResult singleFlight(RuleExternalApiConfig config, String cacheKey,
                                   Callable<Map<String, Object>> loader) throws Exception {
        ApiCache apiCache = apiCache(config);
        CompletableFuture<Map<String, Object>> existing = apiCache.inFlight.get(cacheKey);
        if (existing != null) {
            coalesced.incrementAndGet();
            return new LoadResult(copy(await(existing)), true);
        }
        if (apiCache.inFlight.size() >= apiCache.settings.maxInFlight) {
            return loadOnce(config, cacheKey, apiCache, loader);
        }
        CompletableFuture<Map<String, Object>> created = new CompletableFuture<>();
        existing = apiCache.inFlight.putIfAbsent(cacheKey, created);
        if (existing != null) {
            coalesced.incrementAndGet();
            return new LoadResult(copy(await(existing)), true);
        }
        try {
            // 首次查缓存后若被挂起，前一个请求可能已在此期间发布结果并释放 inFlight。
            CachedResponse ready = apiCache.cache.getIfPresent(cacheKey);
            if (ready != null && currentTimeMillis.getAsLong() <= ready.expiresAtMillis) {
                coalesced.incrementAndGet();
                Map<String, Object> response = copy(ready.response);
                created.complete(copy(response));
                return new LoadResult(response, true);
            }
            var loaded = loadOnce(config, cacheKey, apiCache, loader);
            created.complete(copy(loaded.getResponse()));
            return loaded;
        } catch (Throwable e) {
            created.completeExceptionally(e);
            if (e instanceof Exception) throw (Exception) e;
            throw new IllegalStateException(e.getMessage(), e);
        } finally {
            apiCache.inFlight.remove(cacheKey, created);
        }
    }

    /**
     * 由取得加载权的调用方执行一次真实请求。供 {@code singleFlight} 使用。
     *
     * @param config 外数接口的请求与响应配置
     * @param key 查找或写入时使用的键
     * @param local 本地
     * @param loader 需要调度执行且会返回结果的任务
     * @return 加载结果
     * @throws TimeoutException 跨节点等待同一外数响应超过请求时限
     */
    private LoadResult loadOnce(RuleExternalApiConfig config, String key, ApiCache local,
                                Callable<Map<String, Object>> loader) throws Exception {
        if (!local.settings.redisEnabled || distributedStore == null) return new LoadResult(loader.call(), false);
        Integer configured = "ASYNC".equalsIgnoreCase(config.getRequestMode()) ? config.getAsyncTimeoutMs() : config.getTimeoutMs();
        long budget = Math.max(1, configured == null ? 3000 : configured);
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.min(budget, RequestDeadlineContext.remainingMillis()));
        Long id = config.getId();
        String owner = java.util.UUID.randomUUID().toString();
        boolean acquired = false;
        try {
            while (true) {
                CachedResponse cached;
                try {
                    acquired = distributedStore.acquireLoad(id, key, owner, budget + 2000L);
                    // Recheck after acquiring: another node may have populated the entry since our initial miss.
                    cached = distributedStore.get(id, key);
                } catch (RuntimeException unavailable) {
                    // Redis is an optional cache. Keep the individual order's normal provider/receipt policy.
                    return new LoadResult(loader.call(), false);
                }
                if (cached != null && currentTimeMillis.getAsLong() <= cached.expiresAtMillis) {
                    local.cache.put(key, cached);
                    coalesced.incrementAndGet();
                    return new LoadResult(copy(cached.response), true);
                }
                if (acquired) return new LoadResult(loader.call(), false);
                long remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                if (remaining <= 0) throw new TimeoutException("跨节点等待同一外数响应超过请求时限");
                Thread.sleep(Math.min(25, remaining));
            }
        } finally {
            if (acquired) {
                try { distributedStore.releaseLoad(id, key, owner); }
                catch (RuntimeException unavailable) { /* Ownership also expires after the request budget. */ }
            }
        }
    }

    /**
     * 使指定接口缓存的旧响应失效。调用入口见 {@code RuleExternalApiConfigService.removeApiConfig}。
     *
     * @param apiConfigId 外数接口配置主键
     */
    public synchronized void invalidate(Long apiConfigId) {
        if (apiConfigId == null) return;
        ApiCache removed = caches.remove(apiConfigId);
        if (removed != null) removed.cache.invalidateAll();
        if (distributedStore != null) {
            try {
                distributedStore.invalidateApi(apiConfigId);
            } catch (RuntimeException ignored) {
                // Cache invalidation remains best-effort when Redis is unavailable.
            }
        }
    }

    /**
     * 估算当前保存的响应数量。
     *
     * @param apiConfigId 外数接口配置主键
     * @return 当前保存的响应数量
     */
    synchronized long estimatedSize(Long apiConfigId) {
        ApiCache apiCache = caches.get(apiConfigId);
        return apiCache == null ? 0L : apiCache.cache.estimatedSize();
    }

    /**
     * 清理过期缓存。
     *
     * @param apiConfigId 外数接口配置主键
     */
    synchronized void cleanUp(Long apiConfigId) {
        ApiCache apiCache = caches.get(apiConfigId);
        if (apiCache != null) apiCache.cache.cleanUp();
    }

    /**
     * 读取当前缓存规模与运行状态。
     *
     * @return 当前缓存规模与运行状态
     */
    public synchronized Map<String, Object> snapshot() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("registeredApis", caches.size());
        result.put("hits", hits.get());
        result.put("staleHits", staleHits.get());
        result.put("misses", misses.get());
        result.put("coalesced", coalesced.get());
        result.put("puts", puts.get());
        return result;
    }

    /**
     * 取得指定接口的响应缓存。供 {@code put} 使用。
     *
     * @param config 外数接口的请求与响应配置
     * @return 接口缓存
     */
    private synchronized ApiCache apiCache(RuleExternalApiConfig config) {
        CacheSettings settings = CacheSettings.from(config);
        ApiCache existing = caches.get(config.getId());
        if (existing != null && existing.settings.equals(settings)) return existing;
        if (existing != null) existing.cache.invalidateAll();
        int maxRegistries = Math.max(1, properties.getResponseCacheRegistryMaxEntries());
        Iterator<Map.Entry<Long, ApiCache>> iterator = caches.entrySet().iterator();
        while (caches.size() >= maxRegistries && iterator.hasNext()) {
            ApiCache evicted = iterator.next().getValue();
            iterator.remove();
            evicted.cache.invalidateAll();
        }
        ApiCache created = new ApiCache(settings);
        caches.put(config.getId(), created);
        return created;
    }

    /**
     * 等待同一请求的回源结果。供 {@code singleFlight} 使用。
     *
     * @param future 异步结果
     * @return 可供调用方使用的响应数据
     * @throws Exception 读取共享的回源结果失败
     */
    private Map<String, Object> await(CompletableFuture<Map<String, Object>> future) throws Exception {
        try {
            int remaining = RequestDeadlineContext.remainingMillis();
            if (remaining == Integer.MAX_VALUE) return future.get();
            if (remaining <= 0) throw new TimeoutException("外数响应等待超过总超时");
            return future.get(remaining, TimeUnit.MILLISECONDS);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception) throw (Exception) cause;
            throw new IllegalStateException(cause == null ? "外数请求失败" : cause.getMessage(), cause);
        }
    }

    /**
     * 复制外数接口响应缓存，供后续处理使用。供 {@code put} 使用。
     *
     * @param value 待解析的键值数据
     * @return 可供调用方使用的响应数据
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> copy(Map<String, Object> value) {
        if (value == null) return new LinkedHashMap<>();
        return CanonicalJson.readSnapshot(CanonicalJson.write(value), LinkedHashMap.class);
    }

    /** 表示一次缓存查询的命中情况及可能返回的内容。 */
    public static final class Lookup {
        private final Map<String, Object> response;
        private final boolean stale;

        /**
         * 构造查询，供外数接口响应缓存使用。
         *
         * @param response 本次响应的字段和值
         * @param stale 是否过期
         */
        private Lookup(Map<String, Object> response, boolean stale) {
            this.response = response;
            this.stale = stale;
        }

        /**
         * 读取响应。
         *
         * @return 本次调用的响应
         */
        public Map<String, Object> getResponse() { return response; }
        /**
         * 判断是否为过期。
         *
         * @return 是否为过期
         */
        public boolean isStale() { return stale; }
    }

    /** 包含加载得到的内容和本次缓存命中情况。 */
    public static final class LoadResult {
        private final Map<String, Object> response;
        private final boolean shared;

        /**
         * 构造加载结果，供外数接口响应缓存使用。
         *
         * @param response 本次响应的字段和值
         * @param shared 是否共享
         */
        private LoadResult(Map<String, Object> response, boolean shared) {
            this.response = response;
            this.shared = shared;
        }

        /**
         * 读取响应。
         *
         * @return 本次调用的响应
         */
        public Map<String, Object> getResponse() { return response; }
        /**
         * 判断是否为共享。
         *
         * @return 是否为共享
         */
        public boolean isShared() { return shared; }
    }

    /** 外数接口响应缓存使用的已缓存的响应。 */
    public static final class CachedResponse {
        private final Map<String, Object> response;
        private final long expiresAtMillis;
        private final long staleUntilMillis;

        /**
         * 构造已缓存的响应，供外数接口响应缓存使用。
         *
         * @param response 本次响应的字段和值
         * @param expiresAtMillis 到期时间毫秒
         * @param staleUntilMillis 过期截止时间毫秒
         */
        public CachedResponse(Map<String, Object> response, long expiresAtMillis, long staleUntilMillis) {
            this.response = response;
            this.expiresAtMillis = expiresAtMillis;
            this.staleUntilMillis = staleUntilMillis;
        }

        /**
         * 读取响应。
         *
         * @return 本次调用的响应
         */
        public Map<String, Object> getResponse() { return response; }
        /**
         * 读取到期时间毫秒。
         *
         * @return 到期时间毫秒
         */
        public long getExpiresAtMillis() { return expiresAtMillis; }
        /**
         * 读取过期截止时间毫秒。
         *
         * @return 过期截止时间毫秒
         */
        public long getStaleUntilMillis() { return staleUntilMillis; }
    }

    /** 外数接口响应缓存使用的接口缓存。 */
    private static final class ApiCache {
        private final CacheSettings settings;
        private final Cache<String, CachedResponse> cache;
        private final ConcurrentHashMap<String, CompletableFuture<Map<String, Object>>> inFlight =
                new ConcurrentHashMap<>();

        /**
         * 构造接口缓存，供外数接口响应缓存使用。
         *
         * @param settings 缓存设置
         */
        private ApiCache(CacheSettings settings) {
            this.settings = settings;
            this.cache = Caffeine.newBuilder().maximumSize(settings.maxSize).build();
        }
    }

    /** 外数接口响应缓存使用的缓存设置。 */
    private static final class CacheSettings {
        private final int maxSize;
        private final int maxBytes;
        private final boolean redisEnabled;
        private final int maxInFlight;

        /**
         * 构造缓存设置，供外数接口响应缓存使用。
         *
         * @param maxSize 最大大小
         * @param maxBytes 最大字节数
         * @param redisEnabled 是否启用Redis共享存储
         * @param maxInFlight 最大内在途
         */
        private CacheSettings(int maxSize, int maxBytes, boolean redisEnabled, int maxInFlight) {
            this.maxSize = maxSize;
            this.maxBytes = maxBytes;
            this.redisEnabled = redisEnabled;
            this.maxInFlight = maxInFlight;
        }

        /**
         * 从接口配置解析响应缓存策略。
         *
         * @param config 外数接口的请求与响应配置
         * @return 缓存设置
         */
        private static CacheSettings from(RuleExternalApiConfig config) {
            int maxSize = config.getResponseCacheMaxSize() == null
                    ? 10000 : Math.max(1, config.getResponseCacheMaxSize());
            int maxConcurrent = config.getMaxConcurrent() == null ? 50 : Math.max(1, config.getMaxConcurrent());
            return new CacheSettings(maxSize,
                    config.getResponseCacheMaxBytes() == null ? 1048576
                            : Math.max(1024, config.getResponseCacheMaxBytes()),
                    Integer.valueOf(1).equals(config.getResponseCacheRedisEnabled()),
                    Math.max(1, Math.min(maxSize, maxConcurrent * 2)));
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
            if (!(other instanceof CacheSettings)) return false;
            CacheSettings that = (CacheSettings) other;
            return maxSize == that.maxSize && maxBytes == that.maxBytes
                    && redisEnabled == that.redisEnabled && maxInFlight == that.maxInFlight;
        }

        /**
         * 计算与相等性判断一致的散列值。
         *
         * @return 用于散列集合的哈希值
         */
        @Override
        public int hashCode() {
            int result = maxSize;
            result = 31 * result + maxBytes;
            result = 31 * result + (redisEnabled ? 1 : 0);
            return 31 * result + maxInFlight;
        }
    }
}
