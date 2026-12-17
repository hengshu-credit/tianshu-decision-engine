package com.hengshucredit.rule.server.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.hengshucredit.rule.model.dto.*;
import com.hengshucredit.rule.model.entity.RuleApiDocScenario;
import com.hengshucredit.rule.model.entity.RuleRegressionEvidence;
import com.hengshucredit.rule.model.entity.RuleRevision;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.artifact.RulePreflightValidationService;
import com.hengshucredit.rule.server.artifact.Sha256Digests;
import com.hengshucredit.rule.server.mapper.RuleApiDocScenarioMapper;
import com.hengshucredit.rule.server.mapper.RuleRegressionEvidenceMapper;
import com.hengshucredit.rule.server.mapper.RuleRevisionMapper;
import jakarta.annotation.Resource;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** 只记录服务端实际执行的固定用例证据。以修订内容、字段、依赖和用例摘要判断结论能否用于发布。 */
@Service
public class RuleRegressionEvidenceService {
    @Resource private RuleRegressionEvidenceMapper evidenceMapper;
    @Resource private RuleApiDocScenarioMapper scenarioMapper;
    @Resource private RuleRevisionMapper revisionMapper;
    @Resource private com.hengshucredit.rule.server.mapper.RuleDefinitionMapper definitionMapper;
    @Resource private com.hengshucredit.rule.server.mapper.DecisionArtifactMapper artifactMapper;
    @Resource private RuleTestExpectationService expectationService;
    @Resource private ConsoleOperatorResolver operatorResolver;
    @Resource @Lazy private RulePreflightValidationService preflight;

    /**
     * 固定一次校验所依赖的身份信息，在运行前后比较以识别中途变更。
     *
     * @param contentDigest 修订的内容摘要
     * @param dependencyDigest 当前依赖闭包摘要
     * @param fieldDigest 字段契约摘要，已冻结制品可省略
     * @param modelDigest 模型原文摘要
     * @param compiledScript 实际编译脚本
     * @param valid 当前修订是否通过基础预检
     */
    public record Stamp(String contentDigest, String dependencyDigest, String fieldDigest,
                        String modelDigest, String compiledScript, boolean valid) { }
    /**
     * 关联执行开始记录和当时的依据，结束或失败时原样传回。
     *
     * @param row 正在执行的证据行
     * @param stamp 开始时的修订指纹
     */
    public record Run(RuleRegressionEvidence row, Stamp stamp) { }

    /**
     * 锁定规则后复查已保存用例和执行目标，使用临时参数或不匹配的目标时仅保留诊断。
     *
     * @param definitionId 规则定义主键
     * @param scenario 规则的固定测试用例
     * @param target 实际解析后的测试目标
     * @param input 实际提交的用例请求文本
     * @param expectation 预期校验配置JSON
     * @param expected 预期响应JSON
     * @param projectId 业务所属项目主键，空值表示全局
     * @return 本次执行凭据，未提供固定用例时为空
     */
    @org.springframework.transaction.annotation.Transactional
    public Run begin(Long definitionId, RuleApiDocScenario scenario, RuleTestTargetResolver.Target target,
                     String input, String expectation, String expected, Long projectId) {
        if (scenario == null) return null;
        lockDefinition(definitionId);
        scenario = loadCase(scenario.getId());
        if (scenario == null || !definitionId.equals(scenario.getDefinitionId())) throw new IllegalArgumentException("固定用例已删除或不属于当前规则");
        RuleRegressionEvidence row = new RuleRegressionEvidence();
        row.setDefinitionId(definitionId); row.setScenarioId(scenario.getId()); row.setScenarioName(scenario.getScenarioName());
        row.setScenarioDigest(scenarioDigest(scenario));
        row.setProjectId(target == null ? projectId : target.projectId());
        row.setSourceType(target == null ? "WORKSPACE" : target.identity().getSourceType());
        row.setSourceId(target == null ? null : target.identity().getSourceId());
        row.setExecutionIdentityJson(target == null ? null : CanonicalJson.write(target.identity()));
        row.setRevisionId(target == null || target.identity().getRevisionId() == null ? null : Long.valueOf(target.identity().getRevisionId()));
        row.setState("RUNNING"); row.setEligible(0); row.setCreateTime(LocalDateTime.now()); row.setExecutedBy(actor());
        Stamp stamp = row.getRevisionId() == null ? null : currentStamp(definitionId, row.getRevisionId());
        if (stamp == null || !stamp.valid()) row.setMessage("未绑定可验证的已保存修订，仅保留诊断记录");
        else if (!Objects.equals(row.getScenarioDigest(), scenarioDigest(input, expectation, expected)))
            row.setMessage("使用了临时输入或预期；请保存固定用例后重新执行");
        else if (!Integer.valueOf(1).equals(scenario.getStatus())) row.setMessage("用例未启用，仅保留诊断记录");
        else if (!Objects.equals(stamp.modelDigest(), target.identity().getModelDigest())
                || (stamp.fieldDigest() != null && !Objects.equals(stamp.compiledScript(), target.compiledScript()))
                || (stamp.fieldDigest() != null && !stamp.fieldDigest().equals(RulePreflightValidationService.fieldDigest(target.fields()))))
            row.setMessage("执行目标与当前修订契约不同，请重新选择草稿和执行项目");
        else row.setEligible(1);
        if (stamp != null) { row.setContentDigest(stamp.contentDigest()); row.setDependencyDigest(stamp.dependencyDigest()); }
        insert(row);
        return new Run(row, stamp);
    }

    /**
     * 记录服务端执行及断言结论，并复核内容和用例是否在执行期间变更，变更后标记证据过期。
     *
     * @param run 开始阶段保存的证据记录及内容指纹
     * @param execution 规则实际执行结果
     * @param validation 预期断言的校验结果
     * @return 报告主键文本，无可记录的执行时为空
     */
    @org.springframework.transaction.annotation.Transactional
    public String complete(Run run, RuleResult execution, TestExpectationResult validation) {
        if (run == null) return null;
        RuleRegressionEvidence row = run.row();
        lockDefinition(row.getDefinitionId());
        row.setState("COMPLETED"); row.setSuccess(execution.isSuccess() ? 1 : 0);
        row.setValidationStatus(validation.getStatus()); row.setTraceId(execution.getTraceId());
        row.setExecutionIdentityJson(CanonicalJson.write(execution.getExecutionIdentity()));
        String details = CanonicalJson.write(validation);
        if (details.length() > 262144) details = CanonicalJson.write(Map.of("status", validation.getStatus(),
                "message", "报告详情超过上限，仅保留校验结论；请查看本次执行结果", "truncated", true));
        row.setValidationJson(details);
        if (Integer.valueOf(1).equals(row.getEligible())) {
            Stamp after = currentStamp(row.getDefinitionId(), row.getRevisionId());
            RuleApiDocScenario current = loadCase(row.getScenarioId());
            if (after == null || !after.valid() || !Objects.equals(run.stamp().contentDigest(), after.contentDigest())
                    || !Objects.equals(run.stamp().dependencyDigest(), after.dependencyDigest())
                    || current == null || !Objects.equals(row.getScenarioDigest(), scenarioDigest(current))
                    || execution.getExecutionIdentity() == null
                    || !Objects.equals(String.valueOf(row.getRevisionId()), execution.getExecutionIdentity().getRevisionId())) {
                row.setState("STALE"); row.setMessage("执行期间内容、依赖或用例发生变化，本记录不能用于发布");
            } else row.setMessage(validation.getMessage());
        }
        row.setCompletedAt(LocalDateTime.now()); completeUpdate(row);
        return String.valueOf(row.getId());
    }

    /**
     * 测试异常退出时将尚在运行的证据更新为失败，避免沿用历史通过结论。
     *
     * @param run 开始阶段保存的证据记录及内容指纹
     * @param failure 导致执行中断的异常
     */
    @org.springframework.transaction.annotation.Transactional
    public void fail(Run run, RuntimeException failure) {
        if (run == null) return;
        RuleRegressionEvidence row = run.row();
        lockDefinition(row.getDefinitionId());
        row.setState("ERROR"); row.setSuccess(0); row.setValidationStatus("NOT_EVALUATED");
        row.setMessage("测试未完成，请重新执行：" + failure.getClass().getSimpleName());
        row.setCompletedAt(LocalDateTime.now()); completeUpdate(row);
    }

    /**
     * 以启用用例为基准逐项核对最新证据，只有全部通过且摘要一致时才允许发布。
     *
     * @param definitionId 规则定义主键
     * @param revisionId 规则修订主键
     * @param contentDigest 修订的内容摘要
     * @param dependencyDigest 当前依赖闭包摘要
     * @return 含缺失、过期、失败与通过计数的回归结论
     */
    public RuleRegressionGate check(Long definitionId, Long revisionId, String contentDigest, String dependencyDigest) {
        List<RuleApiDocScenario> scenarios = enabledCases(definitionId);
        RuleRegressionGate gate = new RuleRegressionGate(); gate.setRequiredCount(scenarios.size());
        Map<Long, RuleRegressionEvidence> latest = new LinkedHashMap<>();
        if (!scenarios.isEmpty() && revisionId != null) latestEvidence(definitionId, revisionId).forEach(row -> latest.put(row.getScenarioId(), row));
        for (RuleApiDocScenario scenario : scenarios) {
            RuleRegressionEvidence row = latest.get(scenario.getId());
            String status;
            if (row == null) { status = "MISSING"; gate.setMissingCount(gate.getMissingCount() + 1); }
            else if ("STALE".equals(row.getState()) || !Objects.equals(row.getContentDigest(), contentDigest)
                    || !Objects.equals(row.getDependencyDigest(), dependencyDigest)
                    || !Objects.equals(row.getScenarioDigest(), scenarioDigest(scenario))) {
                status = "STALE"; gate.setStaleCount(gate.getStaleCount() + 1);
            } else if ("COMPLETED".equals(row.getState()) && Integer.valueOf(1).equals(row.getSuccess())
                    && "PASSED".equals(row.getValidationStatus())) {
                status = "PASSED"; gate.setPassedCount(gate.getPassedCount() + 1);
            } else {
                status = "RUNNING".equals(row.getState()) ? "RUNNING" : row.getValidationStatus();
                gate.setFailedCount(gate.getFailedCount() + 1);
            }
            gate.getCases().add(new RuleRegressionGate.CaseStatus(String.valueOf(scenario.getId()), scenario.getScenarioName(),
                    row == null ? null : String.valueOf(row.getId()), status));
        }
        gate.setAllowed(gate.getPassedCount() == gate.getRequiredCount());
        gate.setMessage(scenarios.isEmpty() ? "暂无启用的固定用例，可继续审批发布"
                : gate.isAllowed() ? "全部 " + scenarios.size() + " 个固定用例已通过，内容与依赖证据有效"
                : "固定用例回归未全部通过：未测 " + gate.getMissingCount() + "，已过期 " + gate.getStaleCount()
                    + "，未通过或未完成 " + gate.getFailedCount() + "；请在规则测试页选择此草稿并执行固定用例");
        return gate;
    }

    /**
     * 正式预检时将回归结论加入发布门禁，未通过时更新报告有效性。
     *
     * @param definitionId 规则定义主键
     * @param report 待填充回归信息的预检报告
     */
    public void appendGate(Long definitionId, RulePreflightReport report) {
        RuleRegressionGate gate = report.getRegression() == null
                ? check(definitionId, report.getRevisionId(), report.getContentDigest(), report.getDependencyDigest()) : report.getRegression();
        report.setRegression(gate);
        report.getWarnings().removeIf(issue -> List.of("NO_REGRESSION_CASES", "REGRESSION_PENDING").contains(issue.getCode()));
        if (!gate.isAllowed()) report.getErrors().add(RuleValidationIssue.error("REGRESSION_REQUIRED", "$", gate.getMessage()));
        report.setValid(report.getErrors().isEmpty());
    }

    /**
     * 为设计器预览补充回归状态摘要，保留原有配置检查结论。
     *
     * @param definitionId 规则定义主键
     * @param report 待填充回归信息的预检报告
     */
    public void appendSummary(Long definitionId, RulePreflightReport report) {
        RuleRegressionGate gate = check(definitionId, report.getRevisionId(), report.getContentDigest(), report.getDependencyDigest());
        report.setRegression(gate);
    }

    /**
     * 发布事务内重算修订证据指纹，基础检查或固定用例回归不通过时终止发布。
     *
     * @param revision 待正式发布的持久化修订
     */
    public void requirePublication(RuleRevision revision) {
        Stamp stamp = currentStamp(revision.getDefinitionId(), revision.getId());
        if (stamp == null || !stamp.valid()) throw new IllegalArgumentException("当前修订未通过配置检查，请先修复编译、字段和依赖问题");
        RuleRegressionGate gate = check(revision.getDefinitionId(), revision.getId(), stamp.contentDigest(), stamp.dependencyDigest());
        if (!gate.isAllowed()) throw new IllegalArgumentException(gate.getMessage());
    }

    /**
     * 在规则历史页面分页查看服务端保存的测试记录。
     *
     * @param definitionId 规则定义主键
     * @param pageNum 从1开始的页码
     * @param pageSize 每页记录数，最大100条
     * @return 当前规则可见的回归报告摘要页
     */
    public IPage<RuleRegressionEvidence> history(Long definitionId, int pageNum, int pageSize) {
        if (pageNum < 1 || pageSize < 1 || pageSize > 100) throw new IllegalArgumentException("报告分页参数无效");
        return evidenceMapper.selectPage(new Page<>(pageNum, pageSize), new LambdaQueryWrapper<RuleRegressionEvidence>()
                .select(RuleRegressionEvidence.class, field -> !"validationJson".equals(field.getProperty()))
                .eq(RuleRegressionEvidence::getDefinitionId, definitionId).orderByDesc(RuleRegressionEvidence::getId));
    }

    /**
     * 同时限定规则和报告主键，防止读取其他规则的证据。
     *
     * @param definitionId 规则定义主键
     * @param reportId 回归证据主键
     * @return 指定报告的完整执行记录
     */
    public RuleRegressionEvidence detail(Long definitionId, Long reportId) {
        RuleRegressionEvidence row = evidenceMapper.selectOne(new LambdaQueryWrapper<RuleRegressionEvidence>()
                .eq(RuleRegressionEvidence::getDefinitionId, definitionId).eq(RuleRegressionEvidence::getId, reportId));
        if (row == null) throw new IllegalArgumentException("报告不存在或不可访问");
        return row;
    }

    /**
     * 对已有修订重新核对最新有效证据，配置无效时先要求修复。
     *
     * @param definitionId 规则定义主键
     * @param revisionId 规则修订主键
     * @return 当前修订的固定用例门禁结论
     */
    public RuleRegressionGate checkRevision(Long definitionId, Long revisionId) {
        Stamp stamp = currentStamp(definitionId, revisionId);
        if (stamp == null || !stamp.valid()) throw new IllegalArgumentException("当前修订未通过配置检查，请先修复编译、字段和依赖问题");
        return check(definitionId, revisionId, stamp.contentDigest(), stamp.dependencyDigest());
    }

    /**
     * 已批准、发布或下线的修订从制品清单核对摘要，其他修订重新预检且避免递归读取回归摘要。
     *
     * @param definitionId 规则定义主键
     * @param revisionId 规则修订主键
     * @return 内容与依赖指纹，归属或冻结信息无法验证时为空
     */
    protected Stamp currentStamp(Long definitionId, Long revisionId) {
        RuleRevision revision = revisionMapper.selectById(revisionId);
        if (revision == null || !definitionId.equals(revision.getDefinitionId()) || "DELETED".equals(revision.getState())) return null;
        if (List.of("APPROVED", "PUBLISHED", "OFFLINE").contains(revision.getState()) && revision.getContentDigest() != null) {
            var artifact = artifactMapper.selectOne(new com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<com.hengshucredit.rule.model.entity.DecisionArtifact>()
                    .select("id", "definition_id", "revision_id", "validation_report_json", "manifest_json").eq("id", revision.getArtifactId()));
            if (artifact == null || !definitionId.equals(artifact.getDefinitionId()) || !revisionId.equals(artifact.getRevisionId())) return null;
            Map<String, Object> manifest = CanonicalJson.readMap(artifact.getManifestJson());
            if (!(manifest.get("metadata") instanceof Map<?, ?> metadata)
                    || !Objects.equals(revision.getContentDigest(), metadata.get("contentDigest"))) return null;
            return new Stamp(revision.getContentDigest(), (String) metadata.get("dependencyDigest"), null,
                    Sha256Digests.text(revision.getModelJson()), revision.getCompiledScript(),
                    Boolean.TRUE.equals(CanonicalJson.readMap(artifact.getValidationReportJson()).get("valid")));
        }
        RulePreflightReport report = preflight.validatePreview(revision, false);
        return new Stamp(report.getContentDigest(), report.getDependencyDigest(), report.getFieldDigest(),
                Sha256Digests.text(revision.getModelJson()), report.getCompiledScript(), report.isValid());
    }

    /**
     * 从已保存用例的请求、预期配置和响应计算可复现指纹。
     *
     * @param scenario 规则的固定测试用例
     * @return 固定用例的规范内容摘要
     */
    public String scenarioDigest(RuleApiDocScenario scenario) {
        return scenarioDigest(scenario.getRequestJson(), scenario.getExpectationJson(), scenario.getResponseJson());
    }

    /**
     * 对三份报文解析并规范化后计算摘要，保留数值精度以识别实际差异。
     *
     * @param input 实际提交的用例请求文本
     * @param expectation 预期校验配置JSON
     * @param expected 预期响应JSON
     * @return 本次执行用例的 SHA-256 摘要
     */
    public String scenarioDigest(String input, String expectation, String expected) {
        return Sha256Digests.text(CanonicalJson.write(Map.of(
                "input", expectationService.readJsonObject(input, "请求报文"),
                "expectation", expectationService.readJsonObject(expectation == null || expectation.isBlank()
                        ? "{\"version\":1,\"mode\":\"SNAPSHOT\"}" : expectation, "预期配置"),
                "expected", expectationService.readJsonObject(expected, "预期结果"))));
    }

    /**
     * 查询发布前需要逐一核验的固定用例。
     *
     * @param definitionId 规则定义主键
     * @return 当前规则全部启用的测试场景
     */
    protected List<RuleApiDocScenario> enabledCases(Long definitionId) {
        return scenarioMapper.selectList(new LambdaQueryWrapper<RuleApiDocScenario>().eq(RuleApiDocScenario::getDefinitionId, definitionId)
                .eq(RuleApiDocScenario::getStatus, 1).orderByAsc(RuleApiDocScenario::getSortOrder).orderByAsc(RuleApiDocScenario::getId).last("FOR UPDATE"));
    }
    /**
     * 运行前后按主键重读固定用例以识别删除和修改。
     *
     * @param id 固定用例主键
     * @return 数据库中当前用例
     */
    protected RuleApiDocScenario loadCase(Long id) { return scenarioMapper.selectById(id); }
    /**
     * 按修订读取每个固定用例最近一次有资格的服务端证据。
     *
     * @param definitionId 规则定义主键
     * @param revisionId 规则修订主键
     * @return 供逐个校验的最新证据列表
     */
    protected List<RuleRegressionEvidence> latestEvidence(Long definitionId, Long revisionId) { return evidenceMapper.latestByCase(definitionId, revisionId); }
    /**
     * 保存报告时解析本次测试的操作身份。
     *
     * @return 当前操作人显示名
     */
    protected String actor() { return operatorResolver.resolve(); }
    /**
     * 创建或完成证据时与规则变更串行，无法锁定规则时拒绝记录。
     *
     * @param id 规则定义主键
     */
    protected void lockDefinition(Long id) {
        var definition = definitionMapper.selectOne(new com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<com.hengshucredit.rule.model.entity.RuleDefinition>()
                .select("id").eq("id", id).ne("status", -1).last("FOR UPDATE"));
        if (definition == null) throw new IllegalArgumentException("规则不存在或不可访问");
    }
    /**
     * 保存运行中的证据，只有具备发布资格的记录才更新用例最新指针。
     *
     * @param row 已核对用例和执行身份的运行记录
     */
    protected void insert(RuleRegressionEvidence row) {
        evidenceMapper.insert(row);
        if (Integer.valueOf(1).equals(row.getEligible())) evidenceMapper.pinLatest(row.getDefinitionId(), row.getRevisionId(), row.getScenarioId(), row.getId());
    }
    /**
     * 按预期状态完成证据更新，其他操作已改变报告时拒绝覆盖。
     *
     * @param row 填写好执行结论的报告记录
     */
    protected void completeUpdate(RuleRegressionEvidence row) {
        int updated = evidenceMapper.update(row, new LambdaUpdateWrapper<RuleRegressionEvidence>()
                .eq(RuleRegressionEvidence::getId, row.getId()).eq(RuleRegressionEvidence::getState, "RUNNING"));
        if (updated != 1) throw new IllegalStateException("回归报告状态已变化，请重新加载报告");
    }
}
