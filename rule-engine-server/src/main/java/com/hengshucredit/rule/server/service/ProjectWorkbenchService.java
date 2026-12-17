package com.hengshucredit.rule.server.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengshucredit.rule.model.dto.ProjectWorkbenchDTO;
import com.hengshucredit.rule.model.entity.GovernanceApprovalRequest;
import com.hengshucredit.rule.model.entity.RuleDefinition;
import com.hengshucredit.rule.model.entity.RuleExecutionLog;
import com.hengshucredit.rule.model.entity.RuleModel;
import com.hengshucredit.rule.model.entity.RuleProject;
import com.hengshucredit.rule.model.entity.RuleVariable;
import com.hengshucredit.rule.server.mapper.GovernanceApprovalRequestMapper;
import com.hengshucredit.rule.server.mapper.RuleApiDocScenarioMapper;
import com.hengshucredit.rule.server.mapper.RuleDbDatasourceMapper;
import com.hengshucredit.rule.server.mapper.RuleDefinitionMapper;
import com.hengshucredit.rule.server.mapper.RuleExecutionLogMapper;
import com.hengshucredit.rule.server.mapper.RuleExternalDatasourceMapper;
import com.hengshucredit.rule.server.mapper.RuleModelMapper;
import com.hengshucredit.rule.server.mapper.RuleProjectMapper;
import com.hengshucredit.rule.server.mapper.RuleSftpDatasourceMapper;
import com.hengshucredit.rule.server.mapper.RuleVariableMapper;
import com.hengshucredit.rule.server.health.RuleWarmupState;
import com.hengshucredit.rule.server.health.RuleWarmupStatus;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import jakarta.annotation.Resource;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.function.LongConsumer;
import java.util.stream.Collectors;

/** 汇总项目工作台需要的资源与运行信息。 */
@Slf4j
@Service
public class ProjectWorkbenchService {
    @Resource
    private com.hengshucredit.rule.server.security.ConsoleAccessGuard accessGuard;
    @Resource private com.hengshucredit.rule.server.security.ConsoleProjectAccess consoleProjects;

    @Resource
    private RuleProjectMapper projectMapper;
    @Resource
    private RuleVariableMapper variableMapper;
    @Resource
    private RuleExternalDatasourceMapper externalDatasourceMapper;
    @Resource
    private RuleDbDatasourceMapper dbDatasourceMapper;
    @Resource
    private RuleSftpDatasourceMapper sftpDatasourceMapper;
    @Resource
    private RuleModelMapper modelMapper;
    @Resource
    private RuleDefinitionMapper definitionMapper;
    @Resource
    private RuleApiDocScenarioMapper scenarioMapper;
    @Resource
    private GovernanceApprovalRequestMapper approvalRequestMapper;
    @Resource
    private RuleExecutionLogMapper executionLogMapper;
    @Resource
    private RuleReferenceIntegrityService referenceIntegrityService;
    @Resource
    private RuleWarmupStatus ruleWarmupStatus;

    /**
     * 汇总指定项目的资源、运行情况和待检查事项。
     *
     * @param projectId 业务所属项目的主键
     * @return 当前项目工作台的各项统计与检查结果
     */
    public ProjectWorkbenchDTO getWorkbench(Long projectId) {
        RuleProject project = projectId == null ? null : projectMapper.selectById(projectId);
        if (project == null || Integer.valueOf(-1).equals(project.getStatus())) {
            throw new IllegalArgumentException("项目不存在");
        }

        ProjectWorkbenchDTO result = new ProjectWorkbenchDTO();
        result.setObservedAt(LocalDateTime.now());
        result.setProject(toSummary(project));
        ProjectWorkbenchDTO.Metrics metrics = new ProjectWorkbenchDTO.Metrics();
        result.setMetrics(metrics);

        metrics.setFieldCount(read(result, Section.FIELD,
                () -> variableMapper.selectCount(
                        new LambdaQueryWrapper<RuleVariable>()
                                .eq(RuleVariable::getScope, "PROJECT")
                                .eq(RuleVariable::getProjectId, projectId)
                                .ne(RuleVariable::getStatus, -1))));

        readSources(result, Section.EXTERNAL, externalDatasourceMapper, metrics::setExternalDataSourceCount,
                metrics::setEnabledExternalDataSourceCount);
        readSources(result, Section.DATABASE, dbDatasourceMapper, metrics::setDatabaseDataSourceCount,
                metrics::setEnabledDatabaseDataSourceCount);
        readSources(result, Section.SFTP, sftpDatasourceMapper, metrics::setSftpDataSourceCount,
                metrics::setEnabledSftpDataSourceCount);
        metrics.setDataSourceCount(sum(sum(metrics.getExternalDataSourceCount(), metrics.getDatabaseDataSourceCount()), metrics.getSftpDataSourceCount()));
        metrics.setEnabledDataSourceCount(sum(sum(metrics.getEnabledExternalDataSourceCount(), metrics.getEnabledDatabaseDataSourceCount()), metrics.getEnabledSftpDataSourceCount()));

        metrics.setModelCount(read(result, Section.MODEL,
                () -> modelMapper.selectCount(
                        new LambdaQueryWrapper<RuleModel>()
                                .eq(RuleModel::getScope, "PROJECT")
                                .eq(RuleModel::getProjectId, projectId)
                                .ne(RuleModel::getStatus, -1))));

        List<RuleDefinition> rules = read(result, Section.RULE,
                () -> definitionMapper.selectList(projectRuleQuery(projectId)));
        if (rules != null) {
            metrics.setRuleCount((long) rules.size());
            metrics.setDraftRuleCount(rules.stream()
                    .filter(value -> Integer.valueOf(0).equals(value.getStatus()))
                    .count());
            metrics.setPublishedRuleCount(rules.stream()
                    .filter(value -> Integer.valueOf(1).equals(value.getStatus()))
                    .count());
            loadScenarioCoverage(result, rules);
        }

        metrics.setPendingApprovalCount(read(result, Section.APPROVAL,
                () -> approvalRequestMapper.selectCount(
                        new LambdaQueryWrapper<GovernanceApprovalRequest>()
                                .eq(GovernanceApprovalRequest::getProjectId, projectId)
                                .eq(GovernanceApprovalRequest::getStatus, "PENDING"))));

        LocalDateTime recentBegin = LocalDateTime.now().minusHours(24);
        metrics.setRecentExecutionCount(read(result, Section.RUN_COUNT,
                () -> executionLogMapper.selectLogicalCount(
                        new LambdaQueryWrapper<RuleExecutionLog>()
                                .eq(RuleExecutionLog::getExecutionProjectId, projectId)
                                .ge(RuleExecutionLog::getCreateTime, recentBegin))));
        metrics.setRecentSuccessCount(read(result, Section.RUN_SUCCESS,
                () -> executionLogMapper.selectLogicalCount(
                        new LambdaQueryWrapper<RuleExecutionLog>()
                                .eq(RuleExecutionLog::getExecutionProjectId, projectId)
                                .eq(RuleExecutionLog::getSuccess, 1)
                                .ge(RuleExecutionLog::getCreateTime, recentBegin))));
        metrics.setRecentSuccessRate(successRate(
                metrics.getRecentExecutionCount(),
                metrics.getRecentSuccessCount()));

        RuleExecutionLog latest = read(result, Section.RECENT,
                () -> executionLogMapper.selectRecentSummary(
                            new LambdaQueryWrapper<RuleExecutionLog>()
                                    .eq(RuleExecutionLog::getExecutionProjectId, projectId)
                                    .orderByDesc(RuleExecutionLog::getCreateTime)
                                    .orderByDesc(RuleExecutionLog::getId)
                                    .last("LIMIT 1")));
        result.setRecentExecution(toRecentExecution(latest));
        result.setChecks(buildChecks(project, metrics, latest, sourceChecks(result)));
        if (ruleWarmupStatus != null && canView(projectId, "rule:view")) {
            result.setWarmup(consoleProjects == null ? ruleWarmupStatus.details()
                    : consoleProjects.globalStatusSummary(ruleWarmupStatus.details(), "rule:view"));
            result.getChecks().add(warmupCheck(ruleWarmupStatus.details()));
        }
        result.getChecks().replaceAll(item -> {
            if (!canInspect(projectId, item.getCode())) {
                return check(item.getCode(), item.getTitle(), "RESTRICTED", "当前账户未获此项目检查项所需的查看权限。", null, null);
            }
            return "FIELD".equals(item.getCode()) ? checkRuleFieldReferences(rules) : item;
        });
        return result;
    }

    /**
     * 判断当前账户能否查看该工作台区块。供 {@code read} 使用。
     *
     * @param projectId 业务所属项目的主键
     * @param permission 需要核对的权限码
     * @return 满足条件时返回 true，否则返回 false
     */
    private boolean canView(Long projectId, String permission) {
        var scope = consoleProjects == null ? null : consoleProjects.current();
        if (scope != null && scope.userId() != null) return scope.can(permission, projectId);
        return accessGuard == null || accessGuard.can(permission);
    }

    /**
     * 判断当前用户能否检查对应业务模块。供 {@code getWorkbench} 使用。
     *
     * @param projectId 业务所属项目的主键
     * @param checkCode 检查编码
     * @return 满足条件时返回 true，否则返回 false
     */
    private boolean canInspect(Long projectId, String checkCode) {
        return switch (checkCode) {
            case "FIELD" -> canView(projectId, "rule:view") && canView(projectId, "variable:view");
            case "RULE", "TEST", "PUBLISH", "WARMUP" -> canView(projectId, "rule:view");
            case "RUN" -> canView(projectId, "rule:view") && canView(projectId, "log:view");
            case "SOURCE" -> true; // 各分类已独立鉴权，下方只处理全部可读的汇总项。
            case "MODEL" -> canView(projectId, "model:view");
            case "APPROVAL" -> canView(projectId, "approval:view");
            default -> canView(projectId, "project:view");
        };
    }

    /**
     * 整理执行器预热情况。供 {@code getWorkbench} 使用。
     *
     * @param details 明细
     * @return 检查条目
     */
    private ProjectWorkbenchDTO.CheckItem warmupCheck(Map<String, Object> details) {
        String state = String.valueOf(details.getOrDefault("state", "NOT_STARTED"));
        Number failures = details.get("failureCount") instanceof Number
                ? (Number) details.get("failureCount") : 0;
        if (RuleWarmupState.FAILED.name().equals(state)) {
            return check("WARMUP", "检查规则预热", "ACTION_REQUIRED",
                    "有 " + failures.intValue() + " 个已发布规则版本未通过启动预热，请先修复脚本、函数或制品，再重新验证。",
                    "RETRY_WARMUP", "重新验证预热");
        }
        if (RuleWarmupState.WARMING.name().equals(state)) {
            return check("WARMUP", "检查规则预热", "ATTENTION",
                    "规则预热正在进行，请稍后刷新工作台查看结果。", "REFRESH_WORKBENCH", "刷新状态");
        }
        if (RuleWarmupState.READY.name().equals(state)) {
            return check("WARMUP", "检查规则预热", "READY",
                    "已发布规则版本均已完成运行预热。", null, null);
        }
        return check("WARMUP", "检查规则预热", "UNAVAILABLE",
                "尚未获取规则预热结果。", "REFRESH_WORKBENCH", "刷新状态");
    }

    /**
     * 检查规则字段是否存在无效引用。调用入口见 {@code getWorkbench}。
     *
     * @param rules 规则
     * @return 检查条目
     */
    ProjectWorkbenchDTO.CheckItem checkRuleFieldReferences(List<RuleDefinition> rules) {
        if (rules == null) return unavailable("FIELD", "检查规则字段引用");
        if (rules.isEmpty()) {
            return check("FIELD", "检查规则字段引用", "OPTIONAL",
                    "尚未创建规则；可按需使用项目字段、全局字段或无需字段的规则。",
                    "CREATE_RULE", "创建规则");
        }
        try {
            for (RuleReferenceIntegrityService.AuditReport audit : referenceIntegrityService.scanDefinitions(rules)) {
                if (!audit.isValid()) {
                    var issue = audit.getIssues().get(0);
                    String name = rules.stream().filter(rule -> rule.getId().equals(audit.getDefinitionId()))
                            .map(RuleDefinition::getRuleName).findFirst().orElse("未命名规则");
                    return check("FIELD", "检查规则字段引用", "BLOCKED",
                            "规则「" + name + "」：" + issue.getMessage()
                                    + "（" + issue.getPath() + "）。请修复规则中的引用。",
                            "CONFIGURE_RULES", "检查规则引用");
                }
            }
        } catch (RuntimeException error) {
            log.warn("Project rule reference check failed", error);
            return unavailable("FIELD", "检查规则字段引用");
        }
        return check("FIELD", "检查规则字段引用", "READY",
                "已检查 " + rules.size() + " 条规则的稳定字段引用；可使用已启用的项目或全局字段。",
                "CONFIGURE_RULES", "查看规则");
    }

    /**
     * 按项目可见范围构造检查项。调用入口见 {@code getWorkbench}。
     *
     * @param project 业务项目配置
     * @param metrics 指标
     * @param latest 最新
     * @return 检查条目列表
     */
    List<ProjectWorkbenchDTO.CheckItem> buildChecks(
            RuleProject project, ProjectWorkbenchDTO.Metrics metrics,
            RuleExecutionLog latest) {
        return buildChecks(project, metrics, latest, List.of(sourceCheck(metrics)));
    }

    /**
     * 按项目可见范围构造检查项。供 {@code getWorkbench} 使用。
     *
     * @param project 业务项目配置
     * @param metrics 指标
     * @param latest 最新
     * @param sources 来源
     * @return 检查条目列表
     */
    private List<ProjectWorkbenchDTO.CheckItem> buildChecks(RuleProject project, ProjectWorkbenchDTO.Metrics metrics,
            RuleExecutionLog latest, List<ProjectWorkbenchDTO.CheckItem> sources) {
        List<ProjectWorkbenchDTO.CheckItem> checks = new ArrayList<>();
        checks.add(Integer.valueOf(1).equals(project.getStatus())
                ? check("PROJECT", "启用项目", "READY",
                "项目已启用，可以继续配置和验证。", null, null)
                : check("PROJECT", "启用项目", "BLOCKED",
                "项目当前处于停用状态，线上调用不会开放。",
                "MANAGE_PROJECT", "调整项目状态"));

        // 资源数量仅用于概览；实际引用检查完成前不得推断规则字段已就绪。
        checks.add(unavailable("FIELD", "检查规则字段引用"));

        checks.addAll(sources);

        Long modelCount = metrics.getModelCount();
        checks.add(modelCount == null
                ? unavailable("MODEL", "接入预测模型")
                : modelCount > 0
                ? check("MODEL", "接入预测模型", "READY",
                "已配置 " + modelCount + " 个项目模型。",
                "CONFIGURE_MODELS", "查看模型")
                : check("MODEL", "接入预测模型", "OPTIONAL",
                "当前没有项目模型；纯规则项目可以跳过。",
                "CONFIGURE_MODELS", "按需接入"));

        Long totalRules = metrics.getRuleCount();
        Long publishedRules = metrics.getPublishedRuleCount();
        checks.add(totalRules == null
                ? unavailable("RULE", "设计决策规则")
                : totalRules > 0
                ? check("RULE", "设计决策规则", "READY",
                "项目已有 " + totalRules + " 条可管理规则。",
                "CONFIGURE_RULES", "查看规则")
                : check("RULE", "设计决策规则", "ACTION_REQUIRED",
                "尚未创建或关联任何规则。",
                "CREATE_RULE", "创建规则"));

        checks.add(testCaseCheck(metrics));

        Long pending = metrics.getPendingApprovalCount();
        checks.add(pending == null
                ? unavailable("APPROVAL", "处理审批事项")
                : pending > 0
                ? check("APPROVAL", "处理审批事项", "ATTENTION",
                "当前有 " + pending + " 条申请等待审批。",
                "REVIEW_APPROVALS", "处理审批")
                : check("APPROVAL", "处理审批事项", "READY",
                "当前没有等待处理的审批。",
                "REVIEW_APPROVALS", "查看记录"));

        checks.add(publishedRules == null
                ? unavailable("PUBLISH", "发布规则")
                : publishedRules > 0
                ? check("PUBLISH", "发布规则", "READY",
                "已有 " + publishedRules + " 条规则处于发布状态。",
                "CONFIGURE_RULES", "查看生命周期")
                : totalRules != null && totalRules == 0
                ? check("PUBLISH", "发布规则", "BLOCKED",
                "需要先创建规则并完成测试。",
                "CREATE_RULE", "先创建规则")
                : check("PUBLISH", "发布规则", "ACTION_REQUIRED",
                "规则尚未发布，线上调用不会获得生效版本。",
                "CONFIGURE_RULES", "进入生命周期"));

        checks.add(runCheck(metrics, latest));
        return checks;
    }

    /**
     * 运行单项检查并保留失败信息。供 {@code buildChecks} 使用。
     *
     * @param metrics 指标
     * @param latest 最新
     * @return 检查条目
     */
    private ProjectWorkbenchDTO.CheckItem runCheck(
            ProjectWorkbenchDTO.Metrics metrics, RuleExecutionLog latest) {
        String title = "检查执行结果";
        Long published = metrics.getPublishedRuleCount();
        if (published == null) return unavailable("RUN", title);
        if (published == 0) {
            return check("RUN", title, "BLOCKED",
                    "发布规则后才能核对生效版本的执行情况。",
                    "CONFIGURE_RULES", "先发布规则");
        }
        Long recent = metrics.getRecentExecutionCount();
        if (recent == null) return unavailable("RUN", title);
        if (recent == 0) {
            return check("RUN", title, "ACTION_REQUIRED",
                    "规则已发布，但最近 24 小时没有执行记录。",
                    "TEST_RULES", "执行一次验证");
        }
        if (latest != null && Integer.valueOf(0).equals(latest.getSuccess())) {
            return check("RUN", title, "ATTENTION",
                    "最近一次执行失败，请查看日志定位原因。",
                    "VIEW_LOGS", "排查执行失败");
        }
        Long success = metrics.getRecentSuccessCount();
        if (success == null || latest == null || latest.getSuccess() == null) {
            return unavailable("RUN", title);
        }
        if (success < recent) {
            return check("RUN", title, "ATTENTION",
                    "最近 24 小时共有 " + recent + " 次执行，其中 "
                            + (recent - success) + " 次失败，请查看日志。",
                    "VIEW_LOGS", "排查执行失败");
        }
        return check("RUN", title, "READY",
                "最近 24 小时已有 " + recent + " 次执行，当前未发现失败记录；调用来源与修订请查看日志。",
                "VIEW_LOGS", "查看最近执行");
    }

    /**
     * 生成数据来源的检查结果。供 {@code buildChecks} 使用。
     *
     * @param metrics 指标
     * @return 检查条目
     */
    private ProjectWorkbenchDTO.CheckItem sourceCheck(
            ProjectWorkbenchDTO.Metrics metrics) {
        Long total = metrics.getDataSourceCount();
        Long enabled = metrics.getEnabledDataSourceCount();
        if (total == null || enabled == null) {
            return unavailable("SOURCE", "接入业务数据");
        }
        if (total == 0) {
            return check("SOURCE", "接入业务数据", "OPTIONAL",
                    "当前没有项目自有的外数、数据库或 SFTP 数据源；仅使用请求输入或全局来源时可以跳过。",
                    "CONFIGURE_EXTERNAL_SOURCES", "按需接入");
        }
        if (enabled.equals(total)) {
            return check("SOURCE", "接入业务数据", "READY",
                    "已启用 " + enabled + " 个项目自有数据源；不代表连接测试通过，请在数据源页面确认可用性。",
                    sourceAction(metrics), "查看数据源");
        }
        return check("SOURCE", "接入业务数据", "ATTENTION",
                "已配置 " + total + " 个数据源，其中 " + enabled + " 个启用。",
                sourceAction(metrics), "检查数据源");
    }

    /**
     * 汇总项目内的各类数据来源检查。供 {@code getWorkbench} 使用。
     *
     * @param result 项目工作台数据对象
     * @return 检查条目列表
     */
    private List<ProjectWorkbenchDTO.CheckItem> sourceChecks(ProjectWorkbenchDTO result) {
        var metrics = result.getMetrics();
        if (metrics.getDataSourceCount() != null && metrics.getEnabledDataSourceCount() != null) {
            return List.of(sourceCheck(metrics));
        }
        return List.of(
                sourceCategory(result, Section.EXTERNAL, metrics.getExternalDataSourceCount(),
                        metrics.getEnabledExternalDataSourceCount(), "CONFIGURE_EXTERNAL_SOURCES"),
                sourceCategory(result, Section.DATABASE, metrics.getDatabaseDataSourceCount(),
                        metrics.getEnabledDatabaseDataSourceCount(), "CONFIGURE_DATABASE_SOURCES"),
                sourceCategory(result, Section.SFTP, metrics.getSftpDataSourceCount(),
                        metrics.getEnabledSftpDataSourceCount(), "CONFIGURE_SFTP_SOURCES"));
    }

    /**
     * 识别取值来源所属类别。供 {@code sourceChecks} 使用。
     *
     * @param result 项目工作台数据对象
     * @param category 分类
     * @param total 总计
     * @param enabled 是否启用
     * @param action 本次操作类型
     * @return 检查条目
     */
    private ProjectWorkbenchDTO.CheckItem sourceCategory(ProjectWorkbenchDTO result, Section category, Long total,
                                                          Long enabled, String action) {
        String code = category.name();
        if ("RESTRICTED".equals(result.getSectionStates().get(code))) {
            return check(code, category.label, "RESTRICTED", "当前账户没有此类来源的查看权限。", null, null);
        }
        if (total == null || enabled == null) return unavailable(code, category.label);
        if (total == 0) return check(code, category.label, "OPTIONAL", "没有项目自有来源，可按业务需要接入。", action, "按需接入");
        return check(code, category.label, enabled.equals(total) ? "READY" : "ATTENTION",
                "已启用 " + enabled + " / " + total + " 个项目自有来源。", action, "查看来源");
    }

    /**
     * 确定定位到相应来源的操作入口。供 {@code sourceCheck} 使用。
     *
     * @param metrics 指标
     * @return 定位到相应来源的操作入口
     */
    private String sourceAction(ProjectWorkbenchDTO.Metrics metrics) {
        Long external = metrics.getExternalDataSourceCount();
        Long enabledExternal = metrics.getEnabledExternalDataSourceCount();
        if (external != null && enabledExternal != null
                && enabledExternal < external) {
            return "CONFIGURE_EXTERNAL_SOURCES";
        }
        Long database = metrics.getDatabaseDataSourceCount();
        Long enabledDatabase = metrics.getEnabledDatabaseDataSourceCount();
        if (database != null && enabledDatabase != null
                && enabledDatabase < database) {
            return "CONFIGURE_DATABASE_SOURCES";
        }
        Long sftp = metrics.getSftpDataSourceCount();
        Long enabledSftp = metrics.getEnabledSftpDataSourceCount();
        if (sftp != null && enabledSftp != null && enabledSftp < sftp) return "CONFIGURE_SFTP_SOURCES";
        if (external != null && external > 0) {
            return "CONFIGURE_EXTERNAL_SOURCES";
        }
        if (database != null && database > 0) {
            return "CONFIGURE_DATABASE_SOURCES";
        }
        if (sftp != null && sftp > 0) return "CONFIGURE_SFTP_SOURCES";
        return "CONFIGURE_EXTERNAL_SOURCES";
    }

    /**
     * 构造当前项目的规则查询。供 {@code getWorkbench} 使用。
     *
     * @param projectId 业务所属项目的主键
     * @return {@code LambdaQueryWrapper<RuleDefinition>} 实例
     */
    private LambdaQueryWrapper<RuleDefinition> projectRuleQuery(Long projectId) {
        return new QueryWrapper<RuleDefinition>().select("id", "project_id", "rule_name", "status").lambda()
                .ne(RuleDefinition::getStatus, -1)
                .and(value -> value
                        .eq(RuleDefinition::getProjectId, projectId)
                        .or()
                        .exists("SELECT 1 FROM rule_definition_ref rdr "
                                + "WHERE rdr.definition_id = rule_definition.id "
                                + "AND rdr.project_id = " + projectId));
    }

    /**
     * 读取规则测试用例覆盖情况。供 {@code getWorkbench} 使用。
     *
     * @param result 项目工作台数据对象
     * @param rules 规则
     */
    private void loadScenarioCoverage(ProjectWorkbenchDTO result, List<RuleDefinition> rules) {
        List<Long> ids = rules.stream()
                .map(RuleDefinition::getId)
                .toList();
        List<RuleApiDocScenarioMapper.EnabledCount> counts = ids.isEmpty() ? List.of()
                : read(result, Section.TEST, () -> scenarioMapper.countEnabledByDefinition(ids));
        if (counts == null) return;
        var coveredIds = counts.stream().map(RuleApiDocScenarioMapper.EnabledCount::definitionId)
                .collect(Collectors.toSet());
        var metrics = result.getMetrics();
        metrics.setTestScenarioCount(counts.stream().mapToLong(RuleApiDocScenarioMapper.EnabledCount::caseCount).sum());
        metrics.setTestCoveredRuleCount((long) coveredIds.size());
        metrics.setFirstUncoveredRuleId(ids.stream().filter(id -> !coveredIds.contains(id)).min(Long::compareTo).orElse(null));
    }

    /**
     * 检查项目规则测试用例的配置情况。供 {@code buildChecks} 使用。
     *
     * @param metrics 指标
     * @return 检查条目
     */
    private ProjectWorkbenchDTO.CheckItem testCaseCheck(ProjectWorkbenchDTO.Metrics metrics) {
        String title = "准备测试场景";
        Long total = metrics.getRuleCount();
        Long covered = metrics.getTestCoveredRuleCount();
        if (total == null || covered == null) return unavailable("TEST", title);
        if (total == 0) {
            return check("TEST", title, "BLOCKED", "创建规则后即可保存固定用例。", "CREATE_RULE", "先创建规则");
        }
        String summary = "共 " + total + " 条规则，其中 " + covered + " 条已有启用的固定用例。";
        if (covered < total) {
            return check("TEST", title, "ACTION_REQUIRED", summary + "还需为 " + (total - covered) + " 条规则补充用例。",
                    "CONFIGURE_TEST_CASES", "查看待补规则");
        }
        return check("TEST", title, "READY", summary + "请在规则测试中验证预期结果。", "TEST_RULES", "执行测试");
    }

    /**
     * 组装项目概况。供 {@code getWorkbench} 使用。
     *
     * @param project 业务项目配置
     * @return 项目汇总
     */
    private ProjectWorkbenchDTO.ProjectSummary toSummary(RuleProject project) {
        ProjectWorkbenchDTO.ProjectSummary summary =
                new ProjectWorkbenchDTO.ProjectSummary();
        summary.setId(project.getId());
        summary.setProjectCode(project.getProjectCode());
        summary.setProjectName(project.getProjectName());
        summary.setDescription(project.getDescription());
        summary.setStatus(project.getStatus());
        return summary;
    }

    /**
     * 将执行日志转换成近期执行记录。供 {@code getWorkbench} 使用。
     *
     * @param latest 最新
     * @return 最近执行，无可用值时返回 null
     */
    private ProjectWorkbenchDTO.RecentExecution toRecentExecution(
            RuleExecutionLog latest) {
        if (latest == null) return null;
        ProjectWorkbenchDTO.RecentExecution value =
                new ProjectWorkbenchDTO.RecentExecution();
        value.setTraceId(latest.getTraceId());
        value.setRuleCode(latest.getRuleCode());
        value.setRuleVersion(latest.getRuleVersion());
        value.setSuccess(latest.getSuccess());
        value.setExecuteTimeMs(latest.getExecuteTimeMs());
        value.setSource(latest.getSource());
        value.setCreateTime(latest.getCreateTime());
        return value;
    }

    /** 项目工作台使用的分段枚举。 */
    private enum Section {
        FIELD("业务字段", "variable:view"),
        EXTERNAL("外数数据源", "datasource:view"),
        DATABASE("数据库数据源", "database:view"),
        SFTP("SFTP 数据源", "sftp:view"),
        MODEL("模型", "model:view"),
        RULE("项目规则", "rule:view"),
        TEST("测试场景", "rule:view"),
        APPROVAL("待审批事项", "approval:view"),
        RUN_COUNT("最近执行次数", "log:view"),
        RUN_SUCCESS("最近成功次数", "log:view"),
        RECENT("最近一次执行", "log:view");

        final String label;
        final String permission;
        /**
         * 构造分段，供项目工作台使用。
         *
         * @param label 对外展示的标签
         * @param permission 需要核对的权限码
         */
        Section(String label, String permission) {
            this.label = label;
            this.permission = permission;
        }
    }

    /**
     * 按权限读取指定工作台数据。供 {@code readSources} 使用。
     *
     * @param <T> 调用方约定的返回值类型
     * @param result 项目工作台数据对象
     * @param section 分段
     * @param query 在需要时提供值的回调
     * @return 回调或转换方法产生的值，无可用值时返回 null
     */
    private <T> T read(ProjectWorkbenchDTO result, Section section, Supplier<T> query) {
        var states = result.getSectionStates();
        if (!canView(result.getProject().getId(), section.permission)) {
            states.put(section.name(), "RESTRICTED");
            return null;
        }
        try {
            T value = query.get();
            states.put(section.name(), value == null ? "EMPTY" : "READY");
            return value;
        } catch (RuntimeException error) {
            log.warn("Project workbench metric failed: {}", section.label, error);
            result.getWarnings().add(section.label + "暂时无法读取");
            states.put(section.name(), "UNAVAILABLE");
            return null;
        }
    }

    /**
     * 汇总当前允许展示的数据来源。供 {@code getWorkbench} 使用。
     *
     * @param <T> 调用方约定的返回值类型
     * @param result 项目工作台数据对象
     * @param section 分段
     * @param mapper 数据访问或对象转换组件
     * @param total 总计
     * @param enabled 是否启用
     */
    private <T> void readSources(ProjectWorkbenchDTO result, Section section, BaseMapper<T> mapper,
                                 LongConsumer total, LongConsumer enabled) {
        read(result, section, () -> {
            var counts = mapper.selectMaps(new QueryWrapper<T>()
                    .select("COUNT(*) AS total", "COUNT(CASE WHEN status = 1 THEN 1 END) AS enabled")
                    .eq("scope", "PROJECT").eq("project_id", result.getProject().getId()).ne("status", -1)).get(0);
            long all = ((Number) counts.get("total")).longValue();
            long active = ((Number) counts.get("enabled")).longValue();
            total.accept(all);
            enabled.accept(active);
            return counts;
        });
    }

    /**
     * 汇总同类统计项。供 {@code getWorkbench} 使用。
     *
     * @param left 左侧待比较值
     * @param right 右侧待比较值
     * @return 同类统计项，无可用值时返回 null
     */
    private Long sum(Long left, Long right) {
        if (left == null || right == null) return null;
        return left + right;
    }

    /**
     * 按执行次数和成功次数计算成功率。供 {@code getWorkbench} 使用。
     *
     * @param total 总计
     * @param success 本次处理是否成功
     * @return 成功次数占本次统计总量的比例
     */
    private Double successRate(Long total, Long success) {
        if (total == null || success == null || total == 0) return null;
        return Math.round(success * 1000.0 / total) / 10.0;
    }

    /**
     * 构造当前数据不可用时的展示信息。供 {@code runCheck} 使用。
     *
     * @param code 业务编码
     * @param title 展示标题
     * @return 检查条目
     */
    private ProjectWorkbenchDTO.CheckItem unavailable(
            String code, String title) {
        return check(code, title, "UNAVAILABLE",
                "该项状态暂时无法读取，请稍后重试。",
                "REFRESH_WORKBENCH", "重新加载");
    }

    /**
     * 创建带状态及操作建议的检查项。供 {@code runCheck} 使用。
     *
     * @param code 业务编码
     * @param title 展示标题
     * @param status 状态值
     * @param reason 本次处理的原因
     * @param actionCode 动作编码
     * @param actionLabel 动作标签
     * @return 检查条目
     */
    private ProjectWorkbenchDTO.CheckItem check(
            String code, String title, String status, String reason,
            String actionCode, String actionLabel) {
        return new ProjectWorkbenchDTO.CheckItem(
                code, title, status, reason, actionCode, actionLabel);
    }
}
