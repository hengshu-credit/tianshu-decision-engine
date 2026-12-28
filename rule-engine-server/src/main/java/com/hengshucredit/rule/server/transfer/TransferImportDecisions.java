package com.hengshucredit.rule.server.transfer;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 仅在导入时使用的确认选择。项目合集中各成员独立处理自己的资源 ID，禁止将同号资源跨成员合并。
 *
 * @param projects 按成员编码选择的项目去向
 * @param global 独立全局内容的处理去向
 * @param rows 用户逐项确认的操作及交付选择
 */
public record TransferImportDecisions(
        Map<String, Destination> projects, Destination global, List<Row> rows) {
    /**
     * 为一个来源项目或独立全局内容指定导入去向。
     *
     * @param mode 绑定已有项目、新建项目、保持全局或跳过
     * @param projectId 已有目标项目主键
     * @param code 新建项目的业务编码
     * @param name 新建项目的名称
     */
    public record Destination(String mode, Long projectId, String code, String name) {
        /**
         * 校验项目去向，使用已有项目时必须提供主键，新建时须给出编码。
         *
         * @param mode 已有、新建、全局或跳过
         * @param projectId 已有目标项目主键
         * @param code 新建项目编码
         * @param name 新建项目名称
         */
        public Destination {
            if (!Set.of("EXISTING", "NEW", "GLOBAL", "SKIP").contains(String.valueOf(mode)))
                throw new IllegalArgumentException("请选择项目去向");
            if ("EXISTING".equals(mode) && (projectId == null || projectId <= 0))
                throw new IllegalArgumentException("请选择已有目标项目");
            if ("NEW".equals(mode) && (code == null || code.isBlank()))
                throw new IllegalArgumentException("新项目需要项目编码");
        }
    }

    /**
     * 用户确认的一项资源处理决定，记录初次预检看到的目标版本，以便提交时识别并发变化。
     *
     * @param member 项目合集成员标识，普通未分组包为空串
     * @param key 成员内的源资源键
     * @param targetId 确认的目标资源主键
     * @param targetCode 目标业务编码
     * @param targetName 目标展示名称
     * @param targetVersion 指定的目标业务版本号
     * @param latest 标记已发布资源待人工验证后切换，导入不改已有生产指向
     * @param action 复用、新建、覆盖或建立版本等操作
     * @param delivery 保留草稿、提交审核或发布
     * @param expectedTargetSnapshot 预检时确认的目标快照主键
     * @param expectedTargetDigest 预检时确认的目标内容摘要
     * @param resourceBindings 外部资源到目标主键的绑定
     * @param fieldBindings 外部字段到目标字段的绑定
     * @param versionBindings 明确核对过的固定版本绑定
     * @param protectedEnvironment 已封装的目标连接配置
     * @param pythonEnvironmentVersionId 在目标项目或全局目录选定的已发布 Python 环境
     */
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
            Map<String, TransferVersionBinding> versionBindings,
            String protectedEnvironment,
            @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
            String pythonEnvironmentVersionId) {
        public Row(String member, String key, Long targetId, String targetCode, String targetName,
                   Integer targetVersion, boolean latest, String action, String delivery, Long expectedTargetSnapshot,
                   String expectedTargetDigest, Map<String,Long> resourceBindings, Map<String,Long> fieldBindings,
                   Map<String,TransferVersionBinding> versionBindings, String protectedEnvironment) {
            this(member,key,targetId,targetCode,targetName,targetVersion,latest,action,delivery,expectedTargetSnapshot,
                    expectedTargetDigest,resourceBindings,fieldBindings,versionBindings,protectedEnvironment,null);
        }
        public Row(String member, String key, Long targetId, String targetCode, String targetName,
                   Integer targetVersion, boolean latest, String action, String delivery, Long expectedTargetSnapshot,
                   String expectedTargetDigest, Map<String,Long> resourceBindings, Map<String,Long> fieldBindings,
                   Map<String,TransferVersionBinding> versionBindings) {
            this(member,key,targetId,targetCode,targetName,targetVersion,latest,action,delivery,expectedTargetSnapshot,
                    expectedTargetDigest,resourceBindings,fieldBindings,versionBindings,null);
        }
        /**
         * 校验逐项迁移动作和交付方式，覆盖固定版本时必须指明正数业务版本号。
         *
         * @param member 所属项目合集成员标识
         * @param key 包含资源类型与源主键的迁移键
         * @param targetId 目标资源主键
         * @param targetCode 目标编码
         * @param targetName 目标展示名称
         * @param targetVersion 指定的目标业务版本号
         * @param latest 验证后是否计划切换生产版本
         * @param action 资源导入方式
         * @param delivery 保留草稿、提交审批或发布
         * @param expectedTargetSnapshot 首次预检确认的目标快照主键
         * @param expectedTargetDigest 首次预检确认的目标内容摘要
         * @param resourceBindings 外部资源到目标主键的显式绑定
         * @param fieldBindings 外部字段引用到目标字段主键的绑定
         * @param versionBindings 固定版本向目标快照或绑定的显式映射
         * @param protectedEnvironment 已封装的目标连接配置
         * @param pythonEnvironmentVersionId 目标端环境版本标识，兼容旧请求时为空
         */
        public Row {
            var resource = TransferKey.parse(key);
            if (pythonEnvironmentVersionId != null && (resource.type() != TransferResourceType.MODEL
                    || "REUSE".equals(action) || !pythonEnvironmentVersionId.matches("[a-f0-9]{64}")))
                throw new IllegalArgumentException("Python 环境版本绑定无效：" + key);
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

    /**
     * 固化项目和资源选择，拒绝同一成员内出现重复的资源键。
     *
     * @param projects 各成员项目的目标选择
     * @param global 独立全局内容的目标选择
     * @param rows 逐项处理决定
     */
    public TransferImportDecisions {
        projects = projects == null ? Map.of() : Map.copyOf(projects);
        rows = rows == null ? null : List.copyOf(rows);
        var seen = new java.util.HashSet<String>();
        if (rows != null)
            for (var row : rows)
                if (!seen.add(row.member() + "|" + row.key()))
                    throw new IllegalArgumentException("重复的迁移项：" + row.key());
    }

    /**
     * 按成员编码隔离不同项目中可能重号的资源。
     *
     * @param code 项目合集成员编码
     * @return 该成员的处理决定列表
     */
    public List<Row> member(String code) {
        return rows == null
                ? List.of()
                : rows.stream().filter(row -> row.member().equals(code)).toList();
    }
}
