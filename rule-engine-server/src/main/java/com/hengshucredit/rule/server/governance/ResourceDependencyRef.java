package com.hengshucredit.rule.server.governance;

/**
 * 受管资源在配置中显式声明的依赖，记录原始引用与版本选择，便于预检和审批追踪。
 *
 * @param targetResourceType 被引用的资源类别
 * @param targetResourceId 被引用的主键
 * @param refType 配置声明的引用类型
 * @param referencePath 源配置中的引用路径
 * @param relationType 资源关联的业务含义
 * @param required 是否为必要依赖
 * @param versionSelection 固定版本身份，跟随最新版时为空
 */
public record ResourceDependencyRef(String targetResourceType,
                                    Long targetResourceId,
                                    String refType,
                                    String referencePath,
                                    String relationType,
                                    boolean required,
                                    DependencyVersionSelection versionSelection) {
    /**
     * 描述跟随当前生效版本的普通资源引用。
     *
     * @param targetResourceType 被引用的资源类型
     * @param targetResourceId 被引用的业务资源主键
     * @param refType 引用所声明的字段或资源类型
     * @param referencePath 引用在源配置中的字段路径
     * @param relationType 依赖关系类别
     * @param required 是否为必需依赖
     */
    public ResourceDependencyRef(String targetResourceType, Long targetResourceId, String refType,
                                 String referencePath, String relationType, boolean required) {
        this(targetResourceType, targetResourceId, refType, referencePath, relationType, required, null);
    }
    /**
     * 校验目标类型和主键均已提供，同时保留引用位置和显式版本选择。
     *
     * @param targetResourceType 被引用的资源类型
     * @param targetResourceId 被引用的业务资源主键
     * @param refType 引用声明类型
     * @param referencePath 引用在源配置中的字段路径
     * @param relationType 依赖关系类别
     * @param required 是否为必需依赖
     * @param versionSelection 可选的固定版本身份
     */
    public ResourceDependencyRef {
        if (targetResourceType == null || targetResourceType.isBlank()) {
            throw new IllegalArgumentException("依赖资源类型不能为空");
        }
        if (targetResourceId == null) {
            throw new IllegalArgumentException("依赖资源ID不能为空");
        }
    }
}
