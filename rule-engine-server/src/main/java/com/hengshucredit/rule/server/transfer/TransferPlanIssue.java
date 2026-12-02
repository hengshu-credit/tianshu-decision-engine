package com.hengshucredit.rule.server.transfer;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

final class TransferPlanIssue extends IllegalArgumentException {
    private final Map<String, Object> issue;

    private TransferPlanIssue(Map<String, Object> issue, String message) {
        super(message);
        this.issue = Map.copyOf(issue);
    }

    static Map<String, Object> describe(
            String member, List<Map<String, Object>> rows, String message) {
        for (var row : rows) {
            String key = Objects.toString(row.get("key"), "");
            String code = Objects.toString(row.get("resourceCode"), "");
            if (!key.isBlank()
                    && (message.contains("（" + key + "）")
                            || message.contains(key + " ")
                            || message.startsWith(row.get("resourceType") + " · " + code + "："))) {
                var issue = new LinkedHashMap<String, Object>();
                issue.put("member", member);
                issue.put("rowId", member + "|" + key);
                issue.put("code", code);
                issue.put("message", message);
                issue.put(
                        "field",
                        message.contains("权限")
                                ? "permission"
                                : message.contains("版本") ? "association" : "action");
                if (row.get("targetVersion") != null)
                    issue.put("version", row.get("targetVersion"));
                return issue;
            }
        }
        return Map.of("scope", "PACKAGE", "member", member, "message", message);
    }

    Map<String, Object> issue() {
        return issue;
    }

    static TransferPlanIssue resource(
            TransferImportDecisions.Row row, Map<String, ?> config, String field, String reason) {
        var issue = new LinkedHashMap<String, Object>();
        issue.put("member", row.member());
        issue.put("rowId", row.member() + "|" + row.key());
        issue.put("key", row.key());
        issue.put(
                "code",
                Objects.toString(
                        config.get("resourceCode"), Objects.toString(row.targetCode(), row.key())));
        if (row.targetVersion() != null) issue.put("version", row.targetVersion());
        issue.put("field", field);
        issue.put("message", reason);
        return new TransferPlanIssue(issue, reason);
    }
}
