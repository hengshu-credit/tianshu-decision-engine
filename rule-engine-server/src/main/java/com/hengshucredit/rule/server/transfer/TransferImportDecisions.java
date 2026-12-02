package com.hengshucredit.rule.server.transfer;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** Import-only choices. Keys from different project-set members never share a source ID namespace. */
public record TransferImportDecisions(
        Map<String, Destination> projects, Destination global, List<Row> rows) {
    public record Destination(String mode, Long projectId, String code, String name) {
        public Destination {
            if (!Set.of("EXISTING", "NEW", "GLOBAL", "SKIP").contains(String.valueOf(mode)))
                throw new IllegalArgumentException("请选择项目去向");
            if ("EXISTING".equals(mode) && (projectId == null || projectId <= 0))
                throw new IllegalArgumentException("请选择已有目标项目");
            if ("NEW".equals(mode) && (code == null || code.isBlank()))
                throw new IllegalArgumentException("新项目需要项目编码");
        }
    }

    public record Row(
            String member,
            String key,
            Long targetId,
            String targetCode,
            String targetName,
            Integer targetVersion,
            boolean latest,
            String action,
            String delivery,
            Long expectedTargetSnapshot,
            String expectedTargetDigest,
            Map<String, Long> resourceBindings,
            Map<String, Long> fieldBindings,
            Map<String, TransferVersionBinding> versionBindings) {
        public Row {
            TransferKey.parse(key);
            member = member == null ? "" : member;
            if (!Set.of("NEW_VERSION", "CREATE", "REUSE", "OVERWRITE", "OVERWRITE_FIXED")
                    .contains(String.valueOf(action)))
                throw new IllegalArgumentException("迁移操作无效：" + key);
            if (!Set.of("DRAFT", "SUBMIT", "PUBLISH").contains(String.valueOf(delivery)))
                throw new IllegalArgumentException("审批后处理无效：" + key);
            if (targetVersion != null && targetVersion < 1)
                throw new IllegalArgumentException("目标版本必须为正整数：" + key);
            if ("OVERWRITE_FIXED".equals(action) && targetVersion == null)
                throw new IllegalArgumentException("请选择要覆盖的业务版本：" + key);
        }
    }

    public TransferImportDecisions {
        projects = projects == null ? Map.of() : Map.copyOf(projects);
        rows = rows == null ? null : List.copyOf(rows);
        var seen = new java.util.HashSet<String>();
        if (rows != null)
            for (var row : rows)
                if (!seen.add(row.member() + "|" + row.key()))
                    throw new IllegalArgumentException("重复的迁移项：" + row.key());
    }

    public List<Row> member(String code) {
        return rows == null
                ? List.of()
                : rows.stream().filter(row -> row.member().equals(code)).toList();
    }
}
