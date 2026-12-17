package com.hengshucredit.rule.server.governance;

/**
 * 审批预检中的单条错误或警告，关联资源身份、问题位置和可执行的修复建议。
 *
 * @param severity 问题级别，ERROR 阻止审批
 * @param code 稳定的诊断编码
 * @param message 具体问题说明
 * @param resourceType 受影响的资源类型
 * @param resourceId 对应业务主键
 * @param referencePath 配置中触发问题的字段路径
 * @param fixPath 建议修复的位置，可为空
 * @param title 界面展示的问题标题
 * @param nextAction 建议用户采取的下一步操作
 */
public record GovernanceIssue(String severity,
                              String code,
                              String message,
                              String resourceType,
                              Long resourceId,
                              String referencePath,
                              String fixPath,
                              String title,
                              String nextAction) {
    /**
     * 创建带默认标题和修复建议的审批诊断。
     *
     * @param severity 阻断错误或提示级别
     * @param code 问题编码
     * @param message 问题说明
     * @param resourceType 治理资源类型
     * @param resourceId 业务资源主键
     * @param referencePath 引用在源配置中的字段路径
     * @param fixPath 可选的修复位置
     */
    public GovernanceIssue(String severity, String code, String message,
                           String resourceType, Long resourceId,
                           String referencePath, String fixPath) {
        this(severity, code, message, resourceType, resourceId, referencePath,
                fixPath, defaultTitle(code), defaultNextAction(code));
    }

    /**
     * 判断诊断是否会阻止预检通过。
     *
     * @return 严重级别为 ERROR 时为 true
     */
    public boolean isError() {
        return "ERROR".equalsIgnoreCase(severity);
    }

    /**
     * 创建定位到资源及引用路径的阻断错误。
     *
     * @param code 问题编码
     * @param message 问题说明
     * @param resourceType 治理资源类型
     * @param resourceId 业务资源主键
     * @param referencePath 引用在源配置中的字段路径
     * @return 包含资源及字段位置的校验问题
     */
    public static GovernanceIssue error(String code, String message,
                                        String resourceType, Long resourceId,
                                        String referencePath) {
        return new GovernanceIssue(
                "ERROR", code, message, resourceType, resourceId,
                referencePath, null, defaultTitle(code), defaultNextAction(code));
    }

    /**
     * 根据错误类别选择依赖、引用或通用校验标题。
     *
     * @param code 问题编码
     * @return 用于审批页面的默认标题
     */
    private static String defaultTitle(String code) {
        if (code == null || code.isBlank()) return "资源校验问题";
        if (code.contains("DEPENDENCY")) return "依赖校验未通过";
        if (code.contains("REFERENCE")) return "引用关系需要修复";
        return "资源校验问题";
    }

    /**
     * 按问题类别提示修复依赖或定位引用后重新预检。
     *
     * @param code 问题编码
     * @return 建议的下一步操作
     */
    private static String defaultNextAction(String code) {
        if (code != null && code.contains("DEPENDENCY")) return "修复依赖后重新执行预检";
        return "按引用位置修复后重新执行预检";
    }
}
