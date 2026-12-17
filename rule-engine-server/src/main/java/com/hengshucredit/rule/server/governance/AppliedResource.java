package com.hengshucredit.rule.server.governance;

/**
 * 审批动作在目标业务表上的实际结果，后续版本登记及迁移引用替换以此处的主键为准。
 *
 * @param resourceId 实际保存的资源主键
 * @param versionNo 本次应用的业务版本号
 * @param effectiveStatus 应用后的生效状态
 * @param artifactId 本次关联的发布制品主键，可为空
 * @param fieldIdMapping 快照字段 ID 到目标库实际字段 ID 的映射
 */
public record AppliedResource(Long resourceId,
                              Integer versionNo,
                              String effectiveStatus,
                              Long artifactId,
                              java.util.Map<Long, Long> fieldIdMapping) {
    /**
     * 构造无需重映射子字段的落库结果。
     *
     * @param resourceId 业务资源主键
     * @param versionNo 业务版本号
     * @param effectiveStatus 资源生效状态
     * @param artifactId 关联制品主键，可为空
     */
    public AppliedResource(Long resourceId, Integer versionNo, String effectiveStatus, Long artifactId) {
        this(resourceId, versionNo, effectiveStatus, artifactId, java.util.Map.of());
    }

    /**
     * 固化实际落库身份并复制字段映射，供后续依赖重写。
     *
     * @param resourceId 业务资源主键
     * @param versionNo 业务版本号
     * @param effectiveStatus 资源生效状态
     * @param artifactId 关联制品主键，可为空
     * @param fieldIdMapping 提交时的字段 ID 到实际保存 ID 的映射
     */
    public AppliedResource {
        fieldIdMapping = java.util.Map.copyOf(fieldIdMapping);
    }
}
