package com.hengshucredit.rule.model.dto;

import lombok.Data;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 单个项目的工作台快照。按区块状态判断数据是否可见，再展示资源计数、检查建议和最近执行记录。 */
@Data
public class ProjectWorkbenchDTO {
    /** 本次读取项目概况的时刻。 */
    private LocalDateTime observedAt;
    /** 按主键查询到的项目基本信息。 */
    private ProjectSummary project;
    /** 可见资源计数、测试覆盖和近 24 小时执行统计。 */
    private Metrics metrics;
    /** 工作台各项准备情况及建议操作。 */
    private List<CheckItem> checks = new ArrayList<>();
    /** 最近一次可见的执行摘要，没有记录时可为空。 */
    private RecentExecution recentExecution;
    /** 各项查询的读取结果。EMPTY 表示确实没有记录，RESTRICTED 表示未经授权而未查询。 */
    private Map<String, String> sectionStates = new java.util.LinkedHashMap<>();
    /** 分区读取失败等需要用户留意的说明。 */
    private List<String> warnings = new ArrayList<>();
    /** 全局规则预热状态，供项目工作台显示发布后的运行可用性。 */
    private Map<String, Object> warmup;

    /** 项目工作台的基本信息，供显示项目标题和启用状态，省略鉴权凭据。 */
    @Data
    public static class ProjectSummary {
        /** 项目主键，用于关联同一项目下的资源。 */
        private Long id;
        /** 项目对外使用的编码。 */
        private String projectCode;
        /** 控制台显示的项目名称。 */
        private String projectName;
        /** 项目用途说明。 */
        private String description;
        /** 项目启用状态，1 表示启用，0 表示停用。 */
        private Integer status;
    }

    /** 账户可见的项目资源、场景覆盖和运行统计。指标缺失时需结合区块状态判断，不能直接按零处理。 */
    @Data
    public static class Metrics {
        /** 项目级且未删除的变量数。 */
        private Long fieldCount;
        /** 外数、数据库与 SFTP 数据源的合计数。 */
        private Long dataSourceCount;
        /** 三类数据源中已启用的总数。 */
        private Long enabledDataSourceCount;
        /** 项目外数数据源数。 */
        private Long externalDataSourceCount;
        /** 已启用的外数数据源数。 */
        private Long enabledExternalDataSourceCount;
        /** 项目数据库数据源数。 */
        private Long databaseDataSourceCount;
        /** 已启用的数据库数据源数。 */
        private Long enabledDatabaseDataSourceCount;
        /** 项目 SFTP 数据源数。 */
        private Long sftpDataSourceCount;
        /** 已启用的 SFTP 数据源数。 */
        private Long enabledSftpDataSourceCount;
        /** 项目级且未删除的模型数。 */
        private Long modelCount;
        /** 项目规则列表内的规则总数。 */
        private Long ruleCount;
        /** 处于草稿状态的规则数。 */
        private Long draftRuleCount;
        /** 处于已发布状态的规则数。 */
        private Long publishedRuleCount;
        /** 规则下已启用的测试场景总数。 */
        private Long testScenarioCount;
        /** 至少有一个启用场景的规则数。 */
        private Long testCoveredRuleCount;
        /** 缺少启用场景的规则中最小的定义主键，供跳转补充用例。 */
        private Long firstUncoveredRuleId;
        /** 该项目可见的待审批申请数。 */
        private Long pendingApprovalCount;
        /** 最近 24 小时的逻辑执行次数。 */
        private Long recentExecutionCount;
        /** 最近 24 小时执行成功的逻辑请求数。 */
        private Long recentSuccessCount;
        /** 最近 24 小时成功率的百分数，保留一位小数，无执行或缺少统计时为空。 */
        private Double recentSuccessRate;
    }

    /** 工作台的一项检查结论。页面展示原因，按操作编码选择处理入口。 */
    @Data
    public static class CheckItem {
        /** 检查项稳定编码。 */
        private String code;
        /** 检查项展示标题。 */
        private String title;
        /** 准备情况或不可用状态。 */
        private String status;
        /** 当前结论的原因和提示。 */
        private String reason;
        /** 点击建议操作时使用的动作编码。 */
        private String actionCode;
        /** 建议操作按钮的展示文字。 */
        private String actionLabel;

        /** 创建空检查项，供反序列化或逐字段填充使用。 */
        public CheckItem() {
        }

        /**
         * 将一项工作台检查的结论和建议操作组合返回。
         *
         * @param code 检查项稳定编码
         * @param title 检查项展示标题
         * @param status 准备情况或不可用状态
         * @param reason 当前结论的原因和提示
         * @param actionCode 点击建议操作时使用的动作编码
         * @param actionLabel 建议操作按钮的展示文字
         */
        public CheckItem(String code, String title, String status,
                         String reason, String actionCode,
                         String actionLabel) {
            this.code = code;
            this.title = title;
            this.status = status;
            this.reason = reason;
            this.actionCode = actionCode;
            this.actionLabel = actionLabel;
        }
    }

    /** 工作台最近一次可见执行的摘要。按追踪号打开执行详情，无需在概览加载完整报文。 */
    @Data
    public static class RecentExecution {
        /** 打开执行详情使用的追踪号。 */
        private String traceId;
        /** 执行时记录的规则编码。 */
        private String ruleCode;
        /** 实际运行的业务版本号。 */
        private Integer ruleVersion;
        /** 执行是否成功，1 表示成功，0 表示失败。 */
        private Integer success;
        /** 本次运行耗时，单位为毫秒。 */
        private Long executeTimeMs;
        /** 执行来源，SERVER 为服务端，CLIENT 为客户端。 */
        private String source;
        /** 本次执行日志记录时间。 */
        private LocalDateTime createTime;
    }
}
