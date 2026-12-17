package com.hengshucredit.rule.server.service;

/** 定义多节点共享外数访问令牌时的读取、写入与刷新约定。 */
interface ExternalTokenDistributedStore {
    /**
     * 读取指定的外数访问令牌分布式。
     *
     * @param cacheKey 缓存读写使用的键
     * @return 已缓存的令牌
     */
    ExternalTokenCache.CachedToken get(String cacheKey);

    /**
     * 按键写入外数访问令牌分布式。
     *
     * @param cacheKey 缓存读写使用的键
     * @param token 用于核验访问身份的令牌
     */
    void put(String cacheKey, ExternalTokenCache.CachedToken token);

    /**
     * 从共享缓存删除指定令牌。
     *
     * @param cacheKey 缓存读写使用的键
     */
    void invalidate(String cacheKey);

    /**
     * 尝试取得本次令牌刷新的分布式锁。
     *
     * @param cacheKey 缓存读写使用的键
     * @param owner 资源归属方
     * @param lockSeconds 锁，单位为秒
     * @return 本次操作是否成功
     */
    boolean tryLock(String cacheKey, String owner, long lockSeconds);

    /**
     * 释放当前持有的令牌刷新锁。
     *
     * @param cacheKey 缓存读写使用的键
     * @param owner 资源归属方
     */
    void unlock(String cacheKey, String owner);
}
