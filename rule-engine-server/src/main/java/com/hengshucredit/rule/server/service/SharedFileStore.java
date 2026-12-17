package com.hengshucredit.rule.server.service;

/** 不可变文件按摘要去重，业务层在读取前验证资源归属。 */
public interface SharedFileStore {
    /**
     * 写入可由其他节点读取的文件内容。
     *
     * @param reference 当前字段或资源引用
     * @param digest 用于核对内容一致性的摘要
     * @param content 资源内容
     */
    void put(String reference, String digest, byte[] content);
    /**
     * 清理暂存区中尚未完成的文件。
     *
     * @param assetId 素材主键
     * @param digest 用于核对内容一致性的摘要
     */
    void removePending(long assetId, String digest);
    /**
     * 从共享存储读取已经提交的内容。
     *
     * @param reference 当前字段或资源引用
     * @param digest 用于核对内容一致性的摘要
     * @param limit 本次读取的数量上限
     * @return 读取的字节数组
     */
    byte[] read(String reference, String digest, long limit);
}
