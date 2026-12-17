package com.hengshucredit.rule.server.service;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** 复用外数鉴权令牌并处理到期刷新，避免同一身份重复请求令牌。 */
@Component
public class ExternalTokenCache {

    private static final long EXPIRY_SAFETY_MILLIS = 1000L;

    private final ExternalCallProperties properties;
    private final ExternalTokenDistributedStore distributedStore;
    private final LinkedHashMap<String, CachedToken> localCache = new LinkedHashMap<>(16, 0.75F, true);
    private final ConcurrentHashMap<String, CompletableFuture<CachedToken>> inFlight = new ConcurrentHashMap<>();

    /**
     * 使用默认配置完成外数访问令牌缓存的初始化。
     *
     * @param properties 当前环境的配置项
     * @param distributedStoreProvider 分布式存储提供方
     */
    @Autowired
    public ExternalTokenCache(ExternalCallProperties properties,
                              ObjectProvider<RedisExternalTokenStore> distributedStoreProvider) {
        this(properties, distributedStoreProvider.getIfAvailable());
    }

    /**
     * 初始化外数访问令牌缓存所需的协作组件。
     *
     * @param properties 当前环境的配置项
     * @param distributedStore 外数访问令牌分布式存储组件
     */
    ExternalTokenCache(ExternalCallProperties properties, ExternalTokenDistributedStore distributedStore) {
        this.properties = properties;
        this.distributedStore = distributedStore;
    }

    /**
     * 读取或加载。
     *
     * @param cacheKey 缓存读写使用的键
     * @param forceRefresh 是否强制刷新
     * @param loader 加载器
     * @return 缓存命中或新获取的可用令牌
     */
    public String getOrLoad(String cacheKey, boolean forceRefresh, TokenLoader loader) {
        return getOrLoadResult(cacheKey, forceRefresh, loader).token;
    }

    /**
     * 查询可用令牌，必要时发起刷新并保留缓存状态。调用入口见 {@code getOrLoad}。
     *
     * @param cacheKey 缓存读写使用的键
     * @param forceRefresh 是否强制刷新
     * @param loader 加载器
     * @return 令牌结果
     */
    public TokenResult getOrLoadResult(String cacheKey, boolean forceRefresh, TokenLoader loader) {
        if (cacheKey == null || cacheKey.trim().isEmpty()) {
            throw new IllegalArgumentException("Token cache key must not be blank");
        }
        if (forceRefresh) {
            invalidate(cacheKey);
        } else {
            CachedToken cached = getLocal(cacheKey);
            if (isUsable(cached)) {
                return new TokenResult(cached, "L1_HIT");
            }
            cached = getDistributed(cacheKey);
            if (isUsable(cached)) {
                putLocal(cacheKey, cached);
                return new TokenResult(cached, "L2_HIT");
            }
        }

        CompletableFuture<CachedToken> created = new CompletableFuture<>();
        CompletableFuture<CachedToken> existing = inFlight.putIfAbsent(cacheKey, created);
        if (existing != null) {
            return new TokenResult(await(existing), "COALESCED");
        }
        try {
            TokenResult loaded = loadWithDistributedLock(cacheKey, forceRefresh, loader);
            created.complete(loaded.cachedToken);
            return loaded;
        } catch (Throwable e) {
            created.completeExceptionally(e);
            throw propagate(e);
        } finally {
            inFlight.remove(cacheKey, created);
        }
    }

    /**
     * 清除指定身份的旧令牌。调用入口见 {@code getOrLoadResult}。
     *
     * @param cacheKey 缓存读写使用的键
     */
    public void invalidate(String cacheKey) {
        synchronized (localCache) {
            localCache.remove(cacheKey);
        }
        if (distributedStore != null) {
            try {
                distributedStore.invalidate(cacheKey);
            } catch (RuntimeException ignored) {
                // Redis failure must not prevent a provider token refresh.
            }
        }
    }

    /**
     * 统计本机缓存的令牌条数。
     *
     * @return 本机缓存的令牌条数
     */
    int localSize() {
        synchronized (localCache) {
            return localCache.size();
        }
    }

    /**
     * 取得分布式锁后再次核对缓存并加载令牌。供 {@code getOrLoadResult} 使用。
     *
     * @param cacheKey 缓存读写使用的键
     * @param forceRefresh 是否强制刷新
     * @param loader 加载器
     * @return 令牌结果
     * @throws Exception 刷新访问令牌失败
     */
    private TokenResult loadWithDistributedLock(String cacheKey, boolean forceRefresh,
                                                TokenLoader loader) throws Exception {
        if (distributedStore == null) {
            return loadedResult(loadAndCache(cacheKey, loader, false), forceRefresh);
        }
        String owner = UUID.randomUUID().toString();
        boolean locked;
        try {
            locked = distributedStore.tryLock(cacheKey, owner, properties.getTokenDistributedLockSeconds());
        } catch (RuntimeException redisFailure) {
            return loadedResult(loadAndCache(cacheKey, loader, false), forceRefresh);
        }
        try {
            if (locked) {
                CachedToken cached = getDistributed(cacheKey);
                if (isUsable(cached)) {
                    putLocal(cacheKey, cached);
                    return new TokenResult(cached, "L2_HIT");
                }
                return loadedResult(loadAndCache(cacheKey, loader, true), forceRefresh);
            }
            long waitMillis = boundedWaitMillis();
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMillis);
            do {
                CachedToken cached = getDistributed(cacheKey);
                if (isUsable(cached)) {
                    putLocal(cacheKey, cached);
                    return new TokenResult(cached, "L2_HIT");
                }
                if (waitMillis == 0 || System.nanoTime() >= deadline) {
                    break;
                }
                Thread.sleep(Math.min(25L, Math.max(1L,
                        TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()))));
            } while (System.nanoTime() < deadline);
            return loadedResult(loadAndCache(cacheKey, loader, true), forceRefresh);
        } finally {
            if (locked) {
                try {
                    distributedStore.unlock(cacheKey, owner);
                } catch (RuntimeException ignored) {
                    // The Redis lock has a short TTL and is owner-checked on release.
                }
            }
        }
    }

    /**
     * 将新获取的令牌和缓存状态组合为结果。供 {@code loadWithDistributedLock} 使用。
     *
     * @param token 用于核验访问身份的令牌
     * @param forceRefresh 是否强制刷新
     * @return 令牌结果
     */
    private TokenResult loadedResult(CachedToken token, boolean forceRefresh) {
        return new TokenResult(token, forceRefresh ? "REFRESH" : "FETCH");
    }

    /**
     * 从供应商获取令牌并保存有效期。供 {@code loadWithDistributedLock} 使用。
     *
     * @param cacheKey 缓存读写使用的键
     * @param loader 加载器
     * @param writeDistributed 是否写入分布式
     * @return 已缓存的令牌
     * @throws Exception 刷新访问令牌失败
     */
    private CachedToken loadAndCache(String cacheKey, TokenLoader loader, boolean writeDistributed) throws Exception {
        CachedToken loaded = loader.load();
        if (loaded == null || loaded.token == null || loaded.token.trim().isEmpty()) {
            throw new IllegalStateException("Token interface returned an empty token");
        }
        if (isUsable(loaded)) {
            putLocal(cacheKey, loaded);
            if (writeDistributed && distributedStore != null) {
                try {
                    distributedStore.put(cacheKey, loaded);
                } catch (RuntimeException ignored) {
                    // L1 caching and the provider result remain usable when Redis is unavailable.
                }
            }
        }
        return loaded;
    }

    /**
     * 读取共享存储中的令牌。供 {@code loadWithDistributedLock} 使用。
     *
     * @param cacheKey 缓存读写使用的键
     * @return 已缓存的令牌，无可用值时返回 null
     */
    private CachedToken getDistributed(String cacheKey) {
        if (distributedStore == null) {
            return null;
        }
        try {
            return distributedStore.get(cacheKey);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    /**
     * 读取当前进程缓存的令牌。供 {@code getOrLoadResult} 使用。
     *
     * @param cacheKey 缓存读写使用的键
     * @return 已缓存的令牌，无可用值时返回 null
     */
    private CachedToken getLocal(String cacheKey) {
        synchronized (localCache) {
            CachedToken cached = localCache.get(cacheKey);
            if (!isUsable(cached)) {
                localCache.remove(cacheKey);
                return null;
            }
            return cached;
        }
    }

    /**
     * 将令牌和可使用期限写入本地缓存。供 {@code loadAndCache} 使用。
     *
     * @param cacheKey 缓存读写使用的键
     * @param token 用于核验访问身份的令牌
     */
    private void putLocal(String cacheKey, CachedToken token) {
        synchronized (localCache) {
            localCache.put(cacheKey, token);
            int maxEntries = Math.max(1, properties.getTokenCacheMaxEntries());
            Iterator<Map.Entry<String, CachedToken>> iterator = localCache.entrySet().iterator();
            while (localCache.size() > maxEntries && iterator.hasNext()) {
                iterator.next();
                iterator.remove();
            }
        }
    }

    /**
     * 判断令牌是否仍在允许使用的时间窗内。供 {@code loadAndCache} 使用。
     *
     * @param token 用于核验访问身份的令牌
     * @return 令牌是否仍在允许使用的时间窗内
     */
    private boolean isUsable(CachedToken token) {
        return token != null && token.token != null && !token.token.isEmpty()
                && token.usableExpiresAtMillis - EXPIRY_SAFETY_MILLIS > System.currentTimeMillis();
    }

    /**
     * 按剩余超时预算限制等待时长。供 {@code await} 使用。
     *
     * @return 有界等待毫秒数
     */
    private long boundedWaitMillis() {
        long configured = Math.max(0L, properties.getTokenDistributedWaitMillis());
        int requestRemaining = RequestDeadlineContext.remainingMillis();
        return Math.min(configured, requestRemaining == Integer.MAX_VALUE ? configured : requestRemaining);
    }

    /**
     * 等待同一身份正在进行的令牌加载。供 {@code getOrLoadResult} 使用。
     *
     * @param future 异步结果
     * @return 已缓存的令牌
     */
    private CachedToken await(CompletableFuture<CachedToken> future) {
        try {
            long waitMillis = boundedWaitMillis();
            return future.get(waitMillis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for token refresh", e);
        } catch (ExecutionException e) {
            throw propagate(e.getCause());
        } catch (TimeoutException e) {
            throw new IllegalStateException("Timed out waiting for token refresh", e);
        }
    }

    /**
     * 将加载失败传递给等待方。供 {@code await} 使用。
     *
     * @param error 捕获的{@code Throwable}，用于保留原始失败原因
     * @return 包含失败原因的 {@code RuntimeException} 实例
     */
    private RuntimeException propagate(Throwable error) {
        if (error instanceof RuntimeException) {
            return (RuntimeException) error;
        }
        return new IllegalStateException(error == null ? "Token refresh failed" : error.getMessage(), error);
    }

    /** 在缺少可用缓存时获取供应商令牌。 */
    @FunctionalInterface
    public interface TokenLoader {
        /**
         * 调用实际的令牌获取逻辑。
         *
         * @return 已缓存的令牌
         * @throws Exception 刷新访问令牌失败
         */
        CachedToken load() throws Exception;
    }

    /** 外数访问令牌缓存使用的已缓存的令牌。 */
    public static final class CachedToken {
        private final String token;
        private final long expiresAtMillis;
        private final long usableExpiresAtMillis;

        /**
         * 构造已缓存的令牌，供外数访问令牌缓存使用。
         *
         * @param token 用于核验访问身份的令牌
         * @param expiresAtMillis 到期时间毫秒
         */
        public CachedToken(String token, long expiresAtMillis) {
            this(token, expiresAtMillis, expiresAtMillis);
        }

        /**
         * 构造已缓存的令牌，供外数访问令牌缓存使用。
         *
         * @param token 用于核验访问身份的令牌
         * @param expiresAtMillis 到期时间毫秒
         * @param usableExpiresAtMillis 可用的到期时间毫秒
         */
        public CachedToken(String token, long expiresAtMillis, long usableExpiresAtMillis) {
            this.token = token;
            this.expiresAtMillis = expiresAtMillis;
            this.usableExpiresAtMillis = Math.min(expiresAtMillis, usableExpiresAtMillis);
        }

        /**
         * 读取令牌。
         *
         * @return 用于核验访问身份的令牌
         */
        public String getToken() {
            return token;
        }

        /**
         * 读取到期时间毫秒。
         *
         * @return 到期时间毫秒
         */
        public long getExpiresAtMillis() {
            return expiresAtMillis;
        }

        /**
         * 读取可用的到期时间毫秒。
         *
         * @return 可用的到期时间毫秒
         */
        public long getUsableExpiresAtMillis() {
            return usableExpiresAtMillis;
        }
    }

    /** 返回可用令牌及本次获取令牌使用的缓存状态。 */
    public static final class TokenResult {
        private final CachedToken cachedToken;
        private final String token;
        private final String cacheStatus;

        /**
         * 构造令牌结果，供外数访问令牌缓存使用。
         *
         * @param cachedToken 已缓存的令牌
         * @param cacheStatus 缓存状态
         */
        private TokenResult(CachedToken cachedToken, String cacheStatus) {
            this.cachedToken = cachedToken;
            this.token = cachedToken.token;
            this.cacheStatus = cacheStatus;
        }

        /**
         * 读取令牌。
         *
         * @return 用于核验访问身份的令牌
         */
        public String getToken() {
            return token;
        }

        /**
         * 读取缓存状态。
         *
         * @return 缓存状态
         */
        public String getCacheStatus() {
            return cacheStatus;
        }
    }
}
