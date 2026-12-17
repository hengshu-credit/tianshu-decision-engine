package com.hengshucredit.rule.server.service;

/** 提供跨实例复用 SFTP 文件的缓存契约。 */
interface SftpFileDistributedCache {
    /**
     * 读取指定的SFTP文件分布式缓存。
     *
     * @param cacheKey 缓存读写使用的键
     * @return 已缓存的文件
     */
    CachedFile get(String cacheKey);

    /**
     * 按键写入SFTP文件分布式缓存。
     *
     * @param cacheKey 缓存读写使用的键
     * @param value 已缓存的文件
     */
    void put(String cacheKey, CachedFile value);

    /**
     * 按数据源主键清除跨节点共享的文件内容。
     *
     * @param datasourceId 数据源主键
     */
    void invalidateDatasource(Long datasourceId);

    /**
     * 封装SFTP文件分布式缓存使用的已缓存的文件。
     *
     * @param content 资源内容
     * @param expiresAtMillis 到期时间毫秒
     */
    record CachedFile(byte[] content, long expiresAtMillis) { }
}
