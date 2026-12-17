package com.hengshucredit.rule.server.transfer;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 能定位到迁移资源行和待修复字段的业务异常，缺少具体位置时允许按整个包报告。
 */
final class TransferPlanIssue extends IllegalArgumentException {
    private final Map<String, Object> issue;

    /**
     * 保存可对应到迁移界面具体资源行和字段的异常。
     *
     * @param issue 结构化问题位置和原因
     * @param message 本次处理的提示信息
     */
    private TransferPlanIssue(Map<String, Object> issue, String message) {
        super(message);
        this.issue = Map.copyOf(issue);
    }

    /**
     * 从提示中的源键或资源标识定位原预检行，无法确定时保留为整包问题。
     *
     * @param member 所属项目合集成员标识
     * @param rows 本次预检的资源列表
     * @param message 本次处理的提示信息
     * @return 含成员、资源行或整包位置的诊断信息
     */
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

    /**
     * 获取可直接写入迁移结果的诊断。
     *
     * @return 构造时固化的只读问题映射
     */
    Map<String, Object> issue() {
        return issue;
    }

    /**
     * 将导入失败与用户选择的项目成员、目标版本和字段关联。
     *
     * @param row 出错资源的已确认决定
     * @param config 资源业务配置
     * @param field 需检查的表单字段
     * @param reason 业务失败原因
     * @return 可定位到界面选择行的迁移异常
     */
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
