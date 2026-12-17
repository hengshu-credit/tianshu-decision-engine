package com.hengshucredit.rule.server.governance;

import java.util.List;

/**
 * 资源提交或审批时的一次完整预检结论，保留复核时需要的依赖版本和内容摘要。
 *
 * @param valid 是否可继续本次操作
 * @param errors 阻断本次操作的问题
 * @param warnings 需要关注但不阻断的问题
 * @param dependencies 逐项解析后的依赖证据
 * @param dependencyDigest 按引用位置、资源和版本计算的依赖摘要
 */
public record GovernancePreflightReport(
        boolean valid,
        List<GovernanceIssue> errors,
        List<GovernanceIssue> warnings,
        List<ResolvedDependency> dependencies,
        String dependencyDigest) {

    /**
     * 冻结预检明细，空集合统一处理为只读空列表。
     *
     * @param valid 预检是否通过
     * @param errors 阻止审批的错误列表
     * @param warnings 供审核参考的警告列表
     * @param dependencies 上游依赖集合
     * @param dependencyDigest 本次依赖证据的稳定摘要
     */
    public GovernancePreflightReport {
        errors = errors == null ? List.of() : List.copyOf(errors);
        warnings = warnings == null ? List.of() : List.copyOf(warnings);
        dependencies = dependencies == null
                ? List.of() : List.copyOf(dependencies);
    }

    /**
     * 记录一项依赖从配置声明到实际版本的解析结果，无法绑定时保留问题分类和位置。
     *
     * @param targetResourceType 目标资源类型
     * @param targetResourceId 目标资源主键
     * @param targetVersionId 实际读取的版本记录主键
     * @param targetVersionNo 目标业务版本号
     * @param referencePath 源配置中引用出现的位置
     * @param relationType 资源间依赖关系类别
     * @param required 是否为必要依赖
     * @param resolutionStatus 已解析、缺失或版本变化等状态
     * @param targetDigest 目标版本的内容摘要
     * @param issueCode 未能正常解析时的问题编码
     * @param issueMessage 具体问题说明
     * @param versionSelection 原始固定版本选择，跟随最新版时可为空
     */
    public record ResolvedDependency(
            String targetResourceType,
            Long targetResourceId,
            Long targetVersionId,
            Integer targetVersionNo,
            String referencePath,
            String relationType,
            boolean required,
            String resolutionStatus,
            String targetDigest,
            String issueCode,
            String issueMessage,
            DependencyVersionSelection versionSelection) {
        /**
         * 兼容未指定固定版本来源的依赖记录。
         *
         * @param targetResourceType 被引用的资源类型
         * @param targetResourceId 被引用的业务资源主键
         * @param targetVersionId 上游版本快照主键
         * @param targetVersionNo 上游业务版本号
         * @param referencePath 引用在源配置中的字段路径
         * @param relationType 依赖关系类别
         * @param required 是否为必需依赖
         * @param resolutionStatus 预检解析状态
         * @param targetDigest 用于提交后复核的上游内容摘要
         * @param issueCode 依赖问题编码
         * @param issueMessage 依赖问题详情
         */
        public ResolvedDependency(String targetResourceType, Long targetResourceId, Long targetVersionId, Integer targetVersionNo,
                                  String referencePath, String relationType, boolean required, String resolutionStatus,
                                  String targetDigest, String issueCode, String issueMessage) {
            this(targetResourceType, targetResourceId, targetVersionId, targetVersionNo, referencePath, relationType,
                    required, resolutionStatus, targetDigest, issueCode, issueMessage, null);
        }
    }
}
