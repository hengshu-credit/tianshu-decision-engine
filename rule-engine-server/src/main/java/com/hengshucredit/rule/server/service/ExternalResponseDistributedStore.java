package com.hengshucredit.rule.server.service;

/** 定义跨实例共享外数响应的存取契约，调用方使用同一份请求标识查找缓存。 */
interface ExternalResponseDistributedStore {
    /**
     * 读取指定的外数响应分布式。
     *
     * @param apiConfigId 外数接口配置主键
     * @param cacheKey 缓存读写使用的键
     * @return 已缓存的响应
     */
    ExternalApiResponseCache.CachedResponse get(Long apiConfigId, String cacheKey);

    /**
     * 按键写入外数响应分布式。
     *
     * @param apiConfigId 外数接口配置主键
     * @param cacheKey 缓存读写使用的键
     * @param response 本次调用的响应
     */
    void put(Long apiConfigId, String cacheKey, ExternalApiResponseCache.CachedResponse response);

    /**
     * 使该接口已经共享的响应失效。
     *
     * @param apiConfigId 外数接口配置主键
     */
    void invalidateApi(Long apiConfigId);

    /**
     * 尝试取得指定请求的回源权。
     *
     * @param apiConfigId 外数接口配置主键
     * @param cacheKey 缓存读写使用的键
     * @param owner 资源归属方
     * @param leaseMillis 租约毫秒
     * @return 本次操作是否成功
     */
    boolean acquireLoad(Long apiConfigId, String cacheKey, String owner, long leaseMillis);

    /**
     * 释放本次回源占用。
     *
     * @param apiConfigId 外数接口配置主键
     * @param cacheKey 缓存读写使用的键
     * @param owner 资源归属方
     */
    void releaseLoad(Long apiConfigId, String cacheKey, String owner);
}
