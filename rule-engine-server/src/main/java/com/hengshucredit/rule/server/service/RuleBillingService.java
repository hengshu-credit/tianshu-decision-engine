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

@Service
public class RuleBillingService extends ServiceImpl<RuleBillingConfigMapper, RuleBillingConfig> {
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.hengshucredit.rule.server.security.ConsoleRecordOwnership recordOwnership;

    @jakarta.annotation.Resource private com.hengshucredit.rule.server.billing.BillingExecution billingExecution;
    private static final String TARGET_ENGINE = "ENGINE";
    private static final String TARGET_API = "API";
    private static final String API_BILLING_DESCRIPTION = "由 API 条件计费配置自动同步，API ID=";

    /** 旧包可能经过多次搬迁，专属计费项的系统说明需要绑定最终的 API ID。 */
    public static String rebindApiBillingDescription(String description, long apiId) {
        if (description != null && description.startsWith(API_BILLING_DESCRIPTION)
                && description.substring(API_BILLING_DESCRIPTION.length()).matches("[1-9][0-9]*"))
            return API_BILLING_DESCRIPTION + apiId;
        return description;
    }

    /** API 审批应用时同步其专属计费项，条件仍由 API 快照执行。 */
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

    public record ApiBillingPolicy(String mode, boolean dedicated, String stepId, String flagPath) {}

    /** Read the effective API projection, independently of any open billing or API draft. */
    public ApiBillingPolicy getApiBillingPolicy(long apiId) {
        var api = apiConfigMapper.selectOne(new LambdaQueryWrapper<RuleExternalApiConfig>()
                .select(RuleExternalApiConfig::getId, RuleExternalApiConfig::getExecutionConfig, RuleExternalApiConfig::getBillingCondition)
                .eq(RuleExternalApiConfig::getId, apiId));
        if (api == null) throw new IllegalArgumentException("外数接口不存在或不可访问");
        return describeApiBilling(api);
    }

    static ApiBillingPolicy describeApiBilling(RuleExternalApiConfig api) {
        var mode = apiBillingMode(api);
        var step = ExternalApiStepBilling.MODE.equals(mode)
                ? ExternalApiStepBilling.from(com.alibaba.fastjson.JSON.parseObject(api.getBillingCondition())) : null;
        return new ApiBillingPolicy(mode, api.getExecutionConfig() != null,
                step == null ? null : step.stepId(), step == null ? null : step.flagPath());
    }

    public IPage<RuleBillingRecord> pageRecords(int pageNum, int pageSize, String billingTarget, String billingCode,
                                                String projectCode, String projectName, String authType, String authCode,
                                                String tokenCode, String beginTime, String endTime) {
        return pageRecords(pageNum, pageSize, billingTarget, billingCode, projectCode, projectName, authType, authCode, tokenCode, beginTime, endTime, null);
    }

    public record TraceCharge(String billingName, String billingCode, String billingBasis, String billingTarget,
                              Long ruleId, Long targetRefId, Integer attemptNo, String quantity, String unitPrice,
                              String amount, String currency, LocalDateTime occurTime) {
        static TraceCharge from(RuleBillingRecord row) {
            return new TraceCharge(row.getBillingName(), row.getBillingCode(), row.getBillingBasis(), row.getBillingTarget(),
                    row.getRuleId(), row.getTargetRefId(), row.getAttemptNo(), decimal(row.getQuantity()),
                    decimal(row.getUnitPrice()), decimal(row.getAmount()), row.getCurrency(), row.getOccurTime());
        }
        private static String decimal(BigDecimal value) { return value == null ? null : value.toPlainString(); }
    }

    public record TraceCharges(List<TraceCharge> records, long total, List<RuleBillingRecordMapper.TraceTotal> subtotals) {}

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

    public void saveConfigWithDefaults(RuleBillingConfig config) {
        fillConfigDefaults(config);
        save(config);
    }

    public void updateConfigWithDefaults(RuleBillingConfig config) {
        fillConfigDefaults(config);
        updateById(config);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    public int refreshSummary(LocalDate summaryDate) {
        return rebuildSummary(summaryDate);
    }

    /** 由后台任务在同一READ_COMMITTED事务中调用，结果与任务完成状态一起提交。 */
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

    public void recordEngineExecution(RuleDefinition definition, boolean success, Long costTimeMs, String errorMessage) {
        recordEngineExecution(definition, success, costTimeMs, errorMessage, null);
    }

    public void recordEngineExecution(RuleDefinition definition, boolean success, Long costTimeMs,
                                      String errorMessage, ProjectAuthContext authContext) {
        recordEngineExecutionWithBasis(definition, success, costTimeMs, errorMessage, authContext, "CURRENT_CONFIG");
    }

    public void recordLegacyEngineExecution(RuleDefinition definition, boolean success, Long costTimeMs,
                                             String errorMessage, ProjectAuthContext authContext) {
        recordEngineExecutionWithBasis(definition, success, costTimeMs, errorMessage, authContext, "LEGACY_REPLAY");
    }

    private void recordEngineExecutionWithBasis(RuleDefinition definition, boolean success, Long costTimeMs,
                                                String errorMessage, ProjectAuthContext authContext, String basis) {
        for (RuleBillingRecord record : buildEngineExecutionRecords(definition, success, costTimeMs,
                errorMessage, authContext, LocalDateTime.now(), basis)) {
            persistEngineBillingRecord(record);
        }
    }

    /** 在接受执行事件之前冻结；失败也形成可恢复的明确异常事实，禁止重放时重新定价。 */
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

    public void recordEngineExecutionLog(RuleExecutionLog log) {
        recordEngineExecutionLog(log, null);
    }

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

    public boolean isRuleAccessible(Long projectId, String ruleCode) {
        if (projectId == null || !hasText(ruleCode)) {
            return false;
        }
        return definitionMapper.selectCount(projectRuleWrapper(ruleCode, projectId)) > 0;
    }

    public boolean isRuleAccessibleGlobally(String ruleCode) {
        return hasText(ruleCode) && definitionMapper.selectCount(new LambdaQueryWrapper<RuleDefinition>()
                .eq(RuleDefinition::getRuleCode, ruleCode)) > 0;
    }

    public RuleDefinition findDefinitionByRuleCodeGlobally(String ruleCode) {
        return hasText(ruleCode) ? findDefinitionByRuleCode(ruleCode) : null;
    }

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

    private void persistApiBillingRecord(RuleBillingRecord record) {
        try {
            insertRecord(record);
        } catch (DuplicateKeyException duplicate) {
            if (!hasText(record.getBillingDedupKey()) || findByBillingDedupKey(record.getBillingDedupKey()) == null) throw duplicate;
        }
    }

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

    protected RuleProject findProject(Long projectId) {
        return projectMapper.selectById(projectId);
    }

    protected RuleDefinition findDefinitionByRuleCode(String ruleCode) {
        return definitionMapper.selectOne(new LambdaQueryWrapper<RuleDefinition>()
                .eq(RuleDefinition::getRuleCode, ruleCode));
    }

    protected RuleDefinition findDefinitionByRuleCode(String ruleCode, Long projectId) {
        return definitionMapper.selectOne(projectRuleWrapper(ruleCode, projectId));
    }

    private LambdaQueryWrapper<RuleDefinition> projectRuleWrapper(String ruleCode, Long projectId) {
        return new LambdaQueryWrapper<RuleDefinition>()
                .eq(RuleDefinition::getRuleCode, ruleCode)
                .and(w -> w.eq(RuleDefinition::getProjectId, projectId)
                        .or()
                        .exists("SELECT 1 FROM rule_definition_ref rdr "
                                + "WHERE rdr.definition_id = rule_definition.id AND rdr.project_id = " + projectId));
    }

    protected void insertRecord(RuleBillingRecord record) {
        if (recordMapper.insert(record) != 1) {
            throw new IllegalStateException("计费明细未写入");
        }
    }

    /**
     * Persist one logical engine billing record without a select-then-insert
     * race.  The unique database key is the authority when multiple engine
     * nodes report the same root trace concurrently.  A duplicate insert is
     * therefore converted into an update of the already-owned row.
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

    protected RuleBillingRecord findByBillingDedupKey(String billingDedupKey) {
        return recordMapper.selectOne(new LambdaQueryWrapper<RuleBillingRecord>()
                .eq(RuleBillingRecord::getBillingDedupKey, billingDedupKey)
                .last("LIMIT 1 FOR UPDATE"));
    }

    /** 升级保护：只识别同一执行的未归属历史账单，不按可复用业务编码推断配置ID。 */
    protected boolean hasLegacyEngineRecord(String rootTraceId) {
        return recordMapper.selectOne(new LambdaQueryWrapper<RuleBillingRecord>()
                .select(RuleBillingRecord::getId)
                .eq(RuleBillingRecord::getRootTraceId, rootTraceId)
                .eq(RuleBillingRecord::getBillingTarget, TARGET_ENGINE)
                .isNull(RuleBillingRecord::getBillingConfigId)
                .last("LIMIT 1")) != null;
    }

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

    private static int attempt(RuleBillingRecord record) {
        return record.getAttemptNo() == null ? 1 : record.getAttemptNo();
    }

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

    protected void deleteSummaries(LocalDate summaryDate) {
        summaryMapper.delete(new LambdaQueryWrapper<RuleBillingSummary>()
                .eq(RuleBillingSummary::getSummaryDate, summaryDate));
    }

    private void applyAuthAttribution(RuleBillingRecord record, ProjectAuthContext authContext) {
        if (authContext == null) return;
        record.setAuthId(authContext.getAuthId());
        record.setAuthCode(authContext.getAuthCode());
        record.setAuthType(authContext.getAuthType());
        record.setTokenId(authContext.getTokenId());
        record.setTokenCode(authContext.getTokenCode());
        record.setAuthPhase(authContext.getAuthPhase());
    }

    private BigDecimal resolveQuantity(String chargeType, boolean success, Long costTimeMs) {
        if ("SUCCESS".equals(chargeType) && !success) {
            return BigDecimal.ZERO;
        }
        if ("DURATION".equals(chargeType)) {
            return new BigDecimal(costTimeMs == null ? 0L : costTimeMs).divide(new BigDecimal("1000"), 6, RoundingMode.HALF_UP);
        }
        return BigDecimal.ONE;
    }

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

    private void fillConfigProjectName(List<RuleBillingConfig> list) {
        if (list == null || list.isEmpty()) return;
        for (RuleBillingConfig config : list) {
            if (config.getProjectId() != null && config.getProjectId() > 0) {
                RuleProject project = projectMapper.selectById(config.getProjectId());
                config.setProjectName(project == null ? null : project.getProjectName());
            }
        }
    }

    private BigDecimal nullToZero(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    private boolean hasText(String value) {
        return value != null && !value.trim().isEmpty();
    }
}
