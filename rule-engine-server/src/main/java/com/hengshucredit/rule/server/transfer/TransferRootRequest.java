package com.hengshucredit.rule.server.transfer;

/**
 * 离线配置导出的单个起点，可跟随生产版或指定已核验的历史版本。
 *
 * @param resourceType 导出资源类别
 * @param resourceId 源端业务资源主键
 * @param versionMode LATEST 或 FIXED 选择策略
 * @param versionId 指定版本的记录主键，最新版可为空
 */
public record TransferRootRequest(String resourceType, Long resourceId, String versionMode, Long versionId) {
    public TransferRootRequest {
        if (versionMode == null) versionMode = "LATEST";
    }

    /**
     * 默认选择生产最新版作为导出起点。
     *
     * @param resourceType 治理资源类型
     * @param resourceId 业务资源主键
     */
    public TransferRootRequest(String resourceType, Long resourceId) { this(resourceType, resourceId, "LATEST", null); }
    /**
     * 校验起点类型和固定版本 ID，名单内容批次不得作为配置包起点。
     *
     * @return 已校验类型和主键的资源键
     */
    public TransferKey key() {
        try {
            if (versionMode != null && !java.util.Set.of("LATEST", "FIXED").contains(versionMode))
                throw new IllegalArgumentException("迁移版本方式无效");
            if ("FIXED".equals(versionMode) && (versionId == null || versionId <= 0))
                throw new IllegalArgumentException("迁移指定版本必须提供版本 ID");
            TransferResourceType type = TransferResourceType.valueOf(resourceType.trim().toUpperCase());
            if (type == TransferResourceType.LIST_RECORD_BATCH)
                throw new IllegalArgumentException("名单记录只能通过名单内容导出，不能进入配置迁移包");
            return new TransferKey(type, resourceId);
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException("离线导出资源类型或 ID 无效", invalid);
        }
    }
}
