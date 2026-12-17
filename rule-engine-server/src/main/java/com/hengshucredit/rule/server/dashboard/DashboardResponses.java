package com.hengshucredit.rule.server.dashboard;

import java.time.LocalDateTime;
import java.math.BigDecimal;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 定义各看板区域的返回结构，区分无数据和当前账户不可查看的区域。 */
public final class DashboardResponses {

    /** 仅提供静态操作，禁止外部实例化。 */
    private DashboardResponses() {
    }

    /**
     * 封装看板响应使用的元数据。
     *
     * @param projectId 业务所属项目的主键
     * @param projectCode 项目编码
     * @param startTime 时间范围起点
     * @param endTime 时间范围终点
     */
    public record Metadata(Long projectId,
                           String projectCode,
                           LocalDateTime startTime,
                           LocalDateTime endTime) {
        /**
         * 将统计结果转换成看板展示结构。
         *
         * @param criteria 查询范围和过滤条件
         * @return 元数据
         */
        public static Metadata from(DashboardCriteria criteria) {
            return new Metadata(criteria.projectId(), criteria.projectCode(),
                    criteria.startTime(), criteria.endTime());
        }
    }

    /**
     * 封装看板响应使用的映射问题。
     *
     * @param metricField 指标字段
     * @param message 返回或记录的提示信息
     */
    public record MappingIssue(DashboardMetricField metricField,
                               String message) {
        /**
         * 获取指标的展示名称。
         *
         * @return 指标的展示名称
         */
        public String getMetricLabel() {
            return metricField.displayName();
        }
    }

    /**
     * 封装看板响应使用的申请汇总。
     *
     * @param applicationCount 申请数量
     * @param passCount 通过数量
     * @param reviewCount 评审数量
     * @param rejectCount 拒绝数量
     * @param unclassifiedCount 未能归入已知类别的数量
     * @param deviceCount 设备数量
     * @param passRate 通过频率
     * @param reviewRate 评审频率
     * @param empty 是否空
     */
    public record ApplicationSummary(long applicationCount,
                                     long passCount,
                                     long reviewCount,
                                     long rejectCount,
                                     long unclassifiedCount,
                                     long deviceCount,
                                     double passRate,
                                     double reviewRate,
                                     boolean empty) {
    }

    /**
     * 封装看板响应使用的分布条目。
     *
     * @param key 查找或写入时使用的键
     * @param label 对外展示的标签
     * @param count 条目数
     * @param rate 频率
     */
    public record DistributionItem(String key,
                                   String label,
                                   long count,
                                   double rate) {
    }

    /**
     * 封装看板响应使用的分布。
     *
     * @param items 各个统计区间的数量和占比
     * @param validCount 参与计算的记录数
     * @param excludedCount 被排除的记录数
     */
    public record Distribution(List<DistributionItem> items,
                               long validCount,
                               long excludedCount) {
        /**
         * 复制分布明细，未提供明细时使用空列表。
         *
         * @param items 各个统计区间的数量和占比
         * @param validCount 参与计算的记录数
         * @param excludedCount 被排除的记录数
         */
        public Distribution {
            items = items == null ? Collections.emptyList()
                    : List.copyOf(items);
        }

        /**
         * 创建可见但暂无数据的区块。
         *
         * @return 分布
         */
        public static Distribution empty() {
            return new Distribution(Collections.emptyList(), 0L, 0L);
        }
    }

    /**
     * 封装看板响应使用的地理点。
     *
     * @param longitude 经度
     * @param latitude 纬度
     * @param count 条目数
     * @param passCount 通过数量
     * @param reviewCount 评审数量
     * @param rejectCount 拒绝数量
     */
    public record GeoPoint(double longitude,
                           double latitude,
                           long count,
                           long passCount,
                           long reviewCount,
                           long rejectCount) {
    }

    /**
     * 封装看板响应使用的地理分布。
     *
     * @param points 参与地图展示的坐标点
     * @param validCount 坐标有效的记录数
     * @param excludedCount 未能参与统计的记录数
     * @param excludedReasons 各类排除原因的数量
     */
    public record GeoDistribution(List<GeoPoint> points,
                                  long validCount,
                                  long excludedCount,
                                  Map<String, Long> excludedReasons) {
        /**
         * 固定本次统计的坐标点及各类排除原因。
         *
         * @param points 参与地图展示的坐标点
         * @param validCount 坐标有效的记录数
         * @param excludedCount 未能参与统计的记录数
         * @param excludedReasons 各类排除原因的数量
         */
        public GeoDistribution {
            points = points == null ? Collections.emptyList()
                    : List.copyOf(points);
            excludedReasons = excludedReasons == null
                    ? Collections.emptyMap()
                    : Collections.unmodifiableMap(
                    new LinkedHashMap<>(excludedReasons));
        }

        /**
         * 创建可见但暂无数据的区块。
         *
         * @return 地理分布
         */
        public static GeoDistribution empty() {
            return new GeoDistribution(Collections.emptyList(), 0L, 0L,
                    Collections.emptyMap());
        }
    }

    /**
     * 封装看板响应使用的进件统计。
     *
     * @param visible 是否允许展示进件统计
     * @param metadata 当前查询的指标定义和统计信息
     * @param summary 进件总量和决策概况
     * @param periods 按时间段统计的进件指标
     * @param amounts 按金额区间的分布
     * @param geo 进件地理分布
     * @param mappingIssues 无法参与统计的字段绑定问题
     */
    public record Applications(boolean visible,
                               Metadata metadata,
                               ApplicationSummary summary,
                               Distribution periods,
                               Distribution amounts,
                               GeoDistribution geo,
                               List<MappingIssue> mappingIssues) {
        /**
         * 保存进件指标和字段映射诊断，未提供诊断时使用空列表。
         *
         * @param visible 是否允许展示进件统计
         * @param metadata 当前查询的指标定义和统计信息
         * @param summary 进件总量和决策概况
         * @param periods 按时间段统计的进件指标
         * @param amounts 按金额区间的分布
         * @param geo 进件地理分布
         * @param mappingIssues 无法参与统计的字段绑定问题
         */
        public Applications {
            mappingIssues = mappingIssues == null ? Collections.emptyList()
                    : List.copyOf(mappingIssues);
        }

        /**
         * 为无权查看的区块返回隐藏状态。
         *
         * @param criteria 查询范围和过滤条件
         * @return 进件统计
         */
        public static Applications hidden(DashboardCriteria criteria) {
            return new Applications(false, Metadata.from(criteria),
                    new ApplicationSummary(0L, 0L, 0L, 0L, 0L, 0L,
                            0D, 0D, true),
                    Distribution.empty(), Distribution.empty(),
                    GeoDistribution.empty(), Collections.emptyList());
        }
    }

    /**
     * 封装看板响应使用的计时。
     *
     * @param sampleCount 样例数量
     * @param avgMs 平均耗时，单位为毫秒
     * @param p95Ms 第95百分位耗时，单位为毫秒
     * @param p99Ms 第99百分位耗时，单位为毫秒
     * @param distribution 分布
     */
    public record Timing(long sampleCount,
                         double avgMs,
                         double p95Ms,
                         double p99Ms,
                         Distribution distribution) {
        /**
         * 创建可见但暂无数据的区块。
         *
         * @return 计时
         */
        public static Timing empty() {
            return new Timing(0L, 0D, 0D, 0D, Distribution.empty());
        }
    }

    /**
     * 封装看板响应使用的调用汇总。
     *
     * @param requestCount 请求数量
     * @param successCount 成功数量
     * @param failedCount 失败的数量
     * @param foundCount 已找到的数量
     * @param foundRate 已找到的频率
     * @param timing 计时
     */
    public record CallSummary(long requestCount,
                              long successCount,
                              long failedCount,
                              long foundCount,
                              double foundRate,
                              Timing timing) {
        /**
         * 创建可见但暂无数据的区块。
         *
         * @return 调用汇总
         */
        public static CallSummary empty() {
            return new CallSummary(0L, 0L, 0L, 0L, 0D, Timing.empty());
        }
    }

    /**
     * 封装看板响应使用的规则执行分段。
     *
     * @param visible 是否可见
     * @param timing 计时
     */
    public record RuleExecutionSection(boolean visible, Timing timing) {
        /**
         * 为无权查看的区块返回隐藏状态。
         *
         * @return 规则执行分段
         */
        public static RuleExecutionSection hidden() {
            return new RuleExecutionSection(false, Timing.empty());
        }
    }

    /**
     * 封装看板响应使用的模块统计。
     *
     * @param visible 是否可见
     * @param resourceCount 资源数量
     * @param calls 调用
     */
    public record ModuleSection(boolean visible,
                                long resourceCount,
                                CallSummary calls) {
        /**
         * 为无权查看的区块返回隐藏状态。
         *
         * @return 模块统计
         */
        public static ModuleSection hidden() {
            return new ModuleSection(false, 0L, CallSummary.empty());
        }
    }

    /**
     * 封装看板响应使用的名单统计。
     *
     * @param visible 是否可见
     * @param libraryCount 库数量
     * @param categories 分类
     * @param calls 调用
     */
    public record ListSection(boolean visible,
                              long libraryCount,
                              Distribution categories,
                              CallSummary calls) {
        /**
         * 为无权查看的区块返回隐藏状态。
         *
         * @return 名单统计
         */
        public static ListSection hidden() {
            return new ListSection(false, 0L, Distribution.empty(),
                    CallSummary.empty());
        }
    }

    /**
     * 封装看板响应使用的规则计数。
     *
     * @param visible 是否可见
     * @param count 条目数
     */
    public record RuleCountSection(boolean visible, long count) {
        /**
         * 为无权查看的区块返回隐藏状态。
         *
         * @return 规则计数
         */
        public static RuleCountSection hidden() {
            return new RuleCountSection(false, 0L);
        }
    }

    /**
     * 封装看板响应使用的币种金额。
     *
     * @param currency 币种
     * @param amount 金额
     */
    public record CurrencyAmount(String currency, BigDecimal amount) {
    }

    /**
     * 封装看板响应使用的计费统计。
     *
     * @param visible 是否允许查看计费金额
     * @param amounts 按币种分别汇总的金额
     */
    public record BillingSection(boolean visible,
                                 List<CurrencyAmount> amounts) {
        /**
         * 保存各币种金额，借助可见标记区分无权查看和暂无数据。
         *
         * @param visible 是否允许查看计费金额
         * @param amounts 按币种分别汇总的金额
         */
        public BillingSection {
            amounts = amounts == null ? Collections.emptyList()
                    : List.copyOf(amounts);
        }

        /**
         * 为无权查看的区块返回隐藏状态。
         *
         * @return 计费统计
         */
        public static BillingSection hidden() {
            return new BillingSection(false, Collections.emptyList());
        }
    }

    /**
     * 封装看板响应使用的运行统计。
     *
     * @param metadata 关联元数据
     * @param ruleExecution 规则执行
     * @param database 数据库
     * @param lists 列表
     * @param datasource 目标数据源配置
     * @param downstreamRules 下游规则
     * @param billing 计费
     */
    public record Operations(Metadata metadata,
                             RuleExecutionSection ruleExecution,
                             ModuleSection database,
                             ListSection lists,
                             ModuleSection datasource,
                             RuleCountSection downstreamRules,
                             BillingSection billing) {
    }

    /**
     * 封装看板响应使用的规则集命中。
     *
     * @param ruleCode 规则调用编码
     * @param ruleName 规则名称
     * @param applicationCount 申请数量
     * @param hitCount 命中数量
     * @param hitRate 命中频率
     */
    public record RuleSetHit(String ruleCode,
                             String ruleName,
                             long applicationCount,
                             long hitCount,
                             double hitRate) {
    }

    /**
     * 封装看板响应使用的规则集命中统计。
     *
     * @param visible 是否允许展示规则集命中情况
     * @param items 规则集命中明细
     * @param coverage 可用于统计的命中数据覆盖信息
     */
    public record RuleSetHitSection(boolean visible,
                                    List<RuleSetHit> items,
                                    Map<?, ?> coverage) {
        /**
         * 固定规则集命中结果和覆盖统计。
         *
         * @param visible 是否允许展示规则集命中情况
         * @param items 规则集命中明细
         * @param coverage 可用于统计的命中数据覆盖信息
         */
        public RuleSetHitSection {
            items = items == null ? Collections.emptyList()
                    : List.copyOf(items);
            coverage = coverage == null ? Map.of() : Map.copyOf(coverage);
        }

        /**
         * 构造规则集命中统计，供看板响应使用。
         *
         * @param visible 是否可见
         * @param items 规则集命中集合
         */
        public RuleSetHitSection(boolean visible, List<RuleSetHit> items) { this(visible, items, Map.of()); }

        /**
         * 为无权查看的区块返回隐藏状态。
         *
         * @return 规则集命中统计
         */
        public static RuleSetHitSection hidden() {
            return new RuleSetHitSection(false, Collections.emptyList());
        }
    }

    /**
     * 封装看板响应使用的审批分段。
     *
     * @param visible 是否允许展示审批统计
     * @param totalCount 可见审批记录的总量
     * @param statuses 各审批状态的记录数
     */
    public record ApprovalSection(boolean visible,
                                  long totalCount,
                                  List<DistributionItem> statuses) {
        /**
         * 保存各审批状态的数量分布并保留独立的总记录数。
         *
         * @param visible 是否允许展示审批统计
         * @param totalCount 可见审批记录的总量
         * @param statuses 各审批状态的记录数
         */
        public ApprovalSection {
            statuses = statuses == null ? Collections.emptyList()
                    : List.copyOf(statuses);
        }

        /**
         * 为无权查看的区块返回隐藏状态。
         *
         * @return 审批分段
         */
        public static ApprovalSection hidden() {
            return new ApprovalSection(false, 0L, Collections.emptyList());
        }
    }

    /**
     * 封装看板响应使用的审批。
     *
     * @param metadata 关联元数据
     * @param ruleSetHits 规则集命中
     * @param approvals 审批单
     */
    public record Governance(Metadata metadata,
                             RuleSetHitSection ruleSetHits,
                             ApprovalSection approvals) {
    }

    /**
     * 封装看板响应使用的设置字段。
     *
     * @param metricField 指标字段
     * @param label 对外展示的标签
     * @param mapping 映射
     */
    public record SettingField(DashboardMetricField metricField,
                               String label,
                               DashboardMapping.ResolvedMapping mapping) {
    }

    /**
     * 封装看板响应使用的引用选项。
     *
     * @param refType 与引用主键配套的资源类型
     * @param refId 被引用资源的主键
     * @param label 对外展示的标签
     * @param valueType 值类型
     * @param scope 业务作用域
     * @param projectId 业务所属项目的主键
     * @param code 业务编码
     * @param varSource 变量来源
     * @param constantValue 常量值
     * @param displayVersion 展示版本号
     */
    public record ReferenceOption(DashboardMapping.RefType refType,
                                  Long refId,
                                  String label,
                                  String valueType,
                                  String scope,
                                  Long projectId,
                                  String code,
                                  String varSource,
                                  Object constantValue, Integer displayVersion) {
    }

    /**
     * 封装看板响应使用的配置项。
     *
     * @param editable 当前用户是否可编辑
     * @param projectId 目标项目主键
     * @param projectOverride 是否使用项目级覆盖配置
     * @param fields 当前指标字段及其映射
     * @param options 可供选择的字段目录
     * @param defaultVersion 系统默认配置的版本标识
     */
    public record Settings(boolean editable,
                           Long projectId,
                           boolean projectOverride,
                           List<SettingField> fields,
                           List<ReferenceOption> options,
                           Long defaultVersion) {
        /**
         * 构造设置，供看板响应使用。
         *
         * @param editable 是否可编辑
         * @param projectId 业务所属项目的主键
         * @param projectOverride 是否项目覆盖
         * @param fields 设置字段集合
         * @param options 引用选项集合
         */
        public Settings(boolean editable, Long projectId, boolean projectOverride,
                        List<SettingField> fields, List<ReferenceOption> options) {
            this(editable, projectId, projectOverride, fields, options, null);
        }
        /**
         * 生成设置页使用的字段配置与候选项，复制传入集合。
         *
         * @param editable 当前用户是否可编辑
         * @param projectId 目标项目主键
         * @param projectOverride 是否使用项目级覆盖配置
         * @param fields 当前指标字段及其映射
         * @param options 可供选择的字段目录
         * @param defaultVersion 系统默认配置的版本标识
         */
        public Settings {
            fields = fields == null ? Collections.emptyList()
                    : List.copyOf(fields);
            options = options == null ? Collections.emptyList()
                    : List.copyOf(options);
        }
    }
}
