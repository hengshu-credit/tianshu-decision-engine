package com.hengshucredit.rule.server.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hengshucredit.rule.model.entity.RuleBillingConfig;
import com.hengshucredit.rule.model.entity.RuleBillingRecord;
import com.hengshucredit.rule.model.entity.RuleBillingSummary;
import com.hengshucredit.rule.model.entity.RuleDefinition;
import com.hengshucredit.rule.model.entity.RuleExecutionLog;
import com.hengshucredit.rule.model.entity.RuleExternalApiConfig;
import com.hengshucredit.rule.model.entity.RuleExternalDatasource;
import com.hengshucredit.rule.model.entity.RuleProject;
import com.hengshucredit.rule.server.auth.ProjectAuthContext;
import com.hengshucredit.rule.server.mapper.RuleBillingConfigMapper;
import com.hengshucredit.rule.server.mapper.RuleBillingRecordMapper;
import com.hengshucredit.rule.server.mapper.RuleBillingSummaryMapper;
import com.hengshucredit.rule.server.mapper.RuleDefinitionMapper;
import com.hengshucredit.rule.server.mapper.RuleProjectMapper;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;

import jakarta.annotation.Resource;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/** 管理计费配置、执行明细和按日汇总。对账时保留项目、执行归属与计费项的区别。 */
@Service
public class RuleBillingService extends ServiceImpl<RuleBillingConfigMapper, RuleBillingConfig> {
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.hengshucredit.rule.server.security.ConsoleRecordOwnership recordOwnership;

    @jakarta.annotation.Resource private com.hengshucredit.rule.server.billing.BillingExecution billingExecution;
    private static final String TARGET_ENGINE = "ENGINE";
    private static final String TARGET_API = "API";
    private static final String API_BILLING_DESCRIPTION = "由 API 条件计费配置自动同步，API ID=";

    /**
     * 旧包可能经过多次搬迁，专属计费项的系统说明需要绑定最终的 API ID。
     *
     * @param description 迁移包内的计费项说明
     * @param apiId 外数接口配置主键
     * @return 已替换为最终接口主键的专属说明，非系统说明保留原文
     */
    public static String rebindApiBillingDescription(String description, long apiId) {
        if (description != null && description.startsWith(API_BILLING_DESCRIPTION)
                && description.substring(API_BILLING_DESCRIPTION.length()).matches("[1-9][0-9]*"))
            return API_BILLING_DESCRIPTION + apiId;
        return description;
    }

    /**
     * API 审批应用时同步其专属计费项，条件仍由 API 快照执行。
     *
     * @param api 外数接口的调用及计费配置
     * @param datasource 本次操作所在的数据源配置
     */
    @Transactional
    public void syncApiBilling(RuleExternalApiConfig api, RuleExternalDatasource datasource) {
        if (api.getExecutionConfig() == null || datasource == null) return;
        RuleBillingConfig existing = getOne(new LambdaQueryWrapper<RuleBillingConfig>()
                .eq(RuleBillingConfig::getBillingTarget, TARGET_API).eq(RuleBillingConfig::getTargetRefId, api.getId())
                .eq(RuleBillingConfig::getBillingCode, "API_" + api.getId()));
        var specification = ExternalApiRequestPlan.specification(api);
        boolean enabled = hasText(api.getBillingCondition()) || specification != null && specification.getJSONArray("billingBranches") != null
                && !specification.getJSONArray("billingBranches").isEmpty();
        if (!enabled && existing == null) return;
        RuleBillingConfig config = existing == null ? new RuleBillingConfig() : existing;
        config.setScope(datasource.getScope()); config.setProjectId(datasource.getProjectId());
        config.setBillingTarget(TARGET_API); config.setTargetRefId(api.getId());
        config.setBillingCode("API_" + api.getId()); config.setBillingName(api.getApiName());
        config.setChargeType("COUNT"); config.setCurrency("CNY"); config.setUnitPrice(nullToZero(api.getUnitPrice()));
        config.setDescription(API_BILLING_DESCRIPTION + api.getId());
        config.setStatus(enabled && Integer.valueOf(1).equals(api.getStatus()) ? 1 : 0);
        if (existing == null) save(config); else updateById(config);
    }

    @Resource
    private RuleBillingRecordMapper recordMapper;

    @Resource
    private RuleBillingSummaryMapper summaryMapper;

    @Resource
    private RuleProjectMapper projectMapper;

    @Resource
    private RuleDefinitionMapper definitionMapper;
    @Resource
    private com.hengshucredit.rule.server.mapper.RuleExternalApiConfigMapper apiConfigMapper;

    @Resource
    private ProjectFilterService projectFilterService;

    /**
     * 组合项目、计费对象与状态过滤配置，补充项目名称和接口实际计费模式。
     *
     * @param pageNum 页码，从 1 开始
     * @param pageSize 每页记录条数
     * @param scope 全局或项目作用域
     * @param projectId 当前业务所属项目主键
     * @param projectCode 项目编码
     * @param projectName 项目名称筛选值
     * @param billingTarget 引擎、外数等计费目标类型
     * @param billingCode 计费项编码
     * @param status 当前操作关注的状态
     * @return 符合条件的计费项分页结果
     */
    public IPage<RuleBillingConfig> pageConfigs(int pageNum, int pageSize, String scope, Long projectId,
                                                String projectCode, String projectName,
                                                String billingTarget, String billingCode, Integer status) {
        ProjectFilterService.ProjectMatches projectMatches = projectFilterService.resolve(projectCode, projectName);
        if (projectMatches.isActive() && projectMatches.isEmpty()) {
            return new Page<>(pageNum, pageSize);
        }
        LambdaQueryWrapper<RuleBillingConfig> wrapper =
                new LambdaQueryWrapper<RuleBillingConfig>()
                        .ne(RuleBillingConfig::getStatus, -1);
        if (hasText(scope)) {
            wrapper.eq(RuleBillingConfig::getScope, scope);
        }
        if (projectId != null && projectId > 0) {
            wrapper.eq(RuleBillingConfig::getProjectId, projectId);
        }
        if (projectMatches.isActive()) {
            wrapper.in(RuleBillingConfig::getProjectId, projectMatches.getProjectIds());
        }
        if (hasText(billingTarget)) {
            wrapper.eq(RuleBillingConfig::getBillingTarget, billingTarget);
        }
        if (hasText(billingCode)) {
            wrapper.like(RuleBillingConfig::getBillingCode, billingCode);
        }
        if (status != null) {
            wrapper.eq(RuleBillingConfig::getStatus, status);
        }
        wrapper.orderByDesc(RuleBillingConfig::getCreateTime);
        IPage<RuleBillingConfig> page = page(new Page<>(pageNum, pageSize), wrapper);
        fillConfigProjectName(page.getRecords());
        fillApiBillingModes(page.getRecords());
        return page;
    }

    /**
     * 根据当前可见接口的生效配置为列表补充计费条件类型。
     *
     * @param rows 待回填 apiBillingMode 的计费项记录
     */
    private void fillApiBillingModes(List<RuleBillingConfig> rows) {
        var ids = rows.stream().filter(row -> TARGET_API.equals(row.getBillingTarget()) && row.getTargetRefId() != null)
                .map(RuleBillingConfig::getTargetRefId).distinct().toList();
        if (ids.isEmpty()) return;
        var query = new LambdaQueryWrapper<RuleExternalApiConfig>()
                .select(RuleExternalApiConfig::getId, RuleExternalApiConfig::getBillingCondition, RuleExternalApiConfig::getExecutionConfig)
                .in(RuleExternalApiConfig::getId, ids);
        Map<Long, String> modes = new java.util.HashMap<>();
        for (var api : apiConfigMapper.selectList(query)) modes.put(api.getId(), apiBillingMode(api));
        for (var row : rows) {
            if (TARGET_API.equals(row.getBillingTarget())) row.setApiBillingMode(modes.get(row.getTargetRefId()));
        }
    }

    /**
     * 按步骤计费、计费分支和常规条件的顺序判断接口收费方式。
     *
     * @param api 外数接口的调用及计费配置
     * @return 步骤、分支、查询或查得计费模式
     */
    static String apiBillingMode(RuleExternalApiConfig api) {
        var condition = com.alibaba.fastjson.JSON.parseObject(api.getBillingCondition());
        if (ExternalApiStepBilling.from(condition) != null) return ExternalApiStepBilling.MODE;
        var spec = ExternalApiRequestPlan.specification(api);
        if (spec != null && spec.getJSONArray("billingBranches") != null && !spec.getJSONArray("billingBranches").isEmpty()) return "BRANCH";
        if (condition == null || condition.isEmpty()) return "QUERY";
        String mode = condition.getString("mode");
        if (mode == null) mode = condition.getString("billingMode");
        return "QUERY".equalsIgnoreCase(mode) ? "QUERY" : "HIT";
    }

    /**
     * 接口实际收费条件摘要，步骤计费时携带取值位置。
     *
     * @param mode 收费模式
     * @param dedicated 是否具有独立执行配置
     * @param stepId 计费依据所在的调用步骤
     * @param flagPath 该步骤的命中标记路径
     */
    public record ApiBillingPolicy(String mode, boolean dedicated, String stepId, String flagPath) {}

    /**
     * 只读取已生效的接口配置，排除正在编辑的计费或接口草稿。
     *
     * @param apiId 外数接口配置主键
     * @return 当前收费模式与单步计费定位信息
     */
    public ApiBillingPolicy getApiBillingPolicy(long apiId) {
        var api = apiConfigMapper.selectOne(new LambdaQueryWrapper<RuleExternalApiConfig>()
                .select(RuleExternalApiConfig::getId, RuleExternalApiConfig::getExecutionConfig, RuleExternalApiConfig::getBillingCondition)
                .eq(RuleExternalApiConfig::getId, apiId));
        if (api == null) throw new IllegalArgumentException("外数接口不存在或不可访问");
        return describeApiBilling(api);
    }

    /**
     * 从接口定义提取收费方式并在步骤计费时补充来源和路径。
     *
     * @param api 外数接口的调用及计费配置
     * @return 供管理端说明收费条件的配置
     */
    static ApiBillingPolicy describeApiBilling(RuleExternalApiConfig api) {
        var mode = apiBillingMode(api);
        var step = ExternalApiStepBilling.MODE.equals(mode)
                ? ExternalApiStepBilling.from(com.alibaba.fastjson.JSON.parseObject(api.getBillingCondition())) : null;
        return new ApiBillingPolicy(mode, api.getExecutionConfig() != null,
                step == null ? null : step.stepId(), step == null ? null : step.flagPath());
    }

    /**
     * 按项目、时间及鉴权信息分页查询，不额外限定执行版本。
     *
     * @param pageNum 页码，从 1 开始
     * @param pageSize 每页记录条数
     * @param billingTarget 引擎、外数等计费目标类型
     * @param billingCode 计费项编码
     * @param projectCode 项目编码
     * @param projectName 项目名称筛选值
     * @param authType 鉴权方式编码
     * @param authCode 鉴权配置编码
     * @param tokenCode 临时令牌展示编码
     * @param beginTime 查询开始时间
     * @param endTime 查询时间上限
     * @return 匹配的计费明细页
     */
    public IPage<RuleBillingRecord> pageRecords(int pageNum, int pageSize, String billingTarget, String billingCode,
                                                String projectCode, String projectName, String authType, String authCode,
                                                String tokenCode, String beginTime, String endTime) {
        return pageRecords(pageNum, pageSize, billingTarget, billingCode, projectCode, projectName, authType, authCode, tokenCode, beginTime, endTime, null);
    }

    /**
     * 根执行中的一笔费用，保留业务目标、尝试序号和实际价格，金额使用十进制文本传输。
     *
     * @param billingName 计费项的展示名称
     * @param billingCode 计费项编码
     * @param billingBasis 价格取自执行快照、当前配置或历史重放
     * @param billingTarget 引擎、外数等计费目标类型
     * @param ruleId 规则定义主键
     * @param targetRefId 计费目标的资源主键
     * @param attemptNo 本次执行尝试的序号
     * @param quantity 本笔实际计费数量
     * @param unitPrice 每个计费单位的单价
     * @param amount 本笔费用金额
     * @param currency 本次结算使用的币种
     * @param occurTime 计费对应的业务发生时间
     */
    public record TraceCharge(String billingName, String billingCode, String billingBasis, String billingTarget,
                              Long ruleId, Long targetRefId, Integer attemptNo, String quantity, String unitPrice,
                              String amount, String currency, LocalDateTime occurTime) {
        /**
         * 将计费表中的一行转换为执行详情需要的收费信息。
         *
         * @param row 持久化的计费记录
         * @return 不包含其他请求内容的单笔费用
         */
        static TraceCharge from(RuleBillingRecord row) {
            return new TraceCharge(row.getBillingName(), row.getBillingCode(), row.getBillingBasis(), row.getBillingTarget(),
                    row.getRuleId(), row.getTargetRefId(), row.getAttemptNo(), decimal(row.getQuantity()),
                    decimal(row.getUnitPrice()), decimal(row.getAmount()), row.getCurrency(), row.getOccurTime());
        }
        /**
         * 以普通十进制格式保留金额精度，避免使用科学计数法。
         *
         * @param value 单价、数量或金额
         * @return 十进制文本，输入为空时返回 null
         */
        private static String decimal(BigDecimal value) { return value == null ? null : value.toPlainString(); }
    }

    /**
     * 同一根追踪号的费用查询结果，分页明细和合计使用同一读取快照。
     *
     * @param records 当前页收费记录
     * @param total 全部匹配的记录数
     * @param subtotals 全量明细按币种分别求和
     */
    public record TraceCharges(List<TraceCharge> records, long total, List<RuleBillingRecordMapper.TraceTotal> subtotals) {}

    /**
     * 按根追踪号查询每页 20 条的费用并汇总全部币种，项目参数可进一步收窄范围。
     *
     * @param rootTraceId 同一次逻辑执行共用的根追踪号
     * @param projectId 当前业务所属项目主键
     * @param pageNum 页码，从 1 开始
     * @return 当前页明细、总条数及分币种合计
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public TraceCharges recordsByTrace(String rootTraceId, Long projectId, int pageNum) {
        if (!hasText(rootTraceId) || pageNum < 1) throw new IllegalArgumentException("请选择执行流水和有效页码");
        var page = recordMapper.selectPage(new Page<>(pageNum, 20), new LambdaQueryWrapper<RuleBillingRecord>()
                .eq(RuleBillingRecord::getRootTraceId, rootTraceId)
                .eq(projectId != null, RuleBillingRecord::getProjectId, projectId)
                .orderByDesc(RuleBillingRecord::getOccurTime, RuleBillingRecord::getId));
        return new TraceCharges(page.getRecords().stream().map(TraceCharge::from).toList(), page.getTotal(),
                recordMapper.totalsByTrace(rootTraceId, projectId));
    }

    @Resource private ExecutionVersionFilter executionVersionFilter;

    /**
     * 在可见账单中按项目、凭据、发生时间和规则版本过滤。
     *
     * @param pageNum 页码，从 1 开始
     * @param pageSize 每页记录条数
     * @param billingTarget 引擎、外数等计费目标类型
     * @param billingCode 计费项编码
     * @param projectCode 项目编码
     * @param projectName 项目名称筛选值
     * @param authType 鉴权方式编码
     * @param authCode 鉴权配置编码
     * @param tokenCode 临时令牌展示编码
     * @param beginTime 查询开始时间
     * @param endTime 查询时间上限
     * @param versionQuery 规则、业务版本和修订筛选条件
     * @return 符合版本与调用条件的明细页
     */
    public IPage<RuleBillingRecord> pageRecords(int pageNum, int pageSize, String billingTarget, String billingCode,
                                                String projectCode, String projectName, String authType, String authCode,
                                                String tokenCode, String beginTime, String endTime,
                                                com.hengshucredit.rule.model.dto.ExecutionVersionQuery versionQuery) {
        ProjectFilterService.ProjectMatches projectMatches = projectFilterService.resolve(null, projectName);
        if (projectMatches.isActive() && projectMatches.isEmpty()) {
            return new Page<>(pageNum, pageSize);
        }
        LambdaQueryWrapper<RuleBillingRecord> wrapper = new LambdaQueryWrapper<>();
        if (versionQuery != null) {
            Integer number = executionVersionFilter.resolve(versionQuery);
            wrapper.eq(versionQuery.getRuleId() != null, RuleBillingRecord::getRuleId, versionQuery.getRuleId());
            wrapper.eq(number != null, RuleBillingRecord::getRuleVersion, number);
            wrapper.eq(versionQuery.getRevisionId() != null, RuleBillingRecord::getRevisionId, versionQuery.getRevisionId());
        }
        if (hasText(billingTarget)) {
            wrapper.eq(RuleBillingRecord::getBillingTarget, billingTarget);
        }
        if (hasText(billingCode)) {
            wrapper.like(RuleBillingRecord::getBillingCode, billingCode);
        }
        if (hasText(projectCode)) {
            wrapper.like(RuleBillingRecord::getProjectCode, projectCode);
        }
        if (projectMatches.isActive()) {
            wrapper.in(RuleBillingRecord::getProjectCode, projectMatches.getProjectCodes());
        }
        if (hasText(authType)) {
            wrapper.eq(RuleBillingRecord::getAuthType, authType);
        }
        if (hasText(authCode)) {
            wrapper.like(RuleBillingRecord::getAuthCode, authCode);
        }
        if (hasText(tokenCode)) {
            wrapper.like(RuleBillingRecord::getTokenCode, tokenCode);
        }
        if (hasText(beginTime)) {
            wrapper.ge(RuleBillingRecord::getOccurTime, beginTime + " 00:00:00");
        }
        if (hasText(endTime)) {
            wrapper.le(RuleBillingRecord::getOccurTime, endTime + " 23:59:59");
        }
        wrapper.orderByDesc(RuleBillingRecord::getOccurTime, RuleBillingRecord::getId);
        return recordMapper.selectPage(new Page<>(pageNum, pageSize), wrapper);
    }

    /**
     * 读取已物化的日账单并按当前收件配置判断能否发送。
     *
     * @param pageNum 页码，从 1 开始
     * @param pageSize 每页记录条数
     * @param billingTarget 引擎、外数等计费目标类型
     * @param billingCode 计费项编码
     * @param projectCode 项目编码
     * @param projectName 项目名称筛选值
     * @param authType 鉴权方式编码
     * @param authCode 鉴权配置编码
     * @param beginDate 账单查询的日期边界
     * @param endDate 账单查询的日期边界
     * @return 带收件可用标记的账单汇总页
     */
    public IPage<RuleBillingSummary> pageSummaries(int pageNum, int pageSize, String billingTarget,
                                                   String billingCode, String projectCode, String projectName, String authType,
                                                   String authCode,
                                                   String beginDate, String endDate) {
        ProjectFilterService.ProjectMatches projectMatches = projectFilterService.resolve(null, projectName);
        if (projectMatches.isActive() && projectMatches.isEmpty()) {
            return new Page<>(pageNum, pageSize);
        }
        LambdaQueryWrapper<RuleBillingSummary> wrapper = new LambdaQueryWrapper<>();
        if (hasText(billingTarget)) {
            wrapper.eq(RuleBillingSummary::getBillingTarget, billingTarget);
        }
        if (hasText(billingCode)) {
            wrapper.like(RuleBillingSummary::getBillingCode, billingCode);
        }
        if (hasText(projectCode)) {
            wrapper.like(RuleBillingSummary::getProjectCode, projectCode);
        }
        if (projectMatches.isActive()) {
            wrapper.in(RuleBillingSummary::getProjectCode, projectMatches.getProjectCodes());
        }
        if (hasText(authType)) {
            wrapper.eq(RuleBillingSummary::getAuthType, authType);
        }
        if (hasText(authCode)) {
            wrapper.like(RuleBillingSummary::getAuthCode, authCode);
        }
        if (hasText(beginDate)) {
            wrapper.ge(RuleBillingSummary::getSummaryDate, beginDate);
        }
        if (hasText(endDate)) {
            wrapper.le(RuleBillingSummary::getSummaryDate, endDate);
        }
        wrapper.orderByDesc(RuleBillingSummary::getSummaryDate)
                .orderByAsc(RuleBillingSummary::getProjectCode)
                .orderByAsc(RuleBillingSummary::getBillingCode);
        IPage<RuleBillingSummary> page = summaryMapper.selectPage(new Page<>(pageNum, pageSize), wrapper);
        var configIds = page.getRecords().stream().map(RuleBillingSummary::getBillingConfigId)
                .filter(java.util.Objects::nonNull).distinct().toList();
        if (!configIds.isEmpty()) {
            var enabled = list(new LambdaQueryWrapper<RuleBillingConfig>()
                    .select(RuleBillingConfig::getId, RuleBillingConfig::getProjectId, RuleBillingConfig::getScope)
                    .in(RuleBillingConfig::getId, configIds)
                    .eq(RuleBillingConfig::getStatus, 1).isNotNull(RuleBillingConfig::getBillEmail))
                    .stream().collect(java.util.stream.Collectors.toMap(RuleBillingConfig::getId, config -> config));
            for (var row : page.getRecords()) {
                var config = enabled.get(row.getBillingConfigId());
                row.setMailAvailable(row.getProjectId() != null && config != null && ("GLOBAL".equals(config.getScope())
                        || java.util.Objects.equals(row.getProjectId(), config.getProjectId())));
            }
        }
        return page;
    }

    /**
     * 校验与补齐计费项默认属性后保存新配置。
     *
     * @param config 当前计费项及其时效和价格
     */
    public void saveConfigWithDefaults(RuleBillingConfig config) {
        fillConfigDefaults(config);
        save(config);
    }

    /**
     * 补齐价格、作用域与计费方式后更新已有配置。
     *
     * @param config 当前计费项及其时效和价格
     */
    public void updateConfigWithDefaults(RuleBillingConfig config) {
        fillConfigDefaults(config);
        updateById(config);
    }

    /**
     * 在独立的读已提交事务中刷新指定日期的汇总。
     *
     * @param summaryDate 需要重新汇总的账单日期
     * @return 重新生成的汇总行数
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    public int refreshSummary(LocalDate summaryDate) {
        return rebuildSummary(summaryDate);
    }

    /**
     * 在后台任务的同一事务内锁定日期、删除旧汇总并按明细重建，结果和任务完成状态一并提交。
     *
     * @param summaryDate 需要重新汇总的账单日期
     * @return 写入的分组数，未选日期时汇总当天
     */
    int rebuildSummary(LocalDate summaryDate) {
        if (summaryDate == null) {
            summaryDate = LocalDate.now();
        }
        LocalDateTime begin = summaryDate.atStartOfDay();
        LocalDateTime end = summaryDate.plusDays(1).atStartOfDay();
        summaryMapper.lockDate(summaryDate);
        deleteSummaries(summaryDate);
        return summaryMapper.aggregateDate(summaryDate, begin, end);
    }

    /**
     * 为未提供鉴权上下文的规则执行按当前配置记录费用。
     *
     * @param definition 目标规则定义及其项目归属
     * @param success 本次调用是否成功
     * @param costTimeMs 本次调用的耗时，单位为毫秒
     * @param errorMessage 失败原因，成功时可为空
     */
    public void recordEngineExecution(RuleDefinition definition, boolean success, Long costTimeMs, String errorMessage) {
        recordEngineExecution(definition, success, costTimeMs, errorMessage, null);
    }

    /**
     * 按当前配置匹配引擎计费项，写入此次调用的鉴权归属。
     *
     * @param definition 目标规则定义及其项目归属
     * @param success 本次调用是否成功
     * @param costTimeMs 本次调用的耗时，单位为毫秒
     * @param errorMessage 失败原因，成功时可为空
     * @param authContext 已校验的调用方身份及令牌阶段，可为空
     */
    public void recordEngineExecution(RuleDefinition definition, boolean success, Long costTimeMs,
                                      String errorMessage, ProjectAuthContext authContext) {
        recordEngineExecutionWithBasis(definition, success, costTimeMs, errorMessage, authContext, "CURRENT_CONFIG");
    }

    /**
     * 为兼容历史执行补录费用，显式标记为历史重放。
     *
     * @param definition 目标规则定义及其项目归属
     * @param success 本次调用是否成功
     * @param costTimeMs 本次调用的耗时，单位为毫秒
     * @param errorMessage 失败原因，成功时可为空
     * @param authContext 已校验的调用方身份及令牌阶段，可为空
     */
    public void recordLegacyEngineExecution(RuleDefinition definition, boolean success, Long costTimeMs,
                                             String errorMessage, ProjectAuthContext authContext) {
        recordEngineExecutionWithBasis(definition, success, costTimeMs, errorMessage, authContext, "LEGACY_REPLAY");
    }

    /**
     * 按指定依据构造执行计费明细并逐条执行幂等写入。
     *
     * @param definition 目标规则定义及其项目归属
     * @param success 本次调用是否成功
     * @param costTimeMs 本次调用的耗时，单位为毫秒
     * @param errorMessage 失败原因，成功时可为空
     * @param authContext 已校验的调用方身份及令牌阶段，可为空
     * @param basis 本次明细使用的计费依据标记
     */
    private void recordEngineExecutionWithBasis(RuleDefinition definition, boolean success, Long costTimeMs,
                                                String errorMessage, ProjectAuthContext authContext, String basis) {
        for (RuleBillingRecord record : buildEngineExecutionRecords(definition, success, costTimeMs,
                errorMessage, authContext, LocalDateTime.now(), basis)) {
            persistEngineBillingRecord(record);
        }
    }

    /**
     * 在接受执行事件之前冻结；失败也形成可恢复的明确异常事实，禁止重放时重新定价。
     *
     * @param definition 目标规则定义及其项目归属
     * @param success 本次调用是否成功
     * @param costTimeMs 本次调用的耗时，单位为毫秒
     * @param errorMessage 失败原因，成功时可为空
     * @param authContext 已校验的调用方身份及令牌阶段，可为空
     * @return 冻结的计费快照 JSON，含捕获时的异常信息
     */
    public String captureEngineExecutionBilling(RuleDefinition definition, boolean success, Long costTimeMs,
                                                 String errorMessage, ProjectAuthContext authContext) {
        LocalDateTime capturedAt = LocalDateTime.now();
        EngineBillingSnapshot snapshot;
        try {
            List<RuleBillingRecord> records = buildEngineExecutionRecords(definition, success, costTimeMs,
                    errorMessage, authContext, capturedAt, "EXECUTION_SNAPSHOT");
            if (recordOwnership != null) records.forEach(recordOwnership::capture);
            snapshot = new EngineBillingSnapshot(1, capturedAt, records, null);
        } catch (RuntimeException unavailable) {
            String reason = unavailable.getMessage() == null ? unavailable.getClass().getSimpleName() : unavailable.getMessage();
            snapshot = new EngineBillingSnapshot(1, capturedAt, null,
                    reason.substring(0, Math.min(reason.length(), 512)));
        }
        return com.alibaba.fastjson.JSON.toJSONString(snapshot);
    }

    /**
     * 校验并写入已冻结的计费明细，快照不可用时停止补偿，防止重放时重新定价。
     *
     * @param snapshotJson 接受执行事件时保存的计费快照
     */
    public void recordEngineExecutionSnapshot(String snapshotJson) {
        EngineBillingSnapshot snapshot = com.alibaba.fastjson.JSON.parseObject(snapshotJson, EngineBillingSnapshot.class);
        if (snapshot == null || snapshot.version() != 1 || snapshot.capturedAt() == null) {
            throw new IllegalStateException("计费快照格式无效，不能按当前价格补算");
        }
        if (snapshot.captureError() != null) {
            throw new IllegalStateException("执行时计费依据读取失败，需要核对原始计费依据: " + snapshot.captureError());
        }
        if (snapshot.records() == null) throw new IllegalStateException("计费快照缺少明细，不能推断为无计费项");
        // 先校验完整批次，再写入，避免格式错误导致部分明细已经入库。
        for (RuleBillingRecord record : snapshot.records()) {
            if (record == null || !"EXECUTION_SNAPSHOT".equals(record.getBillingBasis())
                    || record.getBillingConfigId() == null
                    || !snapshot.capturedAt().equals(record.getOccurTime())
                    || record.getQuantity() == null || record.getUnitPrice() == null || record.getAmount() == null
                    || record.getQuantity().multiply(record.getUnitPrice()).setScale(6, RoundingMode.HALF_UP)
                            .compareTo(record.getAmount()) != 0) {
                throw new IllegalStateException("计费快照明细不完整或金额不一致");
            }
        }
        for (RuleBillingRecord record : snapshot.records()) persistEngineBillingRecord(record);
    }

    /**
     * 根据执行项目、规则、时间及可用价格生成计费事实，包含配置主键与尝试序号。
     *
     * @param definition 目标规则定义及其项目归属
     * @param success 本次调用是否成功
     * @param costTimeMs 本次调用的耗时，单位为毫秒
     * @param errorMessage 失败原因，成功时可为空
     * @param authContext 已校验的调用方身份及令牌阶段，可为空
     * @param now 本次匹配计费项所依据的业务时刻
     * @param basis 本次明细使用的计费依据标记
     * @return 待持久化的明细集合，没有命中项时为空
     */
    private List<RuleBillingRecord> buildEngineExecutionRecords(RuleDefinition definition, boolean success,
            Long costTimeMs, String errorMessage, ProjectAuthContext authContext, LocalDateTime now, String basis) {
        if (definition == null) {
            return List.of();
        }
        Long executionProjectId = authContext != null && authContext.getExecutionProjectId() != null
                ? authContext.getExecutionProjectId()
                : definition.getProjectId();
        if (billingExecution != null && billingExecution.replacesLegacy(definition.getExecutionTraceId())) return List.of();
        List<RuleBillingConfig> configs = findActiveEngineConfigs(definition, now, executionProjectId);
        if (configs.isEmpty()) {
            return List.of();
        }
        RuleProject project = executionProjectId == null ? null : findProject(executionProjectId);
        List<RuleBillingRecord> records = new java.util.ArrayList<>();
        for (RuleBillingConfig config : configs) {
            if ("EXECUTION_SNAPSHOT".equals(basis) && config.getId() == null) {
                throw new IllegalStateException("计费项缺少ID，无法冻结计费依据");
            }
            RuleBillingRecord record = new RuleBillingRecord();
            record.setBillingConfigId(config.getId());
            record.setBillingBasis(basis);
            record.setProjectId(executionProjectId);
            record.setProjectCode(project == null
                    ? authContext == null ? definition.getProjectCode() : authContext.getProjectCode()
                    : project.getProjectCode());
            record.setBillingCode(config.getBillingCode());
            record.setBillingName(config.getBillingName());
            record.setBillingTarget(TARGET_ENGINE);
            record.setTargetRefId(config.getTargetRefId());
            record.setRootTraceId(definition.getExecutionTraceId());
            record.setBillingDedupKey(buildEngineBillingDedupKey(record));
            record.setAttemptNo(definition.getExecutionAttemptNo());
            record.setRuleCode(definition.getRuleCode());
            record.setRuleId(definition.getId());
            record.setRuleVersion(definition.getExecutionVersion());
            record.setRevisionId(definition.getExecutionRevisionId());
            record.setArtifactDigest(definition.getExecutionArtifactDigest());
            record.setSuccess(success ? 1 : 0);
            record.setCostTimeMs(costTimeMs);
            record.setErrorMessage(errorMessage);
            record.setOccurTime(now);
            record.setCurrency(hasText(config.getCurrency()) ? config.getCurrency() : "CNY");
            record.setUnitPrice(nullToZero(config.getUnitPrice()));
            record.setQuantity(resolveQuantity(config.getChargeType(), success, costTimeMs));
            record.setAmount(record.getQuantity().multiply(record.getUnitPrice()).setScale(6, RoundingMode.HALF_UP));
            applyAuthAttribution(record, authContext);
            records.add(record);
        }
        return records;
    }

    /**
     * 从历史执行日志恢复计费归属，未额外提供业务凭据。
     *
     * @param log 本次规则执行日志
     */
    public void recordEngineExecutionLog(RuleExecutionLog log) {
        recordEngineExecutionLog(log, null);
    }

    /**
     * 结合上报日志与已验证的鉴权信息恢复实际规则、修订和尝试序号并记账。
     *
     * @param log 本次规则执行日志
     * @param authContext 已校验的调用方身份及令牌阶段，可为空
     */
    public void recordEngineExecutionLog(RuleExecutionLog log, ProjectAuthContext authContext) {
        if (log == null || !hasText(log.getRuleCode())) {
            return;
        }
        RuleDefinition definition = authContext == null || authContext.isGlobalAccess()
                ? findDefinitionByRuleCode(log.getRuleCode())
                : findDefinitionByRuleCode(log.getRuleCode(), authContext.getProjectId());
        if (definition == null) {
            return;
        }
        definition.setExecutionTraceId(log.getTraceId());
        definition.setExecutionAttemptNo(log.getAttemptNo());
        definition.setExecutionVersion(log.getRuleVersion());
        definition.setExecutionRevisionId(log.getRevisionId());
        definition.setExecutionArtifactDigest(log.getArtifactDigest());
        boolean success = log.getSuccess() != null && log.getSuccess() == 1;
        recordEngineExecution(definition, success, log.getExecuteTimeMs(), log.getErrorMessage(), authContext);
    }

    /**
     * 检查项目是否可见指定规则或其关联的全局定义。
     *
     * @param projectId 当前业务所属项目主键
     * @param ruleCode 规则原始编码
     * @return 该项目具备匹配的规则定义时为 true
     */
    public boolean isRuleAccessible(Long projectId, String ruleCode) {
        if (projectId == null || !hasText(ruleCode)) {
            return false;
        }
        return definitionMapper.selectCount(projectRuleWrapper(ruleCode, projectId)) > 0;
    }

    /**
     * 在全局查询路径确认是否存在对应编码的规则。
     *
     * @param ruleCode 规则原始编码
     * @return 编码有效且找到匹配记录时为 true
     */
    public boolean isRuleAccessibleGlobally(String ruleCode) {
        return hasText(ruleCode) && definitionMapper.selectCount(new LambdaQueryWrapper<RuleDefinition>()
                .eq(RuleDefinition::getRuleCode, ruleCode)) > 0;
    }

    /**
     * 不额外限制项目，按规则编码查询当前可见的定义。
     *
     * @param ruleCode 规则原始编码
     * @return 匹配的规则定义，空编码时返回 null
     */
    public RuleDefinition findDefinitionByRuleCodeGlobally(String ruleCode) {
        return hasText(ruleCode) ? findDefinitionByRuleCode(ruleCode) : null;
    }

    /**
     * 按接口、项目和生效时间选择计费配置，并保存本次外数调用费用。
     *
     * @param apiConfig 外数接口的调用及计费配置
     * @param datasource 本次操作所在的数据源配置
     * @param success 本次调用是否成功
     * @param costTimeMs 本次调用的耗时，单位为毫秒
     * @param errorMessage 失败原因，成功时可为空
     * @return 本次调用是否按计费流程完成记录
     */
    public boolean recordApiExecution(RuleExternalApiConfig apiConfig, RuleExternalDatasource datasource,
                                   boolean success, Long costTimeMs, String errorMessage) {
        if (apiConfig == null || datasource == null) {
            return false;
        }
        LocalDateTime now = LocalDateTime.now();
        LambdaQueryWrapper<RuleBillingConfig> wrapper = new LambdaQueryWrapper<>();
        wrapper.eq(RuleBillingConfig::getStatus, 1)
                .eq(RuleBillingConfig::getBillingTarget, TARGET_API)
                .and(w -> w.isNull(RuleBillingConfig::getTargetRefId)
                        .or()
                        .eq(RuleBillingConfig::getTargetRefId, apiConfig.getId()))
                .and(w -> w.eq(RuleBillingConfig::getScope, RuleVariableService.SCOPE_GLOBAL)
                        .or()
                        .eq(RuleBillingConfig::getScope, RuleVariableService.SCOPE_PROJECT)
                        .eq(RuleBillingConfig::getProjectId, datasource.getProjectId()))
                .and(w -> w.isNull(RuleBillingConfig::getEffectiveTime)
                        .or()
                        .le(RuleBillingConfig::getEffectiveTime, now))
                .and(w -> w.isNull(RuleBillingConfig::getExpireTime)
                        .or()
                        .ge(RuleBillingConfig::getExpireTime, now));
        if (apiConfig.getExecutionConfig() != null) wrapper.eq(RuleBillingConfig::getTargetRefId, apiConfig.getId())
                .eq(RuleBillingConfig::getBillingCode, "API_" + apiConfig.getId());
        List<RuleBillingConfig> configs = list(wrapper);
        if (configs.isEmpty() && !hasText(apiConfig.getBillingItemCode())) {
            return false;
        }
        Object callingProject = com.hengshucredit.rule.core.engine.RuntimeContextBridge.currentContext().rootRule().get("projectId");
        Long projectId = callingProject instanceof Number number ? number.longValue() : datasource.getProjectId();
        RuleProject project = projectId == null ? null : findProject(projectId);
        if (configs.isEmpty()) {
            RuleBillingRecord record = buildApiRecord(apiConfig, datasource, project, apiConfig.getBillingItemCode(),
                    apiConfig.getApiName(), apiConfig.getUnitPrice(), "CNY", success, costTimeMs, errorMessage, now, null);
            persistApiBillingRecord(record);
            return true;
        }
        for (RuleBillingConfig config : configs) {
            RuleBillingRecord record = buildApiRecord(apiConfig, datasource, project, config.getBillingCode(),
                    config.getBillingName(), config.getUnitPrice(), config.getCurrency(), success, costTimeMs,
                    errorMessage, now, config.getTargetRefId());
            record.setBillingConfigId(config.getId());
            record.setQuantity(resolveQuantity(config.getChargeType(), success, costTimeMs));
            record.setAmount(record.getQuantity().multiply(record.getUnitPrice()).setScale(6, RoundingMode.HALF_UP));
            persistApiBillingRecord(record);
        }
        return true;
    }

    /**
     * 以试运行会话和实际外数调用标识记录草稿费用，避免混入正式接口计费目标。
     *
     * @param trialId 本次外数试运行会话标识
     * @param apiConfig 外数接口的调用及计费配置
     * @param datasource 本次操作所在的数据源配置
     * @param success 本次调用是否成功
     * @param costTimeMs 本次调用的耗时，单位为毫秒
     * @param errorMessage 失败原因，成功时可为空
     * @return 成功记录后返回 true
     */
    public boolean recordApiTrialExecution(String trialId, RuleExternalApiConfig apiConfig,
                                            RuleExternalDatasource datasource, boolean success,
                                            Long costTimeMs, String errorMessage) {
        if (!hasText(trialId) || apiConfig == null || !hasText(apiConfig.getExecutionCallId()) || datasource == null) {
            throw new IllegalArgumentException("试运行计费必须有会话和实际调用标识");
        }
        String code = hasText(apiConfig.getBillingItemCode()) ? apiConfig.getBillingItemCode() : "API_TRIAL";
        RuleProject project = datasource.getProjectId() == null ? null : findProject(datasource.getProjectId());
        RuleBillingRecord record = buildApiRecord(apiConfig, datasource, project, code,
                apiConfig.getApiName(), apiConfig.getUnitPrice(), "CNY", success, costTimeMs,
                errorMessage, LocalDateTime.now(), null);
        record.setTargetRefId(null);
        record.setRootTraceId(trialId);
        record.setBillingBasis("DRAFT_TRIAL");
        persistApiBillingRecord(record);
        return true;
    }

    /**
     * 插入外数费用，遇到重复键时核对已保存的幂等明细。
     *
     * @param record 待写入或核对的计费明细
     */
    private void persistApiBillingRecord(RuleBillingRecord record) {
        try {
            insertRecord(record);
        } catch (DuplicateKeyException duplicate) {
            if (!hasText(record.getBillingDedupKey()) || findByBillingDedupKey(record.getBillingDedupKey()) == null) throw duplicate;
        }
    }

    /**
     * 组装单次外数调用的价格、计费目标和执行归属。
     *
     * @param apiConfig 外数接口的调用及计费配置
     * @param datasource 本次操作所在的数据源配置
     * @param project 数据源的归属项目，可为空
     * @param billingCode 计费项编码
     * @param billingName 计费项的展示名称
     * @param unitPrice 每个计费单位的单价
     * @param currency 本次结算使用的币种
     * @param success 本次调用是否成功
     * @param costTimeMs 本次调用的耗时，单位为毫秒
     * @param errorMessage 失败原因，成功时可为空
     * @param occurTime 计费对应的业务发生时间
     * @param targetRefId 计费目标的资源主键
     * @return 包含数量、单价和金额的计费记录
     */
    private RuleBillingRecord buildApiRecord(RuleExternalApiConfig apiConfig, RuleExternalDatasource datasource,
                                             RuleProject project, String billingCode, String billingName,
                                             BigDecimal unitPrice, String currency, boolean success, Long costTimeMs,
                                             String errorMessage, LocalDateTime occurTime, Long targetRefId) {
        RuleBillingRecord record = new RuleBillingRecord();
        record.setProjectId(project == null ? datasource.getProjectId() : project.getId());
        record.setProjectCode(project == null ? null : project.getProjectCode());
        record.setBillingCode(billingCode);
        record.setBillingName(billingName);
        record.setBillingTarget(TARGET_API);
        record.setTargetRefId(targetRefId == null ? apiConfig.getId() : targetRefId);
        record.setApiCode(apiConfig.getApiCode());
        record.setDatasourceCode(datasource.getDatasourceCode());
        Map<String, Object> executedRule = com.hengshucredit.rule.core.engine.RuntimeContextBridge.currentContext().rootRule();
        if (executedRule.get("id") instanceof Number id) record.setRuleId(id.longValue());
        if (executedRule.get("version") instanceof Number version) record.setRuleVersion(version.intValue());
        if (executedRule.get("revisionId") instanceof Number revision) record.setRevisionId(revision.longValue());
        if (executedRule.get("artifactDigest") instanceof String digest) record.setArtifactDigest(digest);
        if (executedRule.get("code") instanceof String code) record.setRuleCode(code);
        Object traceId = com.hengshucredit.rule.core.engine.RuntimeContextBridge.currentContext().rootRule().get("traceId");
        record.setRootTraceId(traceId == null ? null : String.valueOf(traceId));
        if (hasText(apiConfig.getExecutionCallId())) {
            record.setBillingDedupKey(com.hengshucredit.rule.server.artifact.Sha256Digests.text(
                    "API:" + apiConfig.getExecutionCallId() + ":" + billingCode));
        }
        record.setSuccess(success ? 1 : 0);
        record.setCostTimeMs(costTimeMs);
        record.setErrorMessage(errorMessage);
        record.setOccurTime(occurTime);
        record.setCurrency(hasText(currency) ? currency : "CNY");
        record.setUnitPrice(nullToZero(unitPrice));
        record.setQuantity(BigDecimal.ONE);
        record.setAmount(record.getQuantity().multiply(record.getUnitPrice()).setScale(6, RoundingMode.HALF_UP));
        return record;
    }

    /**
     * 在实际执行项目及全局作用域中匹配本次规则适用的有效计费项。
     *
     * @param definition 目标规则定义及其项目归属
     * @param now 本次匹配计费项所依据的业务时刻
     * @param executionProjectId 实际发起本次执行的项目主键
     * @return 可用于引擎结算的计费配置列表
     */
    protected List<RuleBillingConfig> findActiveEngineConfigs(RuleDefinition definition, LocalDateTime now,
                                                               Long executionProjectId) {
        return list(new LambdaQueryWrapper<RuleBillingConfig>()
                .eq(RuleBillingConfig::getStatus, 1)
                .eq(RuleBillingConfig::getBillingTarget, TARGET_ENGINE)
                .and(w -> w.isNull(RuleBillingConfig::getTargetRefId)
                        .or()
                        .eq(RuleBillingConfig::getTargetRefId, definition.getId()))
                .and(w -> w.eq(RuleBillingConfig::getScope, RuleVariableService.SCOPE_GLOBAL)
                        .or()
                        .eq(RuleBillingConfig::getScope, RuleVariableService.SCOPE_PROJECT)
                        .eq(RuleBillingConfig::getProjectId, executionProjectId))
                .and(w -> w.isNull(RuleBillingConfig::getEffectiveTime)
                        .or()
                        .le(RuleBillingConfig::getEffectiveTime, now))
                .and(w -> w.isNull(RuleBillingConfig::getExpireTime)
                        .or()
                        .ge(RuleBillingConfig::getExpireTime, now)));
    }

    /**
     * 按稳定主键补查计费记录的所属项目。
     *
     * @param projectId 当前业务所属项目主键
     * @return 项目定义，未找到时为空
     */
    protected RuleProject findProject(Long projectId) {
        return projectMapper.selectById(projectId);
    }

    /**
     * 按调用时的规则编码读取定义，供全局计费路径使用。
     *
     * @param ruleCode 规则原始编码
     * @return 匹配的规则定义
     */
    protected RuleDefinition findDefinitionByRuleCode(String ruleCode) {
        return definitionMapper.selectOne(new LambdaQueryWrapper<RuleDefinition>()
                .eq(RuleDefinition::getRuleCode, ruleCode));
    }

    /**
     * 在指定项目自有与关联全局规则中查找执行定义。
     *
     * @param ruleCode 规则原始编码
     * @param projectId 当前业务所属项目主键
     * @return 可供记账的规则定义，未匹配时为空
     */
    protected RuleDefinition findDefinitionByRuleCode(String ruleCode, Long projectId) {
        return definitionMapper.selectOne(projectRuleWrapper(ruleCode, projectId));
    }

    /**
     * 为项目规则检查和记账查询组合一致的编码与可访问范围条件。
     *
     * @param ruleCode 规则原始编码
     * @param projectId 当前业务所属项目主键
     * @return 限定本项目及已关联全局定义的查询
     */
    private LambdaQueryWrapper<RuleDefinition> projectRuleWrapper(String ruleCode, Long projectId) {
        return new LambdaQueryWrapper<RuleDefinition>()
                .eq(RuleDefinition::getRuleCode, ruleCode)
                .and(w -> w.eq(RuleDefinition::getProjectId, projectId)
                        .or()
                        .exists("SELECT 1 FROM rule_definition_ref rdr "
                                + "WHERE rdr.definition_id = rule_definition.id AND rdr.project_id = " + projectId));
    }

    /**
     * 插入单条计费明细，影响行数不为一时报告写入失败。
     *
     * @param record 待写入或核对的计费明细
     */
    protected void insertRecord(RuleBillingRecord record) {
        // 已冻结的补偿事件也可能携带超出计费表长度的旧错误。
        record.setErrorMessage(RuleExecutionLogService.limitError(record.getErrorMessage(),1024));
        if (recordMapper.insert(record) != 1) {
            throw new IllegalStateException("计费明细未写入");
        }
    }

    /**
     * 优先按执行和计费配置的稳定幂等键插入，引发重复键时复核原记录后按尝试更新，避免先查后写竞争。
     *
     * @param record 待写入或核对的计费明细
     */
    protected void persistEngineBillingRecord(RuleBillingRecord record) {
        if (record.getBillingConfigId() != null) {
            // 已保存快照也可能携带旧版编码key；真实配置ID才是计费项身份。
            record.setBillingDedupKey(buildEngineBillingDedupKey(record));
            if (hasText(record.getRootTraceId()) && hasLegacyEngineRecord(record.getRootTraceId())) {
                throw new IllegalStateException("同一执行存在缺少计费配置ID的历史账单，需要核对后恢复，不能按编码关联或重复计费");
            }
        }
        if (!hasText(record.getBillingDedupKey())) {
            insertRecord(record);
            return;
        }
        try {
            insertRecord(record);
        } catch (DuplicateKeyException duplicate) {
            RuleBillingRecord existing = findByBillingDedupKey(record.getBillingDedupKey());
            if (existing == null || existing.getId() == null) {
                throw duplicate;
            }
            if (attempt(existing) > attempt(record)) {
                return;
            }
            record.setId(existing.getId());
            updateRecord(record);
        }
    }

    /**
     * 通过计费幂等键定位已存在的明细。
     *
     * @param billingDedupKey 由根追踪和计费目标生成的唯一摘要
     * @return 可用于确认重放的记录，未找到时为空
     */
    protected RuleBillingRecord findByBillingDedupKey(String billingDedupKey) {
        return recordMapper.selectOne(new LambdaQueryWrapper<RuleBillingRecord>()
                .eq(RuleBillingRecord::getBillingDedupKey, billingDedupKey)
                .last("LIMIT 1 FOR UPDATE"));
    }

    /**
     * 升级保护：只识别同一执行的未归属历史账单，不按可复用业务编码推断配置ID。
     *
     * @param rootTraceId 同一次逻辑执行共用的根追踪号
     * @return 存在需先核对配置归属的旧引擎明细时为 true
     */
    protected boolean hasLegacyEngineRecord(String rootTraceId) {
        return recordMapper.selectOne(new LambdaQueryWrapper<RuleBillingRecord>()
                .select(RuleBillingRecord::getId)
                .eq(RuleBillingRecord::getRootTraceId, rootTraceId)
                .eq(RuleBillingRecord::getBillingTarget, TARGET_ENGINE)
                .isNull(RuleBillingRecord::getBillingConfigId)
                .last("LIMIT 1")) != null;
    }

    /**
     * 仅在没有较新尝试时替换计费事实，零行更新后加锁区分幂等重放与数据冲突。
     *
     * @param record 待写入或核对的计费明细
     */
    protected void updateRecord(RuleBillingRecord record) {
        int updated = recordMapper.updateIfNoNewerAttempt(record);
        if (updated == 1) return;
        if (updated == 0) {
            RuleBillingRecordMapper.WriteState current = recordMapper.selectWriteState(record);
            if (current != null && (current.attemptNo() > attempt(record)
                    || current.attemptNo() == attempt(record) && current.matchesFacts())) return;
        }
        throw new IllegalStateException("计费明细更新未生效");
    }

    /**
     * 读取计费明细对应的执行尝试。
     *
     * @param record 待写入或核对的计费明细
     * @return 记录的尝试序号，存量空值按 1 处理
     */
    private static int attempt(RuleBillingRecord record) {
        return record.getAttemptNo() == null ? 1 : record.getAttemptNo();
    }

    /**
     * 优先将根追踪号和计费配置主键组合成幂等标识，旧数据兼容原组合方式。
     *
     * @param record 待写入或核对的计费明细
     * @return 执行费用摘要键，无根追踪号时为 null
     */
    private String buildEngineBillingDedupKey(RuleBillingRecord record) {
        if (!hasText(record.getRootTraceId())) {
            return null;
        }
        if (record.getBillingConfigId() != null) {
            return sha256("ENGINE_CONFIG_V1|" + record.getRootTraceId() + '|' + record.getBillingConfigId());
        }
        String identity = String.join("|",
                record.getRootTraceId(),
                record.getBillingTarget() == null ? "" : record.getBillingTarget(),
                record.getBillingCode() == null ? "" : record.getBillingCode(),
                record.getTargetRefId() == null ? "NULL" : String.valueOf(record.getTargetRefId()));
        return sha256(identity);
    }

    /**
     * 按 UTF-8 计算费用标识的 SHA-256 摘要。
     *
     * @param value 幂等键的原始组成文本
     * @return 小写十六进制摘要
     */
    private String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder(digest.length * 2);
            for (byte item : digest) {
                result.append(String.format("%02x", item & 0xff));
            }
            return result.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JRE不支持SHA-256", e);
        }
    }

    /**
     * 在汇总重建事务内删除指定日期的旧分组。
     *
     * @param summaryDate 需要重新汇总的账单日期
     */
    protected void deleteSummaries(LocalDate summaryDate) {
        summaryMapper.delete(new LambdaQueryWrapper<RuleBillingSummary>()
                .eq(RuleBillingSummary::getSummaryDate, summaryDate));
    }

    /**
     * 把本次认证和令牌阶段附到计费记录，供后续按凭据核账。
     *
     * @param record 待写入或核对的计费明细
     * @param authContext 已校验的调用方身份及令牌阶段，可为空
     */
    private void applyAuthAttribution(RuleBillingRecord record, ProjectAuthContext authContext) {
        if (authContext == null) return;
        record.setAuthId(authContext.getAuthId());
        record.setAuthCode(authContext.getAuthCode());
        record.setAuthType(authContext.getAuthType());
        record.setTokenId(authContext.getTokenId());
        record.setTokenCode(authContext.getTokenCode());
        record.setAuthPhase(authContext.getAuthPhase());
    }

    /**
     * 按收费方式折算数量，按成功计量时排除失败，按时长计量时毫秒换算为秒。
     *
     * @param chargeType 本次适用的计费方式
     * @param success 本次调用是否成功
     * @param costTimeMs 本次调用的耗时，单位为毫秒
     * @return 用于与单价相乘的十进制计量值
     */
    private BigDecimal resolveQuantity(String chargeType, boolean success, Long costTimeMs) {
        if ("SUCCESS".equals(chargeType) && !success) {
            return BigDecimal.ZERO;
        }
        if ("DURATION".equals(chargeType)) {
            return new BigDecimal(costTimeMs == null ? 0L : costTimeMs).divide(new BigDecimal("1000"), 6, RoundingMode.HALF_UP);
        }
        return BigDecimal.ONE;
    }

    /**
     * 应用计价、作用域和有效状态的默认值，同时校验计费配置。
     *
     * @param config 当前计费项及其时效和价格
     */
    private void fillConfigDefaults(RuleBillingConfig config) {
        if (!hasText(config.getScope())) {
            config.setScope(RuleVariableService.SCOPE_PROJECT);
        }
        if (RuleVariableService.SCOPE_GLOBAL.equals(config.getScope())) {
            config.setProjectId(0L);
        }
        if (config.getProjectId() == null) {
            config.setProjectId(0L);
        }
        if (!hasText(config.getBillingTarget())) {
            config.setBillingTarget(TARGET_ENGINE);
        }
        if (!hasText(config.getChargeType())) {
            config.setChargeType("COUNT");
        }
        if (!hasText(config.getCurrency())) {
            config.setCurrency("CNY");
        }
        if (config.getUnitPrice() == null) {
            config.setUnitPrice(BigDecimal.ZERO);
        }
        if (config.getStatus() == null) {
            config.setStatus(1);
        }
    }

    /**
     * 依据已存项目主键为当前页计费配置补充项目名。
     *
     * @param list 需要补充项目展示名的计费配置列表
     */
    private void fillConfigProjectName(List<RuleBillingConfig> list) {
        if (list == null || list.isEmpty()) return;
        for (RuleBillingConfig config : list) {
            if (config.getProjectId() != null && config.getProjectId() > 0) {
                RuleProject project = projectMapper.selectById(config.getProjectId());
                config.setProjectName(project == null ? null : project.getProjectName());
            }
        }
    }

    /**
     * 在金额运算前补齐可空十进制值。
     *
     * @param value 待参与计算的金额或数量
     * @return 原值，缺省时为零
     */
    private BigDecimal nullToZero(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    /**
     * 判断计费筛选或标识文本是否可用。
     *
     * @param value 待检查文本
     * @return 非空且包含有效字符时为 true
     */
    private boolean hasText(String value) {
        return value != null && !value.trim().isEmpty();
    }
}
