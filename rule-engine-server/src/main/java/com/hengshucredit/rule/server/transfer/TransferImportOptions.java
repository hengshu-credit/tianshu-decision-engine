package com.hengshucredit.rule.server.transfer;

import java.util.List;
import java.util.Map;

/**
 * 只描述预览/导入选择，不在反序列化时执行任何数据库写入。
 * projectBindings 的 key 是离线包中的源项目 ID 字符串，value 是目标项目 ID；
 * 项目级导入必须使用 targetProjectId、projectBindings 或 createProject 三者之一明确给出归属。
 * publishRules 只有显式开启时才会发布导入的规则，默认保持草稿；固定依赖由 versionBindings 明确指定。
 */
public record TransferImportOptions(Long targetProjectId,
                                    String targetScope,
                                    String variablePolicy,
                                    String resourcePolicy,
                                    String suffix,
                                    Boolean createProject,
                                    String projectCode,
                                    String projectName,
                                    Map<String, Long> projectBindings,
                                    Boolean publishRules,
                                    List<String> selectedResourceKeys,
                                    Map<String, Long> resourceBindings,
                                    Map<String, Long> fieldBindings,
                                    Map<String, String> resourceActions,
                                    Map<String, TransferVersionBinding> versionBindings,
                                    Boolean updateFunctions,
                                    Map<String, Long> setTargets,
                                    Map<String, String> overwriteSelection,
                                    Map<String, Map<String, String>> setOverwriteSelections) {
    public TransferImportOptions {
        updateFunctions = Boolean.TRUE.equals(updateFunctions);
        setTargets = validateSetTargets(setTargets);
        overwriteSelection = validatedSelection(overwriteSelection);
        if (setOverwriteSelections != null) {
            var members = new java.util.LinkedHashMap<String, Map<String,String>>();
            for (var entry : setOverwriteSelections.entrySet()) {
                if (entry.getKey() == null || entry.getKey().isBlank() || entry.getValue() == null)
                    throw new IllegalArgumentException("合集覆盖选择需要成员编码和资源清单");
                members.put(entry.getKey(), validatedSelection(entry.getValue()));
            }
            setOverwriteSelections = Map.copyOf(members);
        }
    }

    // Omitted selections are legacy requests; an explicitly empty map always means no overwrites.
    private static Map<String,String> validatedSelection(Map<String,String> selection) {
        if (selection == null) return null;
        for (var entry : selection.entrySet()) {
            TransferKey.parse(entry.getKey());
            if (entry.getValue() == null || entry.getValue().isBlank())
                throw new IllegalArgumentException("覆盖项缺少预检标识");
        }
        return Map.copyOf(selection);
    }

    public TransferImportOptions(Long targetProjectId, String targetScope, String variablePolicy, String resourcePolicy,
                                 String suffix, Boolean createProject, String projectCode, String projectName,
                                 Map<String, Long> projectBindings, Boolean publishRules, List<String> selectedResourceKeys,
                                 Map<String, Long> resourceBindings, Map<String, Long> fieldBindings,
                                 Map<String, String> resourceActions, Map<String, TransferVersionBinding> versionBindings,
                                 Boolean updateFunctions, Map<String,Long> setTargets) {
        this(targetProjectId, targetScope, variablePolicy, resourcePolicy, suffix, createProject, projectCode, projectName,
                projectBindings, publishRules, selectedResourceKeys, resourceBindings, fieldBindings, resourceActions,
                versionBindings, updateFunctions, setTargets, null, null);
    }

    public TransferImportOptions withOverwriteSelection(Map<String,String> selection) {
        return new TransferImportOptions(targetProjectId, targetScope, variablePolicy, resourcePolicy, suffix, createProject,
                projectCode, projectName, projectBindings, publishRules, selectedResourceKeys, resourceBindings, fieldBindings,
                resourceActions, versionBindings, updateFunctions, setTargets, selection, setOverwriteSelections);
    }

    static Map<String, Long> validateSetTargets(Map<String, Long> targets) {
        if (targets == null || targets.isEmpty()) return Map.of();
        var used = new java.util.HashSet<Long>();
        for (var entry : targets.entrySet()) {
            if (entry.getKey() == null || entry.getKey().isBlank() || entry.getValue() == null || entry.getValue() <= 0)
                throw new IllegalArgumentException("合集成员绑定须指定项目编码和有效目标项目 ID");
            if (!used.add(entry.getValue())) throw new IllegalArgumentException("多个合集成员不能更新同一个目标项目");
        }
        return Map.copyOf(targets);
    }

    public boolean updatingSetProject() {
        return projectCode != null && targetProjectId != null && targetProjectId.equals(setTargets.get(projectCode));
    }

    public void requireSinglePackageOptions() {
        if (!setTargets.isEmpty() || setOverwriteSelections != null) throw new IllegalArgumentException("合集成员选项只适用于项目合集");
    }

    public TransferImportOptions(Long targetProjectId, String targetScope, String variablePolicy, String resourcePolicy,
                                 String suffix, Boolean createProject, String projectCode, String projectName,
                                 Map<String, Long> projectBindings, Boolean publishRules, List<String> selectedResourceKeys,
                                 Map<String, Long> resourceBindings, Map<String, Long> fieldBindings,
                                 Map<String, String> resourceActions, Map<String, TransferVersionBinding> versionBindings,
                                 Boolean updateFunctions) {
        this(targetProjectId, targetScope, variablePolicy, resourcePolicy, suffix, createProject, projectCode, projectName,
                projectBindings, publishRules, selectedResourceKeys, resourceBindings, fieldBindings, resourceActions,
                versionBindings, updateFunctions, Map.of());
    }

    public TransferImportOptions(Long targetProjectId, String targetScope, String variablePolicy, String resourcePolicy,
                                 String suffix, Boolean createProject, String projectCode, String projectName,
                                 Map<String, Long> projectBindings, Boolean publishRules, List<String> selectedResourceKeys,
                                 Map<String, Long> resourceBindings, Map<String, Long> fieldBindings,
                                 Map<String, String> resourceActions, Map<String, TransferVersionBinding> versionBindings) {
        this(targetProjectId, targetScope, variablePolicy, resourcePolicy, suffix, createProject, projectCode, projectName,
                projectBindings, publishRules, selectedResourceKeys, resourceBindings, fieldBindings, resourceActions,
                versionBindings, false);
    }

    public TransferImportOptions withUpdateFunctions(boolean update) {
        return new TransferImportOptions(targetProjectId, targetScope, variablePolicy, resourcePolicy, suffix, createProject,
                projectCode, projectName, projectBindings, publishRules, selectedResourceKeys, resourceBindings, fieldBindings,
                resourceActions, versionBindings, update, setTargets, overwriteSelection, setOverwriteSelections);
    }

    public TransferImportOptions(Long targetProjectId, String targetScope, String variablePolicy, String resourcePolicy,
                                 String suffix, Boolean createProject, String projectCode, String projectName,
                                 Map<String, Long> projectBindings, Boolean publishRules, List<String> selectedResourceKeys,
                                 Map<String, Long> resourceBindings, Map<String, Long> fieldBindings, Map<String, String> resourceActions) {
        this(targetProjectId, targetScope, variablePolicy, resourcePolicy, suffix, createProject, projectCode, projectName,
                projectBindings, publishRules, selectedResourceKeys, resourceBindings, fieldBindings, resourceActions, Map.of());
    }
    public Map<String, TransferVersionBinding> normalizedVersionBindings() { return versionBindings == null ? Map.of() : Map.copyOf(versionBindings); }
    public TransferImportOptions(Long targetProjectId, String targetScope,
                                 String variablePolicy, String resourcePolicy,
                                 String suffix, Boolean createProject,
                                 String projectCode, String projectName,
                                 Map<String, Long> projectBindings) {
        this(targetProjectId, targetScope, variablePolicy, resourcePolicy, suffix,
                createProject, projectCode, projectName, projectBindings, false,
                List.of(), Map.of(), Map.of(), Map.of());
    }

    public TransferImportOptions(Long targetProjectId, String targetScope,
                                 String variablePolicy, String resourcePolicy,
                                 String suffix, Boolean createProject,
                                 String projectCode, String projectName,
                                 Map<String, Long> projectBindings,
                                 Boolean publishRules) {
        this(targetProjectId, targetScope, variablePolicy, resourcePolicy, suffix,
                createProject, projectCode, projectName, projectBindings, publishRules,
                List.of(), Map.of(), Map.of(), Map.of());
    }
    public String normalizedScope() {
        return "GLOBAL".equalsIgnoreCase(targetScope) ? "GLOBAL" : "PROJECT";
    }
    public String normalizedVariablePolicy() {
        return "REUSE".equalsIgnoreCase(variablePolicy) ? "REUSE" : "SUFFIX";
    }
    public String normalizedResourcePolicy() {
        if ("OVERWRITE".equalsIgnoreCase(resourcePolicy)) return "OVERWRITE";
        if ("REUSE".equalsIgnoreCase(resourcePolicy)) return "REUSE";
        return "SUFFIX";
    }
    public String normalizedSuffix() {
        return suffix == null || suffix.isBlank() ? "_imported" : suffix.trim();
    }

    public List<String> normalizedSelectedResourceKeys() {
        return selectedResourceKeys == null ? List.of() : List.copyOf(selectedResourceKeys);
    }

    public Map<String, Long> normalizedResourceBindings() {
        return resourceBindings == null ? Map.of() : Map.copyOf(resourceBindings);
    }

    public Map<String, Long> normalizedFieldBindings() {
        return fieldBindings == null ? Map.of() : Map.copyOf(fieldBindings);
    }

    public Map<String, String> normalizedResourceActions() {
        if (resourceActions == null || resourceActions.isEmpty()) return Map.of();
        java.util.Map<String, String> result = new java.util.LinkedHashMap<>();
        resourceActions.forEach((key, value) -> {
            if (key == null || value == null) return;
            String normalized = value.trim().toUpperCase();
            if ("REUSE".equals(normalized) || "OVERWRITE".equals(normalized) || "SUFFIX".equals(normalized)) {
                result.put(key, normalized);
            }
        });
        return java.util.Map.copyOf(result);
    }
}
