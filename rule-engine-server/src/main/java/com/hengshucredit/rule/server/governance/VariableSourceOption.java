package com.hengshucredit.rule.server.governance;

/**
 * 来源选择器使用的公开元数据。保存绑定以实际来源主键为准，编码和名称用于界面展示。
 *
 * @param id 来源资源主键
 * @param code 原始业务编码
 * @param name 来源展示名
 * @param scope 全局或项目作用范围
 * @param projectId 所属项目主键
 * @param parentId 上级数据源主键
 * @param parentName 上级数据源名称
 * @param listType 名单类型，其他来源可为空
 * @param displayVersion 当前生产业务版本号
 */
public record VariableSourceOption(
        Long id,
        String code,
        String name,
        String scope,
        Long projectId,
        Long parentId,
        String parentName,
        String listType,
        Integer displayVersion) {
    /**
     * 创建尚未补充生产版本号的来源选项。
     *
     * @param id 来源主键
     * @param code 业务编码
     * @param name 展示名称
     * @param scope 来源作用范围
     * @param projectId 所属项目主键
     * @param parentId 上级数据源主键
     * @param parentName 上级数据源名称
     * @param listType 名单类型，非名单来源可为空
     */
    public VariableSourceOption(Long id, String code, String name, String scope, Long projectId,
                                Long parentId, String parentName, String listType) {
        this(id, code, name, scope, projectId, parentId, parentName, listType, null);
    }

    /**
     * 保持来源身份和展示信息，补充当前生产版本。
     *
     * @param version 当前生效业务版本号
     * @return 带显示版本号的新选项
     */
    public VariableSourceOption withVersion(Integer version) {
        return new VariableSourceOption(id, code, name, scope, projectId, parentId, parentName, listType, version);
    }

    /**
     * 构造无需携带名单类别的来源选项。
     *
     * @param id 来源主键
     * @param code 业务编码
     * @param name 展示名称
     * @param scope 来源作用范围
     * @param projectId 所属项目主键
     * @param parentId 上级数据源主键
     * @param parentName 上级数据源名称
     */
    public VariableSourceOption(Long id, String code, String name, String scope,
                                Long projectId, Long parentId, String parentName) {
        this(id, code, name, scope, projectId, parentId, parentName, null);
    }
}
