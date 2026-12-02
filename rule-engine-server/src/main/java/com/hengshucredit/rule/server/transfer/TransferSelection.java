package com.hengshucredit.rule.server.transfer;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 将导入时的资源选择转换为一份可校验的子图；未选中的上游自动变成外部关联。 */
final class TransferSelection {
    private TransferSelection() { }

    static List<TransferBundle.Resource> select(TransferBundle bundle,
                                                TransferImportOptions options) {
        List<String> requested = options == null ? List.of() : options.normalizedSelectedResourceKeys();
        boolean skipCases = options != null && options.skipTestCases();
        if (requested.isEmpty() && !skipCases && (options==null || options.decisions()==null)) return bundle.resources();
        Set<String> available = bundle.resources().stream()
                .map(TransferBundle.Resource::key).collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
        Set<String> selected = new LinkedHashSet<>(requested);
        if (!available.containsAll(selected)) {
            Set<String> unknown = new LinkedHashSet<>(selected);
            unknown.removeAll(available);
            throw new IllegalArgumentException("选择的迁移资源不存在: " + unknown);
        }
        List<TransferBundle.Resource> result = new ArrayList<>();
        for (TransferBundle.Resource resource : bundle.resources()) {
            if (!selected.isEmpty() && !selected.contains(resource.key())) continue;
            List<TransferBundle.Reference> references = resource.references().stream()
                    .map(reference -> selected.isEmpty() || selected.contains(reference.targetKey())
                            ? reference : reference.asExternal())
                    .toList();
            boolean omitCases = skipCases && TransferPageSettings.hasTestCases(TransferKey.parse(resource.key()).type());
            var choice = options == null ? null : options.decision(resource.key());
            var configuration = resource.configuration();
            Integer business = resource.fixedBusinessVersion();
            if (choice != null) {
                var type = TransferKey.parse(resource.key()).type();
                configuration = TransferBundle.copyConfiguration(configuration);
                if (choice.targetCode()!=null && !choice.targetCode().isBlank()) configuration.put(type.codeField, choice.targetCode());
                if (choice.targetName()!=null && !choice.targetName().isBlank()) configuration.put(type.nameField, choice.targetName());
                if ("OVERWRITE_FIXED".equals(choice.action()) || "NEW_VERSION".equals(choice.action()) && !choice.latest())
                    business = choice.targetVersion();
            }
            result.add(new TransferBundle.Resource(resource.key(), configuration, references, resource.requiredEnvironmentFields(),
                    resource.versionReferences(), omitCases ? List.of() : resource.pageSettings(), business, resource.latestResourceKey()));
        }
        return result;
    }

    static int ruleCaseCount(List<TransferBundle.Resource> selected) {
        return selected.stream().filter(resource -> resource.key().startsWith("RULE:"))
                .mapToInt(resource -> resource.pageSettings().size()).sum();
    }

    static String referenceKey(String sourceKey, TransferBundle.Reference reference) {
        return sourceKey + "|" + reference.path() + "|" + reference.targetKey()
                + "|" + (reference.childPath() == null ? "" : reference.childPath());
    }

    static Map<String, TransferBundle.Resource> index(List<TransferBundle.Resource> resources) {
        return resources.stream().collect(java.util.stream.Collectors.toMap(
                TransferBundle.Resource::key, value -> value, (left, right) -> left,
                java.util.LinkedHashMap::new));
    }
}
