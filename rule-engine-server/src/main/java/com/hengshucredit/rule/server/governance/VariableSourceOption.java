package com.hengshucredit.rule.server.governance;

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
    public VariableSourceOption(Long id, String code, String name, String scope, Long projectId,
                                Long parentId, String parentName, String listType) {
        this(id, code, name, scope, projectId, parentId, parentName, listType, null);
    }

    public VariableSourceOption withVersion(Integer version) {
        return new VariableSourceOption(id, code, name, scope, projectId, parentId, parentName, listType, version);
    }

    public VariableSourceOption(Long id, String code, String name, String scope,
                                Long projectId, Long parentId, String parentName) {
        this(id, code, name, scope, projectId, parentId, parentName, null);
    }
}
