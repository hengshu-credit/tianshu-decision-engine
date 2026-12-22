package com.hengshucredit.rule.server.service;


import com.alibaba.fastjson.JSON;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.auth.ProjectAuthContext;
import com.hengshucredit.rule.server.openapi.OpenApiContractCodec;
import com.alibaba.fastjson.JSONObject;
import com.hengshucredit.rule.core.compiler.ConditionCompiler;
import com.hengshucredit.rule.core.compiler.VarContext;
import com.hengshucredit.rule.core.engine.RuntimeContextBridge;
import com.hengshucredit.rule.model.entity.RuleFunction;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hengshucredit.rule.core.engine.QLExpressEngine;
import com.hengshucredit.rule.core.function.BuiltinFunctionInvoker;
import com.hengshucredit.rule.core.trace.TraceIdGenerator;
import com.hengshucredit.rule.model.dto.RuleExperimentExecuteRequest;
import com.hengshucredit.rule.model.dto.RuleExperimentExecuteResult;
import com.hengshucredit.rule.model.dto.RuleExperimentGroupResult;
import com.hengshucredit.rule.model.dto.RuleResult;
import com.hengshucredit.rule.model.dto.RuleTestSchema;
import com.hengshucredit.rule.server.ruletest.OfflineTestExecutor;
import com.hengshucredit.rule.server.ruletest.ProductionTestRecovery;
import com.hengshucredit.rule.server.ruletest.TestRunQueues;
import com.hengshucredit.rule.model.entity.RuleExperiment;
import com.hengshucredit.rule.model.entity.RuleExperimentExecutionLog;
import com.hengshucredit.rule.model.entity.RuleExperimentGroup;
import com.hengshucredit.rule.model.entity.RuleDefinition;
import com.hengshucredit.rule.model.entity.RuleDefinitionContent;
import com.hengshucredit.rule.model.entity.RuleDefinitionInputField;
import com.hengshucredit.rule.model.entity.RuleDefinitionOutputField;
import com.hengshucredit.rule.model.entity.RuleExperimentVersion;
import com.hengshucredit.rule.model.entity.RulePublished;
import com.hengshucredit.rule.model.entity.RuleProject;
import com.hengshucredit.rule.server.mapper.RuleExperimentExecutionLogMapper;
import com.hengshucredit.rule.server.mapper.RuleExperimentGroupMapper;
import com.hengshucredit.rule.server.mapper.RuleExperimentMapper;
import com.hengshucredit.rule.server.mapper.RuleExperimentVersionMapper;
import com.hengshucredit.rule.server.mapper.RulePublishedMapper;
import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import jakarta.annotation.Resource;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** 管理实验配置和分组路由，按调用者可访问的项目执行组内规则并记录分流结果。 */
@Service
public class RuleExperimentService extends ServiceImpl<RuleExperimentMapper, RuleExperiment> {
    private static final Logger log = LoggerFactory.getLogger(RuleExperimentService.class);
    private static final int TEST_QUEUE_WORKERS = 4;
    private static final int TEST_QUEUE_CAPACITY = 256;

    private final ThreadPoolExecutor testExecutor = new ThreadPoolExecutor(
            TEST_QUEUE_WORKERS, TEST_QUEUE_WORKERS, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(TEST_QUEUE_CAPACITY),
            runnable -> {
                Thread thread = new Thread(runnable, "rule-experiment-test");
                thread.setDaemon(true);
                return thread;
            }, new ThreadPoolExecutor.AbortPolicy());
    @Resource private RuleIdempotencyService idempotencyService;
    @Resource private RuleExperimentExecutionStateService experimentStates;
    @Resource private com.hengshucredit.rule.server.billing.BillingExecution billingExecution;
    @Resource private com.hengshucredit.rule.server.security.ConsoleProjectAccess consoleProjects;
    @Resource private RuleCompileService compileService;
    @Resource private FunctionRegistrar functionRegistrar;
    @Resource private RuleVersionBindingService versionBindings;
    @Resource private com.hengshucredit.rule.server.artifact.PublishedRuleFieldSnapshotResolver publishedFields;
    @Resource private ResourceVersionService resourceVersions;

    /** 路由条件失败且无法采用备用分组时，通知实验入口暂停当前订单。 */
    private static final class RoutingFailure extends IllegalStateException {
        /**
         * 保存需要修正分流配置的失败说明。
         *
         * @param message 本次路由或测试失败的说明
         */
        RoutingFailure(String message) { super(message); }
    }

    private static final String ROUTING_RATIO = "RATIO";
    private static final String ROUTING_CONDITION = "CONDITION";
    private static final String GROUP_CHAMPION = "CHAMPION";
    private static final String GROUP_CHALLENGER = "CHALLENGER";
    private static final String GROUP_TEST = "TEST";
    private static final BigDecimal ONE_HUNDRED = new BigDecimal("100");

    /** 服务停止时关闭测试组并发执行器，释放后台工作线程。 */
    @PreDestroy
    public void shutdownTestExecutor() {
        testExecutor.shutdown();
    }

    @Resource
    private RuleExperimentGroupMapper groupMapper;

    @Resource
    private RuleExperimentExecutionLogMapper executionLogMapper;

    @Resource
    private RuleExperimentVersionMapper experimentVersionMapper;

    @Resource
    private RulePublishedMapper publishedMapper;

    @Resource
    private RuleExecuteService executeService;

    @Resource
    private QLExpressEngine qlExpressEngine;

    @Resource
    private RuleDefinitionService definitionService;

    @Resource
    private ExecutionParameterBinder executionParameterBinder;

    @Resource
    private RuleFieldAnalyzer ruleFieldAnalyzer;

    @Resource
    private EngineFieldValidationService fieldValidationService;

    @Resource
    private VariableSourceResolver variableSourceResolver;
    @Resource
    private com.hengshucredit.rule.server.derived.DerivedVariableService derivedVariableService;

    @Resource
    private RuleFunctionService ruleFunctionService;

    @Resource
    private RuleVariableService variableService;

    @Resource
    private RuleTraceRegistryService traceRegistryService;

    @Resource
    private RuleProjectService projectService;

    @Resource
    private ProjectFilterService projectFilterService;

    /**
     * 组合项目、状态和关键字查找实验，补齐当前页分组信息。
     *
     * @param pageNum 页码，从 1 开始
     * @param pageSize 每页记录条数
     * @param projectId 当前业务所属项目主键
     * @param projectCode 项目编码
     * @param projectName 项目名称筛选值
     * @param status 当前操作关注的状态
     * @param keyword 按名称或编码筛选的关键词
     * @return 可见的实验及其组配置页
     */
    public IPage<RuleExperiment> pageExperiments(int pageNum, int pageSize, Long projectId,
                                                 String projectCode, String projectName,
                                                 Integer status, String keyword) {
        ProjectFilterService.ProjectMatches projectMatches = projectFilterService.resolve(projectCode, projectName);
        if (projectMatches.isActive() && projectMatches.isEmpty()) {
            return new Page<>(pageNum, pageSize);
        }
        LambdaQueryWrapper<RuleExperiment> wrapper = new LambdaQueryWrapper<>();
        wrapper.ne(RuleExperiment::getStatus, -1);
        if (projectId != null) {
            wrapper.eq(RuleExperiment::getProjectId, projectId);
        }
        if (projectMatches.isActive()) {
            wrapper.in(RuleExperiment::getProjectId, projectMatches.getProjectIds());
        }
        if (status != null) {
            wrapper.eq(RuleExperiment::getStatus, status);
        }
        if (hasText(keyword)) {
            wrapper.and(w -> w.like(RuleExperiment::getExperimentCode, keyword)
                    .or()
                    .like(RuleExperiment::getExperimentName, keyword));
        }
        wrapper.orderByDesc(RuleExperiment::getCreateTime);
        IPage<RuleExperiment> page = page(new Page<>(pageNum, pageSize), wrapper);
        fillGroups(page.getRecords());
        return page;
    }

    /**
     * 按主键加载实验和对应分组。
     *
     * @param id 实验主键
     * @return 带分组列表的实验，不存在时为空
     */
    public RuleExperiment getDetail(Long id) {
        RuleExperiment experiment = getById(id);
        if (experiment != null) {
            experiment.setGroups(listGroups(id));
        }
        return experiment;
    }

    /**
     * 查询指定实验参与路由和组内执行的规则。
     *
     * @param experimentId 分流实验主键
     * @return 去重后的规则定义主键清单
     */
    public List<Long> listReferencedDefinitionIds(Long experimentId) {
        RuleExperiment experiment = getDetail(experimentId);
        return listReferencedDefinitionIds(experiment);
    }

    /**
     * 从给定实验的路由及分组配置提取真实规则引用。
     *
     * @param experiment 分流实验配置
     * @return 可供依赖分析的规则定义主键
     */
    private List<Long> listReferencedDefinitionIds(RuleExperiment experiment) {
        if (experiment == null) return Collections.emptyList();
        Set<String> ruleCodes = new LinkedHashSet<>();
        Set<Long> definitionIds = new LinkedHashSet<>();
        if (hasText(experiment.getConditionRuleCode())) ruleCodes.add(experiment.getConditionRuleCode());
        for (RuleExperimentGroup group : experiment.getGroups() == null ? Collections.<RuleExperimentGroup>emptyList() : experiment.getGroups()) {
            if (group.getRuleId() != null) {
                definitionIds.add(group.getRuleId());
            } else if (hasText(group.getRuleCode())) {
                ruleCodes.add(group.getRuleCode());
            }
        }
        for (String ruleCode : ruleCodes) {
            LambdaQueryWrapper<RulePublished> wrapper = new LambdaQueryWrapper<RulePublished>()
                    .eq(RulePublished::getRuleCode, ruleCode)
                    .eq(RulePublished::getStatus, 1)
                    .orderByDesc(RulePublished::getVersion);
            if (hasText(experiment.getProjectCode())) {
                wrapper.eq(RulePublished::getProjectCode, experiment.getProjectCode());
            }
            List<RulePublished> publishedRules = publishedMapper.selectList(wrapper);
            if (publishedRules != null && !publishedRules.isEmpty() && publishedRules.get(0).getDefinitionId() != null) {
                definitionIds.add(publishedRules.get(0).getDefinitionId());
            }
        }
        return new ArrayList<>(definitionIds);
    }

    /**
     * 为实验试算读取当前定义并分析相关规则字段。
     *
     * @param experimentId 分流实验主键
     * @return 合并后的输入输出字段及引用诊断
     */
    public RuleFieldAnalyzer.ResolvedFields resolveTestFields(Long experimentId) {
        RuleExperiment experiment = getDetail(experimentId);
        if (experiment == null) {
            throw new IllegalArgumentException("分流实验不存在: " + experimentId);
        }
        return resolveTestFields(experiment, listReferencedDefinitionIds(experimentId));
    }

    /**
     * 按实验已选分组解析测试所需的规则字段。
     *
     * @param experiment 分流实验配置
     * @return 当前配置的测试字段结构
     */
    public RuleFieldAnalyzer.ResolvedFields resolveTestFields(RuleExperiment experiment) {
        return resolveTestFields(experiment, listReferencedDefinitionIds(experiment));
    }

    /**
     * 汇集引用规则的输入输出并结合分流所需字段去重。
     *
     * @param experiment 分流实验配置
     * @param definitionIds 需要纳入分析的规则定义主键
     * @return 可生成试算输入的字段集合和校验信息
     */
    private RuleFieldAnalyzer.ResolvedFields resolveTestFields(RuleExperiment experiment, List<Long> definitionIds) {
        List<RuleDefinitionInputField> inputs = new ArrayList<>();
        List<RuleDefinitionOutputField> outputs = new ArrayList<>();
        if (publishedFields != null) {
            Set<String> identities = new LinkedHashSet<>();
            for (RuleExperimentGroup group : experiment.getGroups() == null ? Collections.<RuleExperimentGroup>emptyList() : experiment.getGroups()) {
                if (!Integer.valueOf(1).equals(group.getStatus())) continue;
                RulePublished published = findPublishedRule(experiment, group);
                if (!identities.add(published.getDefinitionId() + ":" + published.getRevisionId())) continue;
                var fields = publishedFields.resolve(published);
                if (fields.getDiagnostics().stream().anyMatch(issue -> "ERROR".equals(issue.getSeverity()))) throw new IllegalArgumentException("实验组规则版本字段快照不可用");
                inputs.addAll(fields.getInputFields()); outputs.addAll(fields.getOutputFields());
            }
            if (hasText(experiment.getConditionRuleCode())) {
                var fields = publishedFields.resolve(findPublishedRule(experiment, experiment.getConditionRuleCode()));
                if (fields.getDiagnostics().stream().anyMatch(issue -> "ERROR".equals(issue.getSeverity()))) throw new IllegalArgumentException("分流条件规则字段快照不可用");
                inputs.addAll(fields.getInputFields()); outputs.addAll(fields.getOutputFields());
            }
        } else for (Long definitionId : definitionIds) {
            RuleDefinition definition = definitionService.getById(definitionId);
            RuleDefinitionContent content = definitionService.getContent(definitionId);
            List<RuleDefinitionInputField> ruleInputs;
            List<RuleDefinitionOutputField> ruleOutputs;
            if (definition != null && content != null && hasText(content.getModelJson())) {
                RuleFieldAnalyzer.ResolvedFields ruleFields = ruleFieldAnalyzer.resolveFields(
                        definitionId, content.getModelJson(), definition.getModelType(), definition.getProjectId());
                ruleInputs = ruleFields.getInputFields();
                ruleOutputs = ruleFields.getOutputFields();
            } else {
                ruleInputs = definitionService.listInputFields(definitionId);
                ruleOutputs = definitionService.listOutputFields(definitionId);
            }
            if (ruleInputs != null) inputs.addAll(ruleInputs);
            if (ruleOutputs != null) outputs.addAll(ruleOutputs);
        }
        List<Map<String, Object>> nodes = new ArrayList<>();
        for (RuleExperimentGroup group : experiment.getGroups() == null ? Collections.<RuleExperimentGroup>emptyList() : experiment.getGroups()) {
            Map<String, Object> node = routeConditionNode(group);
            if (!node.isEmpty()) nodes.add(node);
        }
        if (!nodes.isEmpty()) {
            Map<String, Object> conditionModel = new LinkedHashMap<>();
            conditionModel.put("nodes", nodes);
            RuleFieldAnalyzer.ResolvedFields conditionFields = ruleFieldAnalyzer.resolveFields(
                    null, JSON.toJSONString(conditionModel), "FLOW", experiment.getProjectId());
            inputs.addAll(conditionFields.getInputFields());
        }
        if (hasText(experiment.getRequestKeyPath())) {
            for (JSONObject operand : OperandValueResolver.collectReferences(validatedRequestKey(experiment))) {
                String path = firstNonBlank(operand.getString("code"), operand.getString("value"));
                if (!hasText(path)) continue;
                RuleDefinitionInputField requestKey = new RuleDefinitionInputField();
                requestKey.setVarId(operand.getLong("refId"));
                requestKey.setFieldName(path);
                requestKey.setScriptName(path);
                requestKey.setFieldLabel(firstNonBlank(operand.getString("label"), path));
                requestKey.setFieldType(firstNonBlank(operand.getString("valueType"), "STRING"));
                requestKey.setRefType(firstNonBlank(operand.getString("refType"), "VARIABLE"));
                requestKey.setStatus(1);
                inputs.add(requestKey);
            }
        }
        return new RuleFieldAnalyzer.ResolvedFields(
                deduplicateInputs(inputs), deduplicateOutputs(outputs));
    }

    /**
     * 读取固定实验版本的快照，再以其中的实验配置分析字段。
     *
     * @param id 实验主键
     * @param versionId 指定版本的记录主键
     * @return 该历史版本的测试字段结构
     */
    public RuleFieldAnalyzer.ResolvedFields resolveVersionTestFields(Long id, Long versionId) {
        if (versionId == null) throw new IllegalArgumentException("请选择实验版本");
        var version = resourceVersions.configurationVersion("EXPERIMENT", id, versionId);
        return resolveTestFields(JSON.parseObject(version.getSnapshotJson(), RuleExperiment.class));
    }

    /**
     * 按项目、实验、追踪号和执行阶段查找分组日志。
     *
     * @param pageNum 页码，从 1 开始
     * @param pageSize 每页记录条数
     * @param experimentId 分流实验主键
     * @param experimentCode 分流实验编码
     * @param requestKey 分流或幂等使用的请求键
     * @param traceId 本次调用的追踪号
     * @param stage 本次分组所属的生产或测试阶段
     * @param groupCode 要筛选的实验组编码
     * @param success 本次调用是否成功
     * @param projectId 当前业务所属项目主键
     * @return 符合范围的分组执行记录页
     */
    public IPage<RuleExperimentExecutionLog> pageExecutionLogs(int pageNum, int pageSize, Long experimentId,
                                                               String experimentCode, String requestKey,
                                                               String traceId, String stage, String groupCode,
                                                               Integer success, Long projectId) {
        LambdaQueryWrapper<RuleExperimentExecutionLog> wrapper = new LambdaQueryWrapper<>();
        if (projectId != null) {
            wrapper.apply("experiment_id IN (SELECT id FROM rule_experiment WHERE project_id = {0})", projectId);
        }
        if (experimentId != null) {
            wrapper.eq(RuleExperimentExecutionLog::getExperimentId, experimentId);
        }
        if (hasText(experimentCode)) {
            wrapper.eq(RuleExperimentExecutionLog::getExperimentCode, experimentCode);
        }
        if (hasText(requestKey)) {
            wrapper.like(RuleExperimentExecutionLog::getRequestKey, requestKey);
        }
        if (hasText(traceId)) {
            wrapper.and(w -> w.eq(RuleExperimentExecutionLog::getExperimentTraceId, traceId)
                    .or().eq(RuleExperimentExecutionLog::getRootTraceId, traceId)
                    .or().eq(RuleExperimentExecutionLog::getChildTraceId, traceId));
        }
        if (hasText(stage)) {
            wrapper.eq(RuleExperimentExecutionLog::getStage, stage);
        }
        if (hasText(groupCode)) {
            wrapper.like(RuleExperimentExecutionLog::getGroupCode, groupCode);
        }
        if (success != null) {
            wrapper.eq(RuleExperimentExecutionLog::getSuccess, success);
        }
        wrapper.orderByDesc(RuleExperimentExecutionLog::getCreateTime);
        return executionLogMapper.selectPage(new Page<>(pageNum, pageSize), wrapper);
    }

    /**
     * 规范化并校验实验及分组，在同一保存流程中同步组内规则引用。
     *
     * @param experiment 分流实验配置
     * @return 持久化后的实验详情
     */
    @Transactional
    public RuleExperiment saveExperiment(RuleExperiment experiment) {
        normalizeExperiment(experiment);
        if (fieldValidationService != null) {
            experiment.setInputValidationConfig(fieldValidationService
                    .normalizeExperimentConfiguration(experiment.getProjectId(),
                            experiment.getInputValidationConfig()));
        }
        if (experiment.getGroups() != null) {
            for (RuleExperimentGroup group : experiment.getGroups()) {
                normalizeGroup(group);
                syncGroupRuleReference(experiment, group);
            }
        }
        validateExperiment(experiment);
        if (experiment.getId() == null) {
            save(experiment);
        } else {
            updateById(experiment);
            groupMapper.delete(new LambdaQueryWrapper<RuleExperimentGroup>()
                    .eq(RuleExperimentGroup::getExperimentId, experiment.getId()));
        }
        if (experiment.getGroups() != null) {
            for (RuleExperimentGroup group : experiment.getGroups()) {
                group.setExperimentId(experiment.getId());
                groupMapper.insert(group);
            }
        }
        saveVersionSnapshot(experiment.getId(), "save");
        return getDetail(experiment.getId());
    }

    /**
     * 删除指定实验并处理所属的分组配置。
     *
     * @param id 实验主键
     */
    @Transactional
    public void deleteExperiment(Long id) {
        groupMapper.delete(new LambdaQueryWrapper<RuleExperimentGroup>()
                .eq(RuleExperimentGroup::getExperimentId, id));
        removeById(id);
    }

    /**
     * 从管理端按实验编码发起试跑，未指定已有追踪号。
     *
     * @param experimentCode 分流实验编码
     * @param request 本次分流参数、请求键和可选版本
     * @return 生产组与测试组的执行结果
     */
    public RuleExperimentExecuteResult execute(String experimentCode, RuleExperimentExecuteRequest request) {
        return execute(experimentCode, request, null);
    }

    /**
     * 为管理执行传递指定实验追踪号，后续按非业务运行路径处理。
     *
     * @param experimentCode 分流实验编码
     * @param request 本次分流参数、请求键和可选版本
     * @param forcedExperimentTraceId 恢复或重放时复用的实验追踪号
     * @return 各组路由和试算结果
     */
    public RuleExperimentExecuteResult execute(String experimentCode, RuleExperimentExecuteRequest request,
                                                String forcedExperimentTraceId) {
        return execute(experimentCode, request, forcedExperimentTraceId, false);
    }

    /**
     * 查找已启用实验后进入统一路由逻辑。
     *
     * @param experimentCode 分流实验编码
     * @param request 本次分流参数、请求键和可选版本
     * @param forcedExperimentTraceId 恢复或重放时复用的实验追踪号
     * @param runtimeRequest 是否来自业务运行入口
     * @return 本次实验订单或试算的结果
     */
    private RuleExperimentExecuteResult execute(String experimentCode, RuleExperimentExecuteRequest request,
                                                String forcedExperimentTraceId, boolean runtimeRequest) {
        return execute(findEnabledExperiment(experimentCode), experimentCode, request, forcedExperimentTraceId, runtimeRequest);
    }

    /** 测试结构与实际路由复用相同的独立条件规则及项目校验，内联条件优先。 */
    public RulePublished testConditionRule(RuleExperiment experiment) {
        if (!ROUTING_CONDITION.equals(experiment.getRoutingMode())
                || hasInlineConditionGroups(productionGroups(experiment.getGroups()))
                || !hasText(experiment.getConditionRuleCode())) return null;
        return findPublishedRule(experiment, experiment.getConditionRuleCode());
    }

    /**
     * 选择当前或指定版本，核对配置并解析路由依赖，先执行生产组再处理测试组，暂停时保留追踪信息。
     *
     * @param experiment 分流实验配置
     * @param experimentCode 分流实验编码
     * @param request 本次分流参数、请求键和可选版本
     * @param forcedExperimentTraceId 恢复或重放时复用的实验追踪号
     * @param runtimeRequest 是否来自业务运行入口
     * @return 含生产结果、测试组明细、标签及等待信息的实验结果
     */
    private RuleExperimentExecuteResult execute(RuleExperiment experiment, String experimentCode, RuleExperimentExecuteRequest request,
                                                String forcedExperimentTraceId, boolean runtimeRequest) {
        return execute(experiment, experimentCode, request, forcedExperimentTraceId, runtimeRequest, null);
    }

    /** 以同一次解析出的快照进行版本核对和分组执行，排队或批次中途换版不能沿用旧授权。 */
    private record TestBindings(Map<RuleExperimentGroup,RulePublished> groups, RulePublished condition) {
        RulePublished require(RuleExperimentGroup group) {
            var published = groups.get(group);
            if (published == null) throw new IllegalStateException("实验组绑定已变化，请重新提交测试");
            return published;
        }
    }

    private TestBindings verifyBindings(RuleExperiment experiment, String expected) {
        var groups = experiment.getGroups();
        var resolved = new java.util.IdentityHashMap<RuleExperimentGroup,RulePublished>();
        StringBuilder fingerprint = new StringBuilder(configDigest(experiment,groups));
        for (var group : groups) {
            if (!isActive(group)) continue;
            if (group.getRuleId()==null) throw new IllegalArgumentException("实验组缺少稳定的规则标识，请重新绑定");
            var published = findPublishedRule(experiment,group);
            fingerprint.append(':').append(published.getArtifactDigest());
            resolved.put(group,published);
        }
        var condition = testConditionRule(experiment);
        if (condition != null) fingerprint.append(':').append(condition.getArtifactDigest());
        if (!sha256(fingerprint.toString()).equals(expected)) {
            throw new IllegalStateException("实验或组规则版本已变更，请重新提交测试");
        }
        return new TestBindings(resolved,condition);
    }

    /** 生产测试经一次性审批后按 ID 进入正常实验链，时间和追踪号由引擎分配。 */
    public RuleExperimentExecuteResult executeApprovedTest(Long id, Long versionId, Map<String,Object> params, String expected) {
        RuleExperiment experiment = getDetail(id);
        if (experiment == null || !Integer.valueOf(1).equals(experiment.getStatus())) {
            throw new IllegalArgumentException("分流实验不存在或未启用");
        }
        var request = new RuleExperimentExecuteRequest();
        request.setParams(params);
        request.setVersionMode(versionId == null ? "LATEST" : "FIXED");
        request.setVersionId(versionId);
        var recovery = ProductionTestRecovery.current();
        request.setRequestTime(recovery==null ? LocalDateTime.now() : recovery.time());
        request.setClientAppName("CONSOLE_TEST");
        return execute(experiment,experiment.getExperimentCode(),request,
                recovery==null ? null : recovery.traceId(),false,expected);
    }

    /** 离线仅复用分组定义和判断顺序，绝不进入正式分流取值、实验日志或测试组派发。 */
    public record OfflineChoice(RulePublished rule, RuleExperimentGroup group) {}

    public RuleExperiment offlineConfiguration(Long id, Long versionId) {
        RuleExperiment experiment = getDetail(id);
        if (experiment == null) throw new IllegalArgumentException("分流实验不存在");
        if (versionId != null) {
            var version = resourceVersions.configurationVersion("EXPERIMENT",id,versionId);
            RuleExperiment selected = JSON.parseObject(version.getSnapshotJson(),RuleExperiment.class);
            if (!java.util.Objects.equals(selected.getProjectId(),experiment.getProjectId())) {
                throw new IllegalArgumentException("分流快照不属于当前项目");
            }
            experiment = selected;
        }
        return experiment;
    }

    /** 已发布版本和未保存配置使用同一套路由判定，字段加载后再次核对组规则制品。 */
    public OfflineChoice selectOfflineRule(RuleExperiment experiment, Map<String,Object> row, RuleTestSchema schema,
            OfflineTestExecutor offline, java.util.function.Function<RulePublished, Object> evaluateRule) {
        var bindings = verifyBindings(experiment, schema.getExecutionIdentity().getModelDigest());
        var groups = productionGroups(experiment.getGroups());
        RuleExperimentGroup chosen = null;
        if (ROUTING_RATIO.equals(experiment.getRoutingMode())) {
            Object original = row.get("__route_random");
            if (original == null) return null;
            chosen = chooseRatioGroup(groups, new BigDecimal(original.toString()));
        } else if (hasInlineConditionGroups(groups)) {
            RouteConditions conditions = prepareRouteConditions(experiment,groups);
            RuleExperimentGroup fallback = null;
            for (var group : groups) {
                if (isFallbackGroup(group)) {
                    if (fallback == null) fallback = group;
                    continue;
                }
                String expression = conditions.expressions().getOrDefault(group,group.getConditionExpression());
                Object matched = !hasText(expression) ? Boolean.TRUE
                        : offline.evaluateCondition(experiment.getProjectId(),expression,row,schema);
                com.hengshucredit.rule.server.ruletest.TestRunBindings.routeCondition(
                        group.getId(),group.getGroupName(),matched);
                if (Boolean.TRUE.equals(matched)) {
                    chosen = group;
                    break;
                }
            }
            if (chosen == null) chosen = fallback;
        } else if (hasText(experiment.getConditionRuleCode())) {
            var route = bindings.condition();
            Object result = evaluateRule.apply(route);
            if (result != null) chosen = findGroupByRouteValue(groups,extractRouteGroupCode(result));
        }
        return chosen == null ? null : new OfflineChoice(bindings.require(chosen),chosen);
    }

    private RuleExperimentExecuteResult execute(RuleExperiment experiment, String experimentCode, RuleExperimentExecuteRequest request,
                                                String forcedExperimentTraceId, boolean runtimeRequest, String approvedDigest) {
        long start = System.currentTimeMillis();
        if (experiment == null) throw new IllegalArgumentException("分流实验不存在或未启用: " + experimentCode);
        if (!runtimeRequest && consoleProjects != null) {
            consoleProjects.requirePermission("experiment:view", experiment.getProjectId());
            consoleProjects.requirePermission("experiment:edit", experiment.getProjectId());
        }
        List<RuleExperimentGroup> groups = listGroups(experiment.getId());
        com.hengshucredit.rule.model.entity.GovernedResourceVersion selectedVersion = null;
        if (request != null && request.getVersionMode() != null && !Set.of("LATEST", "FIXED").contains(request.getVersionMode()))
            throw new IllegalArgumentException("实验版本方式必须为 LATEST 或 FIXED");
        if (request != null && "FIXED".equals(request.getVersionMode())) {
            if (request.getVersionId() == null) throw new IllegalArgumentException("请选择实验版本");
            selectedVersion = resourceVersions.configurationVersion("EXPERIMENT", experiment.getId(), request.getVersionId());
            RuleExperiment selected = JSON.parseObject(selectedVersion.getSnapshotJson(), RuleExperiment.class);
            if (!java.util.Objects.equals(experiment.getProjectId(), selected.getProjectId()))
                throw new IllegalArgumentException("实验历史版本不属于当前项目");
            experiment = selected;
            groups = selected.getGroups() == null ? List.of() : selected.getGroups();
        }
        experiment.setGroups(groups);
        TestBindings bindings = approvedDigest == null ? null : verifyBindings(experiment,approvedDigest);
        validateRuntimeGroups(experiment, groups);
        validateGlobalRules(experiment, groups);
        String configDigest = configDigest(experiment, groups);
        if (runtimeRequest && experimentStates != null) experimentStates.verifyConfig(configDigest);
        String experimentTraceId = hasText(forcedExperimentTraceId)
                ? forcedExperimentTraceId : allocateExperimentTrace(experiment);

        Map<String, Object> params = request == null || request.getParams() == null
                ? Collections.emptyMap()
                : request.getParams();
        List<RuleDefinitionInputField> experimentInputs = resolveTestFields(experiment).getInputFields();
        params = executionParameterBinder.bindRuleInputsPreservingMissing(experimentInputs, params);
        if (fieldValidationService != null) {
            fieldValidationService.validateExperimentInputs(
                    experiment.getProjectId(), experiment.getInputValidationConfig(),
                    experimentInputs, params);
        }
        var recovery = bindings == null ? null : ProductionTestRecovery.current();
        VariableResolutionInvocationCache routeCache = recovery==null ? null : recovery.routingCache();
        if (runtimeRequest && hasText(forcedExperimentTraceId) && experimentStates != null) {
            routeCache = experimentStates.routingCache(experimentTraceId);
        }
        RuleExperimentExecuteResult result = new RuleExperimentExecuteResult();
        result.setExperimentTraceId(experimentTraceId);
        result.setExperimentCode(experiment.getExperimentCode());
        result.setExperimentName(experiment.getExperimentName());
        if (selectedVersion != null) { result.setVersionId(selectedVersion.getId()); result.setVersion(selectedVersion.getDisplayVersion()); }
        String clientAppName = request == null ? null : request.getClientAppName();
        result.setRequestKey(request == null ? null : request.getRequestKey());
        List<Map<String,Object>> routeTrace = routingStart("PRODUCTION", experiment.getRoutingMode());
        RouteChoice productionChoice = null;
        RouteConditions conditions = null;
        var savedRoute = recovery==null ? null : recovery.selection("PRODUCTION",ProductionRoute.class);
        try {
            if (savedRoute != null) {
                productionChoice = savedRoute.choice().restore(groups);
                params = savedRoute.choice().values();
                result.setRequestKey(savedRoute.requestKey());
                recovery.routeFrames().addAll(savedRoute.frames());
            } else {
                try {
                    conditions = prepareRouteConditions(experiment, productionGroups(groups));
                    params = resolveRoutingParams(experiment, productionGroups(groups), new LinkedHashMap<>(params), routeCache);
                } catch (RuntimeException error) {
                    productionChoice = routeOnError(experiment, groups, routeTrace, error);
                }
            }
            var routingOptions = VariableResolveOptions.defaults();
            if (recovery!=null) routingOptions.setInvocationCache(routeCache);
            try (var versions = resourceVersions == null ? null : resourceVersions.bind(experiment.getProjectId(), params, routingOptions)) {
                String requestKey = result.getRequestKey();
                if (productionChoice == null) {
                    try {
                        requestKey = resolveRequestKey(experiment, request, params);
                        result.setRequestKey(requestKey);
                        productionChoice = chooseProductionGroup(experiment, groups, params, requestKey, clientAppName, conditions, routeCache, routeTrace,
                                bindings == null ? null : bindings.condition());
                    } catch (RuntimeException error) {
                        productionChoice = routeOnError(experiment, groups, routeTrace, error);
                    }
                }
                if (recovery!=null && savedRoute==null) {
                    recovery.select("PRODUCTION",new ProductionRoute(
                            SavedChoice.of(productionChoice,params),requestKey,recovery.routeFrames()));
                }
                LocalDateTime requestTime = resolveRequestTime(request, params);
                RuleExperimentGroupResult productionResult = runGroup(experiment, productionChoice.group, copyParams(params),
                        requestKey, requestTime, clientAppName, "PRODUCTION", productionChoice.reason, true,
                        experimentTraceId, configDigest, productionChoice.routeTrace, runtimeRequest, routeCache,
                        experimentStates == null ? null : experimentStates.externalRecoveryMode(),
                        bindings == null ? null : bindings.require(productionChoice.group), bindings != null);
                result.setProductionGroup(productionResult);
                result.getTags().add(productionChoice.group.getGroupCode());

                runTestGroups(experiment, groups, params, requestKey, requestTime, clientAppName, experimentTraceId,
                        configDigest, runtimeRequest, routeCache, result,bindings);
                result.setSuccess(productionResult.isSuccess());
                if (productionResult.waitsForSource()) result.setPlatformCode(com.hengshucredit.rule.model.PlatformCode.RESULT_PENDING.code());
                result.setErrorMessage(productionResult.getErrorMessage());
                result.setExecuteTimeMs(System.currentTimeMillis() - start);
                return result;
            }
        } catch (RoutingFailure failure) {
            result.pauseRouting();
            result.setPlatformCode(com.hengshucredit.rule.model.PlatformCode.RESULT_PENDING.code());
            result.setErrorMessage(failure.getMessage());
            result.setExecuteTimeMs(System.currentTimeMillis() - start);
            return result;
        } catch (com.hengshucredit.rule.core.engine.RuleSuspensionSignal waiting) {
            result.setPlatformCode((ExternalApiWaitingException.requiresReview(waiting) ? com.hengshucredit.rule.model.PlatformCode.EXECUTION_UNKNOWN
                    : com.hengshucredit.rule.model.PlatformCode.RESULT_PENDING).code());
            result.setErrorMessage(waiting.getMessage());
            result.setExecuteTimeMs(System.currentTimeMillis() - start);
            return result;
        }
    }

    /**
     * 按测试路由、互斥和已有执行记录选择并运行对照组，将结果及跳过原因汇入原实验对象。
     *
     * @param experiment 分流实验配置
     * @param groups 本次实验涉及的分组配置
     * @param params 按原始字段名提供的执行参数
     * @param requestKey 分流或幂等使用的请求键
     * @param requestTime 本次分流使用的请求时间
     * @param clientAppName 记录调用来源的应用名
     * @param experimentTraceId 分流实验的根追踪号
     * @param configDigest 当前实验配置的指纹
     * @param runtimeRequest 是否来自业务运行入口
     * @param routeCache 实验各阶段共享的请求内来源缓存
     * @param result 当前执行结果及状态
     */
    private void runTestGroups(RuleExperiment experiment, List<RuleExperimentGroup> groups, Map<String,Object> params,
                               String requestKey, LocalDateTime requestTime, String clientAppName, String experimentTraceId,
                               String configDigest, boolean runtimeRequest, VariableResolutionInvocationCache routeCache,
                               RuleExperimentExecuteResult result, TestBindings bindings) {
        var recovery = bindings == null ? null : ProductionTestRecovery.current();
        var saved = recovery==null ? null : recovery.selection("TEST",TestRoutes.class);
        List<RouteChoice> testChoices;
        if (saved==null) {
            testChoices = chooseTestGroups(experiment, groups, params, requestKey, routeCache, result.getTestGroups());
            if (recovery!=null) recovery.select("TEST",new TestRoutes(testChoices.stream()
                    .map(choice -> SavedChoice.of(choice,choice.values)).toList(),result.getTestGroups()));
        } else {
            testChoices = saved.choices().stream().map(choice -> choice.restore(groups)).toList();
            result.getTestGroups().addAll(saved.failures());
        }
        List<RouteChoice> choices = new ArrayList<>();
        List<Future<RuleExperimentGroupResult>> queuedResults = new ArrayList<>();
        boolean durable = runtimeRequest && experimentStates != null && experimentStates.hasLease();
        String recoveryMode = experimentStates == null ? null : experimentStates.externalRecoveryMode();
        for (RouteChoice testChoice : testChoices) {
            RuleExperimentGroup testGroup = testChoice.group;
            if (!durable && (recovery == null || !recovery.started("TEST:" + testGroup.getId()))
                    && hasExecutedTestGroup(experiment.getId(), testGroup.getId(), requestKey, configDigest)) {
                RuleExperimentGroupResult skipped = skippedTestResult(testGroup, "同一请求已执行过测试组，跳过重复空跑");
                result.getTestGroups().add(skipped);
                continue;
            }
            boolean invokeExternal = Integer.valueOf(1).equals(testGroup.getInvokeExternalSource());
            try {
                choices.add(testChoice);
                var binding = bindings != null ? bindings.require(testGroup) : durable ? findPublishedRule(experiment, testGroup) : null;
                if (durable && binding != null) experimentStates.pinTestStrategy(testGroup.getId(), binding);
                var context = RuntimeContextBridge.captureContext();
                java.util.concurrent.Callable<RuleExperimentGroupResult> task = () -> {
                    try (var scope = RuntimeContextBridge.installContext(context, null)) {
                        return runTestGroup(experiment, testGroup,
                                copyParams(testChoice.values == null ? params : testChoice.values), requestKey, requestTime, clientAppName,
                                testChoice.reason, invokeExternal, experimentTraceId, configDigest,
                                testChoice.routeTrace, durable, routeCache, recoveryMode, binding);
                    }
                };
                var scopedTask = com.hengshucredit.rule.server.ruletest.TestRunBindings.wrap(task);
                var groupTask = new java.util.concurrent.FutureTask<>(consoleProjects == null ? scopedTask : consoleProjects.wrap(scopedTask));
                try {
                    // 同一审批行的所有断点必须先于行结算落库，避免任务中断后仍有在途空跑。
                    if (recovery != null || TestRunQueues.isolated()) groupTask.run();
                    else testExecutor.execute(groupTask);
                } catch (RejectedExecutionException full) {
                    if (!durable || testExecutor.isShutdown()) throw full;
                    // 已接收的订单在当前执行槽继续，队满不能漏掉已选中的组。
                    groupTask.run();
                }
                queuedResults.add(groupTask);
            } catch (RuleExperimentExecutionStateService.ConfigurationConflict changed) {
                throw changed;
            } catch (IllegalArgumentException missingTestRule) {
                choices.remove(choices.size() - 1);
                result.getTestGroups().add(failedTestResult(testGroup, missingTestRule.getMessage()));
            } catch (RejectedExecutionException rejected) {
                if (durable) throw new RuleExperimentExecutionStateService.StrategyInProgress();
                choices.remove(choices.size() - 1);
                result.getTestGroups().add(skippedTestResult(testGroup, "实验测试队列已满，未执行空跑"));
                log.warn("实验测试队列已满，跳过测试组: experiment={}, group={}",
                        experiment.getExperimentCode(), testGroup.getGroupCode());
            }
        }
        for (int index = 0; index < queuedResults.size(); index++) {
            RouteChoice choice = choices.get(index);
            RuleExperimentGroupResult testResult;
            try {
                testResult = queuedResults.get(index).get();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                if (durable || recovery!=null) throw new RuleExperimentExecutionStateService.StrategyInProgress();
                testResult = failedTestResult(choice.group, "实验测试线程被中断");
            } catch (ExecutionException failed) {
                if (failed.getCause() instanceof RuleExperimentExecutionStateService.StrategyInProgress pending) throw pending;
                if (recovery!=null) throw new IllegalStateException("测试组执行中断",failed.getCause());
                testResult = failedTestResult(choice.group, failed.getCause() == null
                        ? "实验测试执行失败" : failed.getCause().getMessage());
            }
            result.getTestGroups().add(testResult);
            if (testResult.isMatched() && !testResult.isSkipped()) {
                result.getTags().add(choice.group.getGroupCode());
            }
        }
    }

    /**
     * 项目运行入口按业务身份检查实验的真实归属，机构凭据还需匹配已绑定的执行项目。
     *
     * @param experiment 分流实验配置
     * @param auth 已验证的业务凭据及项目授权
     * @return 全局身份或有权访问该实验的项目及机构调用返回 true
     */
    public boolean availableToCaller(RuleExperiment experiment, ProjectAuthContext auth) {
        if (experiment == null || auth == null) return false;
        if (auth.isGlobalAccess()) return true;
        if (auth.isInstitutionAccess()) return projectService.isInstitutionProjectAvailable(auth, experiment.getProjectId())
                && (auth.getExecutionProjectId() == null || java.util.Objects.equals(auth.getExecutionProjectId(),
                        experiment.getProjectId() == null ? Long.valueOf(0) : experiment.getProjectId()));
        return auth.getProjectId() != null && auth.getProjectId().equals(experiment.getProjectId());
    }

    /**
     * 在独立运行上下文中核验实验归属并绑定业务调用身份，避免继承管理端权限。
     *
     * @param code 需要调用的实验编码
     * @param auth 已验证的业务凭据及项目授权
     * @param request 本次分流参数、请求键和可选版本
     * @param traceId 本次调用的追踪号
     * @return 按项目或机构凭据执行的分组结果
     */
    public RuleExperimentExecuteResult executeForCaller(String code, ProjectAuthContext auth,
                                                        RuleExperimentExecuteRequest request, String traceId) {
        var experiment = findEnabledExperiment(code);
        if (!availableToCaller(experiment, auth))
            throw new IllegalArgumentException("分流实验不存在、未启用或无调用权限");
        try (var scope = RuntimeContextBridge.installContext(RuntimeContextBridge.captureContext(), null)) {
            var options = VariableResolveOptions.defaults();
            options.setProjectAuthContext(auth.isInstitutionAccess()
                    ? auth.withExecutionProject(experiment.getProjectId() == null ? 0L : experiment.getProjectId()) : auth);
            options.installCallIdentity(RuntimeContextBridge.currentContext());
            return execute(experiment, code, request, traceId, true);
        }
    }

    /**
     * 从指定项目发起新的业务实验执行。
     *
     * @param experimentCode 分流实验编码
     * @param projectId 当前业务所属项目主键
     * @param request 本次分流参数、请求键和可选版本
     * @return 在项目范围验证后的执行结果
     */
    public RuleExperimentExecuteResult executeForProject(String experimentCode, Long projectId,
                                                         RuleExperimentExecuteRequest request) {
        return executeForProject(experimentCode, projectId, request, null);
    }

    /**
     * 限定项目和启用状态后执行或恢复实验，传入原追踪号可保持订单身份。
     *
     * @param experimentCode 分流实验编码
     * @param projectId 当前业务所属项目主键
     * @param request 本次分流参数、请求键和可选版本
     * @param forcedExperimentTraceId 恢复或重放时复用的实验追踪号
     * @return 指定项目的实验执行结果
     */
    public RuleExperimentExecuteResult executeForProject(String experimentCode, Long projectId,
                                                         RuleExperimentExecuteRequest request,
                                                         String forcedExperimentTraceId) {
        RuleExperiment experiment = findEnabledExperiment(experimentCode);
        if (experiment == null || experiment.getProjectId() == null
                || !experiment.getProjectId().equals(projectId)) {
            throw new IllegalArgumentException("分流实验不存在、未启用或不属于当前项目: " + experimentCode);
        }
        return execute(experiment, experimentCode, request, forcedExperimentTraceId, true);
    }

    /**
     * 按编码和项目定位业务实验，提取当前配置指纹。
     *
     * @param experimentCode 分流实验编码
     * @param projectId 当前业务所属项目主键
     * @return 供受理订单时冻结的配置摘要
     */
    public String executionFingerprint(String experimentCode, Long projectId) {
        RuleExperiment experiment = findEnabledExperiment(experimentCode);
        if (experiment == null || experiment.getProjectId() == null || !experiment.getProjectId().equals(projectId)) {
            throw new IllegalArgumentException("分流实验不存在、未启用或不属于当前项目: " + experimentCode);
        }
        return executionFingerprint(experiment);
    }

    /**
     * 加载实验的分组后计算整体指纹。
     *
     * @param experiment 分流实验配置
     * @return 当前实验配置摘要
     */
    public String executionFingerprint(RuleExperiment experiment) {
        return configDigest(experiment, listGroups(experiment.getId()));
    }

    /** 页面预览以请求携带的组为准，不能读回同一 ID 的生产组。 */
    public String previewFingerprint(RuleExperiment experiment) {
        return configDigest(experiment, experiment.getGroups());
    }

    /**
     * 以所选历史治理版本计算分流配置指纹。
     *
     * @param experiment 分流实验配置
     * @param versionId 指定版本的记录主键
     * @return 固定版本对应的执行摘要
     */
    public String fixedFingerprint(RuleExperiment experiment, Long versionId) {
        if (versionId == null) throw new IllegalArgumentException("请选择实验版本");
        var snapshot = resourceVersions.configurationVersion("EXPERIMENT", experiment.getId(), versionId);
        var version = JSON.parseObject(snapshot.getSnapshotJson(), RuleExperiment.class);
        if (!java.util.Objects.equals(experiment.getProjectId(), version.getProjectId()))
            throw new IllegalArgumentException("实验历史版本不属于当前项目");
        return configDigest(version, version.getGroups());
    }

    /**
     * 合并实验级设置与分组快照，形成可复核的执行身份。
     *
     * @param experiment 分流实验配置
     * @param groups 本次实验涉及的分组配置
     * @return 实验与分组内容的摘要
     */
    private String configDigest(RuleExperiment experiment, List<RuleExperimentGroup> groups) {
        // Jackson sorts object keys, so two replicas and both hydrated and unhydrated entities agree.
        var fields = (JSONObject) JSON.toJSON(experiment);
        fields.remove("groups");
        if (experiment.getRoutingErrorPolicy() == null || "FALLBACK".equals(experiment.getRoutingErrorPolicy()))
            fields.remove("routingErrorPolicy"); // Preserve fingerprints issued before this field existed.
        return sha256(com.hengshucredit.rule.server.artifact.CanonicalJson.write(Map.of("experiment", fields,
                "groups", groups == null ? Collections.emptyList() : groups)));
    }

    /**
     * 为分流配置生成稳定的内容指纹。
     *
     * @param value 规范化后的配置文本
     * @return 十六进制 SHA-256 摘要
     */
    private String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder(digest.length * 2);
            for (byte item : digest) result.append(String.format("%02x", item & 0xff));
            return result.toString();
        } catch (Exception e) {
            throw new IllegalStateException("实验配置摘要计算失败", e);
        }
    }

    /**
     * 根据实验作用域申请独立的实验追踪号。
     *
     * @param experiment 分流实验配置
     * @return 用于关联生产和对照组日志的实验标识
     */
    private String allocateExperimentTrace(RuleExperiment experiment) {
        Long projectId = experiment.getProjectId();
        boolean global = projectId == null || projectId <= 0;
        String scopeType = global ? "G" : "P";
        String scopeCode = global ? TraceIdGenerator.GLOBAL_SCOPE_CODE : projectScopeCode(projectId);
        String typeCode = TraceIdGenerator.moduleTypeCode("EXPERIMENT");
        return traceRegistryService == null
                ? TraceIdGenerator.generate(typeCode, scopeType, scopeCode)
                : traceRegistryService.allocate(typeCode, scopeType, scopeCode, projectId,
                        "EXPERIMENT", experiment.getId(), experiment.getExperimentCode(), null);
    }

    /**
     * 按项目主键选取追踪号中的作用域编码。
     *
     * @param projectId 当前业务所属项目主键
     * @return 该项目对应的追踪范围短码
     */
    private String projectScopeCode(Long projectId) {
        if (projectService != null) {
            RuleProject project = projectService.getById(projectId);
            if (project != null && hasText(project.getTraceScopeCode())) {
                return project.getTraceScopeCode();
            }
        }
        return TraceIdGenerator.projectScopeCode(projectId);
    }

    /**
     * 按实验的字段校验配置绑定请求值，供后续分组条件和规则使用。
     *
     * @param experiment 分流实验配置
     * @param params 按原始字段名提供的执行参数
     * @return 完成字段绑定的业务参数
     */
    private Map<String, Object> bindExperimentParams(RuleExperiment experiment,
                                                      Map<String, Object> params) {
        List<RuleDefinitionInputField> fields = resolveTestFields(experiment.getId()).getInputFields();
        Map<String, Object> bound = executionParameterBinder
                .bindRuleInputsPreservingMissing(fields, params);
        if (fieldValidationService != null) {
            fieldValidationService.validateExperimentInputs(
                    experiment.getProjectId(), experiment.getInputValidationConfig(),
                    fields, bound);
        }
        return bound;
    }

    /**
     * 分流判定前只解析路由条件和请求键实际依赖的字段。不能用实验组规则的完整入参列表预热，否则会提前调用与路由无关的 API/模型；衍生变量则由统一变量解析器按稳定 ID 展开其上游依赖，并覆盖调用方伪造的同名值。
     *
     * @param experiment 分流实验配置
     * @param groups 本次实验涉及的分组配置
     * @param params 按原始字段名提供的执行参数
     * @return 仅补齐路由及请求键所需依赖的参数
     */
    private Map<String, Object> resolveRoutingParams(RuleExperiment experiment,
                                                      List<RuleExperimentGroup> groups,
                                                      Map<String, Object> params) {
        return resolveRoutingParams(experiment, groups, params, null);
    }

    /**
     * 使用共享来源缓存解析路由字段，避免同次分流重复获取外部结果。
     *
     * @param experiment 分流实验配置
     * @param groups 本次实验涉及的分组配置
     * @param params 按原始字段名提供的执行参数
     * @param routeCache 实验各阶段共享的请求内来源缓存
     * @return 可用于计算分流条件和请求键的参数
     */
    private Map<String, Object> resolveRoutingParams(RuleExperiment experiment, List<RuleExperimentGroup> groups,
                                                      Map<String, Object> params, VariableResolutionInvocationCache routeCache) {
        return resolveRoutingParams(experiment, groups, params, routeCache, true, false);
    }

    /**
     * 按当前路由条件提取必需字段，按开关选择请求键依赖并限制外数调用。
     *
     * @param experiment 分流实验配置
     * @param groups 本次实验涉及的分组配置
     * @param params 按原始字段名提供的执行参数
     * @param routeCache 实验各阶段共享的请求内来源缓存
     * @param includeRequestKey 是否解析生成请求键的字段
     * @param skipApi 是否跳过真实外数接口来源
     * @return 包含本次路由所需取值的输入映射
     */
    private Map<String,Object> resolveRoutingParams(RuleExperiment experiment, List<RuleExperimentGroup> groups,
            Map<String,Object> params, VariableResolutionInvocationCache routeCache, boolean includeRequestKey, boolean skipApi) {
        if (variableSourceResolver == null || experiment == null) {
            return params;
        }
        Set<String> required = new LinkedHashSet<>();
        boolean hasReference = hasText(experiment.getRequestKeyPath())
                || ROUTING_CONDITION.equals(experiment.getRoutingMode()) || ROUTING_CONDITION.equals(experiment.getTestRoutingMode());
        if (!hasReference) return params;
        Map<String, String> referencePaths = derivedVariableService != null ? derivedVariableService.referencePaths(experiment.getProjectId())
                : variableService == null ? Map.of() : variableService.buildRefScriptNameMap(experiment.getProjectId());

        boolean productionCondition = ROUTING_CONDITION.equals(experiment.getRoutingMode());
        boolean testCondition = ROUTING_CONDITION.equals(experiment.getTestRoutingMode());
        if (groups != null) {
            List<Map<String, Object>> conditionNodes = new ArrayList<>();
            for (RuleExperimentGroup group : groups) {
                if (!isActive(group)) continue;
                boolean production = GROUP_CHAMPION.equals(group.getGroupType())
                        || GROUP_CHALLENGER.equals(group.getGroupType());
                boolean test = GROUP_TEST.equals(group.getGroupType());
                if ((production && !productionCondition) || (test && !testCondition)) continue;
                if (isFallbackGroup(group)) continue;
                Map<String, Object> node = routeConditionNode(group);
                if (!node.isEmpty()) conditionNodes.add(node);
            }
            if (!conditionNodes.isEmpty()) {
                Map<String, Object> model = new LinkedHashMap<>();
                model.put("nodes", conditionNodes);
                addRequiredFields(required, referencePaths,
                        ruleFieldAnalyzer.resolveFields(null, JSON.toJSONString(model), "FLOW",
                                experiment.getProjectId()).getInputFields());
                for (var reference : OperandDependencyCollector.collectReferences(JSON.toJSON(model))) {
                    if (reference.getVersionId() != null) continue;
                    String path = referencePaths.get(reference.getRefType() + ":" + reference.getRefId());
                    if (hasText(path)) required.add(path);
                }
            }
        }
        // 独立路由规则由已发布执行器解析自己的冻结依赖，不提前回读实时草稿。

        if (includeRequestKey && hasText(experiment.getRequestKeyPath())) {
            for (JSONObject operand : OperandValueResolver.collectReferences(validatedRequestKey(experiment))) {
                if ("FIXED".equals(operand.getString("versionMode"))) continue;
                String refType = firstNonBlank(operand.getString("refType"), "VARIABLE");
                Long refId = operand.getLong("refId");
                String stablePath = refId == null ? null : referencePaths.get(refType.toUpperCase() + ":" + refId);
                String path = firstNonBlank(stablePath, operand.getString("code"), operand.getString("value"));
                if (hasText(path)) required.add(path);
            }
        }
        if (required.isEmpty()) return params;
        VariableResolveOptions options = VariableResolveOptions.defaults();
        options.setProjectAuthContext(VariableResolveOptions.currentProjectAuthContext());
        options.setInvocationCache(routeCache);
        options.setSkipApiSources(skipApi);
        options.setRequiredScriptNames(required);
        options.setRequiredNamesUpstreamOnly(true);
        return variableSourceResolver.resolve(experiment.getProjectId(), params, options);
    }

    /**
     * 把当前分流表达式所需的字段按引用路径并入取值集合。
     *
     * @param required 累积的字段需求
     * @param referencePaths 按引用主键索引的字段路径
     * @param fields 待处理的字段定义集合
     */
    private void addRequiredFields(Set<String> required, Map<String, String> referencePaths,
                                   List<RuleDefinitionInputField> fields) {
        if (fields == null) return;
        for (RuleDefinitionInputField field : fields) {
            if (field == null) continue;
            String stablePath = field.getVarId() == null || !hasText(field.getRefType())
                    ? null : referencePaths.get(field.getRefType().toUpperCase() + ":" + field.getVarId());
            String path = firstNonBlank(stablePath, field.getScriptName(), field.getFieldName());
            if (hasText(path)) required.add(path);
        }
    }

    /**
     * 将多个被调用规则的重复输入合并为测试字段清单。
     *
     * @param inputs 汇集的规则输入定义
     * @return 去重后的输入字段列表
     */
    private List<RuleDefinitionInputField> deduplicateInputs(List<RuleDefinitionInputField> inputs) {
        Map<String, RuleDefinitionInputField> dedup = new LinkedHashMap<>();
        for (RuleDefinitionInputField field : inputs) {
            String key = firstText(field.getScriptName(), field.getFieldName());
            if (key == null) continue;
            var existing = dedup.putIfAbsent(key,field);
            if (existing!=null && existing.getVarId()!=null && field.getVarId()!=null &&
                    (!java.util.Objects.equals(existing.getVarId(),field.getVarId())
                    || !java.util.Objects.equals(existing.getRefType(),field.getRefType()))) {
                throw new IllegalArgumentException("分流输入字段同路径存在不同引用：" + key);
            }
        }
        return new ArrayList<>(dedup.values());
    }

    /**
     * 按实际引用合并组规则中的同一输出，供生成测试结构。
     *
     * @param outputs 待合并的规则输出定义
     * @return 去重后的输出列表
     */
    private List<RuleDefinitionOutputField> deduplicateOutputs(List<RuleDefinitionOutputField> outputs) {
        Map<String, RuleDefinitionOutputField> dedup = new LinkedHashMap<>();
        for (RuleDefinitionOutputField field : outputs) {
            String key = firstText(field.getScriptName(), field.getFieldName());
            if (key != null) dedup.putIfAbsent(key, field);
        }
        return new ArrayList<>(dedup.values());
    }

    /**
     * 为普通实验执行选择生产组，按配置准备条件或权重路由。
     *
     * @param experiment 分流实验配置
     * @param groups 本次实验涉及的分组配置
     * @param params 按原始字段名提供的执行参数
     * @param requestKey 分流或幂等使用的请求键
     * @param clientAppName 记录调用来源的应用名
     * @return 命中的生产组及选择原因
     */
    private RouteChoice chooseProductionGroup(RuleExperiment experiment, List<RuleExperimentGroup> groups,
                                              Map<String, Object> params, String requestKey,
                                              String clientAppName) {
        return chooseProductionGroup(experiment, groups, params, requestKey, clientAppName, prepareRouteConditions(experiment, groups));
    }

    /**
     * 使用已经准备的路由表达式选择主执行组。
     *
     * @param experiment 分流实验配置
     * @param groups 本次实验涉及的分组配置
     * @param params 按原始字段名提供的执行参数
     * @param requestKey 分流或幂等使用的请求键
     * @param clientAppName 记录调用来源的应用名
     * @param conditions 预先准备的路由表达式及依赖函数
     * @return 生产组与命中信息
     */
    private RouteChoice chooseProductionGroup(RuleExperiment experiment, List<RuleExperimentGroup> groups,
                                              Map<String, Object> params, String requestKey, String clientAppName,
                                              RouteConditions conditions) {
        return chooseProductionGroup(experiment, groups, params, requestKey, clientAppName, conditions, null,
                routingStart("PRODUCTION", experiment.getRoutingMode()));
    }

    /**
     * 结合比例、可视化条件或条件规则选择生产组，保留路由过程并利用共享来源取值。
     *
     * @param experiment 分流实验配置
     * @param groups 本次实验涉及的分组配置
     * @param params 按原始字段名提供的执行参数
     * @param requestKey 分流或幂等使用的请求键
     * @param clientAppName 记录调用来源的应用名
     * @param conditions 预先准备的路由表达式及依赖函数
     * @param routeCache 实验各阶段共享的请求内来源缓存
     * @param routeTrace 用于追加本阶段路由过程的轨迹列表
     * @return 本次承担业务决策的组及路由轨迹
     */
    private RouteChoice chooseProductionGroup(RuleExperiment experiment, List<RuleExperimentGroup> groups,
            Map<String, Object> params, String requestKey, String clientAppName, RouteConditions conditions,
            VariableResolutionInvocationCache routeCache, List<Map<String,Object>> routeTrace) {
        return chooseProductionGroup(experiment,groups,params,requestKey,clientAppName,conditions,routeCache,routeTrace,null);
    }

    private RouteChoice chooseProductionGroup(RuleExperiment experiment, List<RuleExperimentGroup> groups,
            Map<String, Object> params, String requestKey, String clientAppName, RouteConditions conditions,
            VariableResolutionInvocationCache routeCache, List<Map<String,Object>> routeTrace, RulePublished boundCondition) {
        List<RuleExperimentGroup> productionGroups = productionGroups(groups);
        RuleExperimentGroup champion = championGroup(groups);
        if (ROUTING_CONDITION.equals(experiment.getRoutingMode()) && hasInlineConditionGroups(productionGroups)) {
            RuleExperimentGroup fallback = null;
            for (RuleExperimentGroup group : productionGroups) {
                if (isFallbackGroup(group)) {
                    if (fallback == null) {
                        fallback = group;
                    }
                    continue;
                }
                if (matchesConditionGroup(group, params, routeTrace, conditions)) {
                    return routeChoice(group, "冠军挑战条件分流命中: " + group.getGroupCode(), routeTrace);
                }
            }
            if (fallback != null) {
                return routeChoice(fallback, "冠军挑战条件未命中，执行兜底动作", routeTrace);
            }
            return routeChoice(champion, "冠军挑战条件未命中，回退冠军组", routeTrace);
        }
        if (ROUTING_CONDITION.equals(experiment.getRoutingMode()) && hasText(experiment.getConditionRuleCode())) {
            RulePublished routingRule = boundCondition != null ? boundCondition
                    : findPublishedRule(experiment, experiment.getConditionRuleCode());
            var options = VariableResolveOptions.defaults();
            options.setInvocationCache(routeCache);
            // 条件路由没有独立子订单。受控实验由根订单结算，路由执行不再生成旧引擎应收。
            boolean managed = billingExecution != null && experimentStates != null
                    && billingExecution.managed(experimentStates.activeTrace());
            java.util.function.Supplier<RuleExecuteService.ExecutionOutcome> evaluate = () -> managed
                    ? executeService.executePublishedWithOptions(routingRule, params, experiment.getProjectId(),
                            clientAppName, options, "EXPERIMENT_ROUTE", null, true, true, false)
                    : executeService.executePublishedWithOptions(routingRule, params, experiment.getProjectId(),
                            clientAppName, options, "EXPERIMENT_ROUTE");
            var recovery = boundCondition==null ? null : ProductionTestRecovery.current();
            var outcome = recovery==null ? evaluate.get()
                    : recoverGroup(recovery,"ROUTE",experiment,routingRule,null,evaluate);
            Map<String, Object> conditionRuleTrace = new LinkedHashMap<>();
            com.hengshucredit.rule.server.ruletest.TestRunBindings.routeRule(outcome.getResult());
            conditionRuleTrace.put("type", "CONDITION_RULE");
            conditionRuleTrace.put("ruleCode", experiment.getConditionRuleCode());
            conditionRuleTrace.put("traceId", outcome.getResult().getTraceId());
            conditionRuleTrace.put("result", outcome.getResult().getResult());
            conditionRuleTrace.put("trace", outcome.getResult().getTraces());
            routeTrace.add(conditionRuleTrace);
            if (!outcome.getResult().isSuccess()) {
                String detail = "分流规则 " + routingRule.getRuleCode() + " 执行失败：" + outcome.getResult().getErrorMessage();
                if ("UNKNOWN".equals(outcome.getResult().getExecutionStatus())) throw ExternalApiWaitingException.manualReview(detail);
                if ("WAITING_EXTERNAL".equals(outcome.getResult().getExecutionStatus())) throw new ExternalApiWaitingException(detail);
                throw new RoutingFailure(detail);
            }
            String groupCode = extractRouteGroupCode(outcome.getResult().getResult());
            RuleExperimentGroup matched = findGroupByRouteValue(productionGroups, groupCode);
            if (matched != null) {
                return routeChoice(matched, "条件分流规则返回组编码: " + groupCode, routeTrace);
            }
            return routeChoice(champion, "条件分流未命中有效组，回退冠军组", routeTrace);
        }
        BigDecimal bucket = routeBucket(experiment.getExperimentCode(), requestKey);
        routeTrace.add(routeEvent("RANDOM_VALUE", "value", bucket));
        BigDecimal cursor = BigDecimal.ZERO;
        for (RuleExperimentGroup group : productionGroups) {
            cursor = cursor.add(group.getTrafficRatio() == null ? BigDecimal.ZERO : group.getTrafficRatio());
            if (bucket.compareTo(cursor) < 0) {
                return routeChoice(group, "比例分流命中桶位: " + bucket, routeTrace);
            }
        }
        return routeChoice(champion, "比例分流未命中有效区间，回退冠军组", routeTrace);
    }

    /**
     * 仅按条件路由异常策略选择兜底或暂停。来源等待、授权、配置变化与容量异常向上传播。
     *
     * @param experiment 分流实验配置
     * @param groups 本次实验涉及的分组配置
     * @param trace 记录路由失败原因的可变轨迹
     * @param error 本次执行捕获的异常，保留原始原因链
     * @return 按策略选中的兜底组，不允许回退时抛出异常
     */
    private RouteChoice routeOnError(RuleExperiment experiment, List<RuleExperimentGroup> groups,
                                     List<Map<String,Object>> trace, RuntimeException error) {
        // Supplier acceptance/transport waits keep their original ticket independent of business routing policy.
        if (error instanceof com.hengshucredit.rule.core.engine.RuleSuspensionSignal wait) throw wait;
        if (error instanceof org.springframework.dao.DataAccessException || error instanceof SecurityException
                || error instanceof RuleExperimentExecutionStateService.ConfigurationConflict
                || error instanceof RuleExperimentExecutionStateService.StrategyInProgress) throw error;
        if (com.hengshucredit.rule.core.engine.ExecutionCapacityException.find(error) != null) throw error;
        String detail = error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
        if (!ROUTING_CONDITION.equals(experiment.getRoutingMode()) || "PAUSE".equals(experiment.getRoutingErrorPolicy()))
            throw new RoutingFailure(detail);
        var fallback = productionGroups(groups).stream().filter(this::isFallbackGroup).findFirst().orElseGet(() -> championGroup(groups));
        trace.add(routeEvent("ROUTING_ERROR", "detail", detail));
        return routeChoice(fallback, "分流条件异常，按配置执行兜底组", trace);
    }

    /**
     * 按测试组路由规则查找需要对照执行的分组。
     *
     * @param experiment 分流实验配置
     * @param groups 本次实验涉及的分组配置
     * @param params 按原始字段名提供的执行参数
     * @param requestKey 分流或幂等使用的请求键
     * @return 匹配的测试组及选择原因
     */
    private List<RouteChoice> chooseTestGroups(RuleExperiment experiment, List<RuleExperimentGroup> groups,
                                               Map<String, Object> params, String requestKey) {
        return chooseTestGroups(experiment, groups, params, requestKey, null, new ArrayList<>());
    }

    /**
     * 复用来源结果计算测试组条件，按互斥策略选组并单独收集失败项。
     *
     * @param experiment 分流实验配置
     * @param groups 本次实验涉及的分组配置
     * @param params 按原始字段名提供的执行参数
     * @param requestKey 分流或幂等使用的请求键
     * @param routeCache 实验各阶段共享的请求内来源缓存
     * @param failures 接收未能成功路由的测试组结果
     * @return 本次需要运行的测试组
     */
    private List<RouteChoice> chooseTestGroups(RuleExperiment experiment, List<RuleExperimentGroup> groups,
                                              Map<String, Object> params, String requestKey, VariableResolutionInvocationCache routeCache,
                                              List<RuleExperimentGroupResult> failures) {
        List<RuleExperimentGroup> testGroups = activeGroups(groups, GROUP_TEST);
        if (testGroups.isEmpty()) {
            return Collections.emptyList();
        }
        if (ROUTING_RATIO.equals(experiment.getTestRoutingMode())) {
            List<Map<String, Object>> routeTrace = routingStart("TEST", experiment.getTestRoutingMode());
            BigDecimal bucket = routeBucket(experiment.getExperimentCode() + ":TEST", requestKey);
            routeTrace.add(routeEvent("RANDOM_VALUE", "value", bucket));
            RuleExperimentGroup chosen = chooseRatioGroup(testGroups, bucket);
            if (chosen == null) {
                chosen = testGroups.get(0);
            }
            return Collections.singletonList(routeChoice(chosen, "测试组比例分流命中桶位: " + bucket, routeTrace));
        }

        List<RouteChoice> choices = new ArrayList<>();
        List<Map<String, Object>> routeTrace = routingStart("TEST", experiment.getTestRoutingMode());
        RuleExperimentGroup fallback = null;
        boolean conditionFailed = false;
        boolean exclusive = experiment.getTestExclusive() == null || experiment.getTestExclusive() == 1;
        for (RuleExperimentGroup testGroup : testGroups) {
            if (isFallbackGroup(testGroup)) {
                if (fallback == null) {
                    fallback = testGroup;
                }
                continue;
            }
            try {
                boolean skipApi = !Integer.valueOf(1).equals(testGroup.getInvokeExternalSource());
                var values = resolveRoutingParams(experiment, List.of(testGroup), new LinkedHashMap<>(params),
                        skipApi ? new VariableResolutionInvocationCache() : routeCache, false, skipApi);
                var testConditions = prepareRouteConditions(experiment, List.of(testGroup));
                if (!matchesConditionGroup(testGroup, values, routeTrace, testConditions)) continue;
                var choice = routeChoice(testGroup, "测试组条件命中", routeTrace);
                choice.values = values;
                choices.add(choice);
            } catch (RuntimeException failure) {
                failures.add(failedTestResult(testGroup, failure.getMessage()));
                conditionFailed = true;
                if (exclusive) break;
                continue;
            }
            if (exclusive) {
                break;
            }
        }
        if (choices.isEmpty() && !conditionFailed && fallback != null) {
            choices.add(routeChoice(fallback, "测试组条件未命中，执行兜底动作", routeTrace));
        }
        return choices;
    }

    /**
     * 依次累加组权重，选取第一个累计值严格大于分桶位置的组。
     *
     * @param groups 本次实验涉及的分组配置
     * @param bucket 本次请求落在百分比区间的位置
     * @return 命中组，未落入配置区间时为空
     */
    private RuleExperimentGroup chooseRatioGroup(List<RuleExperimentGroup> groups, BigDecimal bucket) {
        BigDecimal cursor = BigDecimal.ZERO;
        for (RuleExperimentGroup group : groups) {
            cursor = cursor.add(group.getTrafficRatio() == null ? BigDecimal.ZERO : group.getTrafficRatio());
            if (bucket.compareTo(cursor) < 0) {
                return group;
            }
        }
        return null;
    }

    /**
     * 解析或复用分组绑定的规则，明确上下文与外数策略后执行，持久化生产执行还需固定策略身份。
     *
     * @param experiment 分流实验配置
     * @param group 当前实验分组的配置
     * @param params 按原始字段名提供的执行参数
     * @param requestKey 分流或幂等使用的请求键
     * @param requestTime 本次分流使用的请求时间
     * @param clientAppName 记录调用来源的应用名
     * @param stage 本次分组所属的生产或测试阶段
     * @param routeReason 本组被选中或跳过的原因
     * @param invokeExternalSource 是否在当前分组实际调用外部来源
     * @param experimentTraceId 分流实验的根追踪号
     * @param configDigest 当前实验配置的指纹
     * @param routeTrace 用于追加本阶段路由过程的轨迹列表
     * @param durableExecution 是否按可恢复订单记录本次执行
     * @param routingCalls 路由阶段已经完成的来源调用缓存
     * @param recoveryMode 外部来源或执行订单的恢复策略
     * @param bound 已固定的规则发布快照，未指定时按组解析
     * @return 该组的实际版本、业务输出、运行状态及轨迹
     */
    private RuleExperimentGroupResult runGroup(RuleExperiment experiment, RuleExperimentGroup group,
                                               Map<String, Object> params, String requestKey,
                                               LocalDateTime requestTime, String clientAppName,
                                               String stage, String routeReason,
                                               boolean invokeExternalSource,
                                               String experimentTraceId,
                                               String configDigest,
                                               List<Map<String, Object>> routeTrace, boolean durableExecution,
                                               VariableResolutionInvocationCache routingCalls, String recoveryMode, RulePublished bound,
                                               boolean approvedTest) {
        RulePublished published = bound != null ? bound : findPublishedRule(experiment, group);
        var recovery = bound==null || durableExecution ? null : ProductionTestRecovery.current();
        boolean runtimeProduction = durableExecution && !"TEST".equals(stage);
        if (runtimeProduction && experimentStates != null) experimentStates.pinStrategy(group.getId(), published);
        VariableResolveOptions options = VariableResolveOptions.defaults();
        options.setProjectAuthContext(VariableResolveOptions.currentProjectAuthContext());
        options.setExperimentGroup(new VariableResolveOptions.ExperimentGroup(
                experiment.getId(), group.getId(), group.getGroupType(), experimentTraceId));
        options.setSkipApiSources(!invokeExternalSource);
        if (GROUP_TEST.equals(group.getGroupType())) {
            options.setDryRun(true);
            options.setListMatchTime(requestTime);
        }
        RuleExecuteService.ExecutionOutcome outcome;
        boolean reusedSuccess = false;
        try (var versions = resourceVersions == null ? null
                : resourceVersions.bind(experiment.getProjectId(), params, options)) {
            if (durableExecution && idempotencyService != null) {
                String groupOrder = runtimeProduction ? experimentTraceId : experimentTraceId + ":TEST:" + group.getId();
                var order = idempotencyService.beginExperiment(published, experiment.getProjectId(), params, groupOrder, options, clientAppName);
                order.setExternalRecoveryMode(recoveryMode);
                var replayPolicy = OpenApiContractCodec.parse(published.getOpenApiConfigJson()).getIdempotency();
                if (runtimeProduction && experimentStates != null && order.getExternalRecoveryMode() == null
                        && replayPolicy != null && "CACHE_THEN_CALL".equals(replayPolicy.getExternalRecoveryMode()))
                    experimentStates.explicitFreshPolicy();
                order.setRoutingCalls(routingCalls);
                if (order.getStatus() == RuleIdempotencyService.Status.COMPLETED) {
                    reusedSuccess = true;
                    outcome = new RuleExecuteService.ExecutionOutcome(order.getResult(), order.experimentParams(params));
                } else if (order.getStatus() == RuleIdempotencyService.Status.IN_PROGRESS) {
                    throw new RuleExperimentExecutionStateService.StrategyInProgress();
                } else if (!order.isClaimed()) {
                    throw new IllegalStateException("分流实验的生产策略正在恢复或原订单入参已变更");
                } else {
                    try {
                        outcome = idempotencyService.withDecision(order, () -> executeService.executePublishedWithOptions(
                                published, params, experiment.getProjectId(), clientAppName, options, runtimeProduction ? "EXPERIMENT_LIVE" : "EXPERIMENT_TEST"));
                        idempotencyService.completeExperimentGroup(order, outcome);
                    } catch (RuntimeException error) {
                        idempotencyService.release(order, error.getMessage());
                        throw error;
                    }
                }
            } else if (approvedTest || recovery!=null) {
                ProjectAuthContext billing = experiment.getProjectId() == null ? null
                        : ProjectAuthContext.direct(experiment.getProjectId(),experiment.getProjectCode(),null,null,null);
                java.util.function.Supplier<RuleExecuteService.ExecutionOutcome> evaluate = () -> approvedTest
                        ? executeService.executePublishedWithOptions(published,params,experiment.getProjectId(),clientAppName,
                                options,"SERVER",billing,true,true,true)
                        : executeService.executePublishedWithOptions(published,params,experiment.getProjectId(),clientAppName,
                                options,"EXPERIMENT_TEST");
                String key = stage + ":" + group.getId();
                reusedSuccess = recovery != null && recovery.succeeded(key);
                outcome = recovery==null ? evaluate.get() : recoverGroup(recovery,key,experiment,published,routingCalls,evaluate);
            } else {
                outcome = executeService.executePublishedWithOptions(published, params, experiment.getProjectId(), clientAppName,
                        options, runtimeProduction ? "EXPERIMENT_LIVE" : "EXPERIMENT_" + stage);
            }
        }
        RuleExperimentGroupResult groupResult = toGroupResult(group, outcome, stage, routeReason);
        groupResult.setRuleId(published.getDefinitionId());
        groupResult.setRuleVersion(published.getVersion());
        groupResult.setRevisionId(outcome.getResult().getRevisionId());
        if (reusedSuccess && executionLogMapper.selectCount(new LambdaQueryWrapper<RuleExperimentExecutionLog>()
                .eq(RuleExperimentExecutionLog::getExperimentTraceId, experimentTraceId)
                .eq(RuleExperimentExecutionLog::getGroupId, group.getId())
                .eq(RuleExperimentExecutionLog::getStage, stage)
                .eq(RuleExperimentExecutionLog::getChildTraceId, groupResult.getTraceId())
                .eq(RuleExperimentExecutionLog::getSuccess, 1)) > 0) return groupResult;
        try {
            saveExecutionLog(experiment, group, groupResult, params, requestKey, stage, routeReason,
                    experimentTraceId, configDigest, routeTrace);
        } catch (RuntimeException error) {
            if (durableExecution || recovery!=null) throw new IllegalStateException("实验组结果已保存，追踪记录写入失败，可恢复补写", error);
            log.warn("实验执行日志写入失败，不影响规则结果: experiment={}, group={}",
                    experiment.getExperimentCode(), group.getGroupCode(), error);
        }
        return groupResult;
    }

    private RuleExecuteService.ExecutionOutcome recoverGroup(ProductionTestRecovery.Attempt recovery,String key,
            RuleExperiment experiment,RulePublished rule,VariableResolutionInvocationCache routing,
            java.util.function.Supplier<RuleExecuteService.ExecutionOutcome> evaluate) {
        return recovery.rule(key,rule.getDefinitionId(),rule.getRevisionId(),rule.getArtifactDigest(),() -> {
            Long project = experiment.getProjectId();
            boolean global = project==null || project<=0;
            String type = TraceIdGenerator.ruleTypeCode(rule.getModelType());
            String scope = global ? TraceIdGenerator.GLOBAL_SCOPE_CODE : projectScopeCode(project);
            return traceRegistryService==null ? TraceIdGenerator.generate(type,global ? "G" : "P",scope)
                    : traceRegistryService.allocate(type,global ? "G" : "P",scope,project,
                            "RULE",rule.getDefinitionId(),rule.getRuleCode(),recovery.traceId());
        },routing,evaluate);
    }

    /**
     * 在独立参数环境中试跑对照组，捕获组级失败并保留分流归属。
     *
     * @param experiment 分流实验配置
     * @param group 当前实验分组的配置
     * @param params 按原始字段名提供的执行参数
     * @param requestKey 分流或幂等使用的请求键
     * @param requestTime 本次分流使用的请求时间
     * @param clientAppName 记录调用来源的应用名
     * @param routeReason 本组被选中或跳过的原因
     * @param invokeExternalSource 是否在当前分组实际调用外部来源
     * @param experimentTraceId 分流实验的根追踪号
     * @param configDigest 当前实验配置的指纹
     * @param routeTrace 用于追加本阶段路由过程的轨迹列表
     * @param durable 是否使用持久化的实验订单协调
     * @param routingCalls 路由阶段已经完成的来源调用缓存
     * @param recoveryMode 外部来源或执行订单的恢复策略
     * @param bound 已固定的规则发布快照，未指定时按组解析
     * @return 测试组结果，包含失败时的诊断
     */
    private RuleExperimentGroupResult runTestGroup(RuleExperiment experiment, RuleExperimentGroup group,
                                                   Map<String, Object> params, String requestKey,
                                                   LocalDateTime requestTime, String clientAppName,
                                                   String routeReason, boolean invokeExternalSource,
                                                   String experimentTraceId, String configDigest,
                                                   List<Map<String, Object>> routeTrace, boolean durable, VariableResolutionInvocationCache routingCalls,
                                                   String recoveryMode, RulePublished bound) {
        try {
            return runGroup(experiment, group, params, requestKey, requestTime, clientAppName,
                    "TEST", routeReason, invokeExternalSource, experimentTraceId, configDigest, routeTrace, durable, routingCalls, recoveryMode, bound, false);
        } catch (RuntimeException error) {
            if (error instanceof RuleExperimentExecutionStateService.StrategyInProgress pending) throw pending;
            if (ProductionTestRecovery.current()!=null && (Thread.currentThread().isInterrupted()
                    || error instanceof IllegalStateException || error instanceof org.springframework.dao.DataAccessException)) throw error;
            RuleExperimentGroupResult failed = failedTestResult(group,
                    error.getMessage() == null ? "实验测试执行失败" : error.getMessage());
            try {
                saveExecutionLog(experiment, group, failed, params, requestKey, "TEST", routeReason,
                        experimentTraceId, configDigest, routeTrace);
            } catch (RuntimeException logError) {
                log.warn("实验测试失败日志写入失败: experiment={}, group={}",
                        experiment.getExperimentCode(), group.getGroupCode(), logError);
            }
            return failed;
        }
    }

    /**
     * 将对照组的异常转为可与其他组一起展示的结果。
     *
     * @param group 当前实验分组的配置
     * @param message 本次路由或测试失败的说明
     * @return 未成功执行的测试组记录
     */
    private RuleExperimentGroupResult failedTestResult(RuleExperimentGroup group, String message) {
        RuleExperimentGroupResult result = new RuleExperimentGroupResult();
        result.setStage("TEST");
        result.setGroupCode(group.getGroupCode());
        result.setGroupName(group.getGroupName());
        result.setGroupType(group.getGroupType());
        result.setRuleCode(group.getRuleCode());
        result.setRouteReason("测试组异常，不影响生产结果");
        result.setMatched(true);
        result.setSuccess(false);
        result.setErrorMessage(message);
        return result;
    }

    /**
     * 为组内执行准备独立参数映射，避免顶层赋值影响其他分组。
     *
     * @param params 按原始字段名提供的执行参数
     * @return 供本组写入的业务参数副本
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> copyParams(Map<String, Object> params) {
        if (params == null || params.isEmpty()) return new LinkedHashMap<>();
        return CanonicalJson.readSnapshot(CanonicalJson.write(params), LinkedHashMap.class);
    }

    /**
     * 把规则执行结果与所选组及路由原因合并。
     *
     * @param group 当前实验分组的配置
     * @param outcome 实际执行该组规则取得的内部结果
     * @param stage 本次分组所属的生产或测试阶段
     * @param routeReason 本组被选中或跳过的原因
     * @return 包含真实规则修订、返回值与追踪号的分组结果
     */
    private RuleExperimentGroupResult toGroupResult(RuleExperimentGroup group,
                                                    RuleExecuteService.ExecutionOutcome outcome,
                                                    String stage, String routeReason) {
        RuleResult ruleResult = outcome.getResult();
        RuleExperimentGroupResult result = new RuleExperimentGroupResult();
        result.setGroupId(group.getId());
        result.setRatio(group.getTrafficRatio());
        result.setTraceId(ruleResult.getTraceId());
        result.markWaitingForSource("WAITING_EXTERNAL".equals(ruleResult.getExecutionStatus()) || "UNKNOWN".equals(ruleResult.getExecutionStatus()));
        result.setStage(stage);
        result.setGroupCode(group.getGroupCode());
        result.setGroupName(group.getGroupName());
        result.setGroupType(group.getGroupType());
        result.setRuleCode(group.getRuleCode());
        result.setRouteReason(routeReason);
        result.setMatched(true);
        result.setSuccess(ruleResult.isSuccess());
        result.setResult(ruleResult.getResult());
        result.setErrorMessage(ruleResult.getErrorMessage());
        result.setExecuteTimeMs(ruleResult.getExecuteTimeMs());
        result.setTraces(ruleResult.getTraces());
        result.setResolvedParams(new LinkedHashMap<>(outcome.getExecuteParams()));
        return result;
    }

    /**
     * 保存单组执行事实，关联实验追踪、实际规则追踪和路由信息。
     *
     * @param experiment 分流实验配置
     * @param group 当前实验分组的配置
     * @param result 要归档的分组运行结果
     * @param inputParams 本次组内执行的已解析参数
     * @param requestKey 分流或幂等使用的请求键
     * @param stage 本次分组所属的生产或测试阶段
     * @param routeReason 本组被选中或跳过的原因
     * @param experimentTraceId 分流实验的根追踪号
     * @param configDigest 当前实验配置的指纹
     * @param routeTrace 用于追加本阶段路由过程的轨迹列表
     */
    private void saveExecutionLog(RuleExperiment experiment, RuleExperimentGroup group,
                                  RuleExperimentGroupResult result, Map<String, Object> inputParams,
                                  String requestKey, String stage, String routeReason,
                                  String experimentTraceId,
                                  String configDigest,
                                  List<Map<String, Object>> routeTrace) {
        RuleExperimentExecutionLog log = new RuleExperimentExecutionLog();
        log.setExperimentTraceId(experimentTraceId);
        Object outerRootTrace = com.hengshucredit.rule.core.engine.RuntimeContextBridge.currentContext()
                .rootRule().get("traceId");
        log.setRootTraceId(outerRootTrace == null ? experimentTraceId : String.valueOf(outerRootTrace));
        log.setChildTraceId(result.getTraceId());
        log.setExperimentId(experiment.getId());
        log.setExecutionProjectId(experiment.getProjectId() == null ? 0L : experiment.getProjectId());
        log.setExperimentCode(experiment.getExperimentCode());
        log.setConfigDigest(configDigest);
        log.setRequestKey(requestKey);
        log.setStage(stage);
        log.setGroupId(group.getId());
        log.setGroupCode(group.getGroupCode());
        log.setGroupName(group.getGroupName());
        log.setGroupType(group.getGroupType());
        log.setRuleCode(group.getRuleCode());
        log.setRouteReason(routeReason);
        log.setSuccess(result.isSuccess() ? 1 : 0);
        log.setInputParams(SafeLogJson.output(inputParams));
        log.setOutputResult(SafeLogJson.output(result.getResult()));
        log.setTraceInfo(SafeLogJson.output(buildExperimentTrace(
                experimentTraceId, result.getTraceId(), stage, routeTrace, result.getTraces())));
        log.setErrorMessage(result.getErrorMessage());
        log.setExecuteTimeMs(result.getExecuteTimeMs());
        executionLogMapper.insert(log);
    }

    /**
     * 将路由事件与实际规则追踪组成一份实验轨迹。
     *
     * @param experimentTraceId 分流实验的根追踪号
     * @param childTraceId 组内实际规则追踪号
     * @param stage 本次分组所属的生产或测试阶段
     * @param routeTrace 用于追加本阶段路由过程的轨迹列表
     * @param childTrace 子规则的执行轨迹
     * @return 可写入分组执行日志的结构化轨迹
     */
    private Map<String, Object> buildExperimentTrace(String experimentTraceId, String childTraceId,
                                                     String stage, List<Map<String, Object>> routeTrace,
                                                     List<Object> childTrace) {
        Map<String, Object> trace = new LinkedHashMap<>();
        trace.put("schemaVersion", 2);
        trace.put("traceKind", "EXPERIMENT_GROUP");
        trace.put("experimentTraceId", experimentTraceId);
        trace.put("childTraceId", childTraceId);
        trace.put("stage", stage);
        trace.put("routingTrace", routeTrace == null ? Collections.emptyList() : routeTrace);
        Map<String, Object> ruleExecution = new LinkedHashMap<>();
        ruleExecution.put("type", "RULE_EXECUTION");
        ruleExecution.put("traceId", childTraceId);
        ruleExecution.put("trace", childTrace);
        trace.put("ruleExecution", ruleExecution);
        return trace;
    }



    /**
     * 为因互斥或已执行等原因跳过的测试组记录状态。
     *
     * @param group 当前实验分组的配置
     * @param reason 本组被选中或跳过的原因
     * @return 保留分组和跳过原因的结果
     */
    private RuleExperimentGroupResult skippedTestResult(RuleExperimentGroup group, String reason) {
        RuleExperimentGroupResult result = new RuleExperimentGroupResult();
        result.setStage("TEST");
        result.setGroupCode(group.getGroupCode());
        result.setGroupName(group.getGroupName());
        result.setGroupType(group.getGroupType());
        result.setRuleCode(group.getRuleCode());
        result.setRouteReason(reason);
        result.setMatched(false);
        result.setSkipped(true);
        result.setSuccess(true);
        return result;
    }

    /**
     * 初始化分流追踪并注明当前阶段和路由方式。
     *
     * @param stage 本次分组所属的生产或测试阶段
     * @param routingMode 当前使用的权重或条件分流方式
     * @return 供本次路由继续追加事件的有序列表
     */
    private List<Map<String, Object>> routingStart(String stage, String routingMode) {
        List<Map<String, Object>> trace = new ArrayList<>();
        Map<String, Object> start = routeEvent("ROUTING_START", "stage", stage);
        start.put("routingMode", routingMode);
        trace.add(start);
        return trace;
    }

    /**
     * 把命中分组、说明和路由过程合并为选择结果。
     *
     * @param group 当前实验分组的配置
     * @param reason 本组被选中或跳过的原因
     * @param routeTrace 用于追加本阶段路由过程的轨迹列表
     * @return 可继续传给组执行逻辑的选择对象
     */
    private RouteChoice routeChoice(RuleExperimentGroup group, String reason,
                                    List<Map<String, Object>> routeTrace) {
        List<Map<String, Object>> trace = new ArrayList<>(routeTrace);
        Map<String, Object> selected = routeEvent("GROUP_SELECTED", "reason", reason);
        selected.put("groupCode", group == null ? null : group.getGroupCode());
        selected.put("groupType", group == null ? null : group.getGroupType());
        trace.add(selected);
        return new RouteChoice(group, reason, trace);
    }

    /**
     * 为分流过程建立单条结构化追踪事件。
     *
     * @param type 分流事件类型
     * @param key 本次记录的属性名
     * @param value 该属性的实际取值
     * @return 带事件类别及对应属性的映射
     */
    private Map<String, Object> routeEvent(String type, String key, Object value) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("type", type);
        event.put(key, value);
        return event;
    }

    /**
     * 已准备的路由条件，分组对应编译表达式，计算时绑定相同来源的函数。
     *
     * @param expressions 按组索引的条件表达式
     * @param functions 解析规则时可用的函数元数据
     */
    private record RouteConditions(Map<RuleExperimentGroup, String> expressions, List<RuleFunction> functions) { }

    /**
     * 从实验组配置中解析可视化条件。
     *
     * @param group 当前实验分组的配置
     * @return 可用于分析的条件对象，无可用配置时为空
     */
    private JSONObject visualCondition(RuleExperimentGroup group) {
        try {
            JSONObject tree = JSON.parseObject(group.getConditionConfig());
            if (tree == null) throw new IllegalArgumentException();
            return tree;
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException("分组 " + group.getGroupCode() + " 的条件结构无效", invalid);
        }
    }

    /**
     * 选择用于分流求值的结构化条件节点。
     *
     * @param group 当前实验分组的配置
     * @return 当前分组的路由条件树
     */
    private Map<String, Object> routeConditionNode(RuleExperimentGroup group) {
        if (hasText(group.getConditionConfig())) return Map.of("conditionConfig", visualCondition(group));
        return hasText(group.getConditionExpression()) ? Map.of("conditionExpression", group.getConditionExpression()) : Map.of();
    }

    /**
     * 为一批分组准备条件表达式及执行依赖，避免判定时重复解析。
     *
     * @param experiment 分流实验配置
     * @param groups 本次实验涉及的分组配置
     * @return 条件表达式与运行所需函数
     */
    private RouteConditions prepareRouteConditions(RuleExperiment experiment, List<RuleExperimentGroup> groups) {
        Map<RuleExperimentGroup, JSONObject> trees = new LinkedHashMap<>();
        Set<Long> functionIds = new LinkedHashSet<>();
        boolean needsFieldCatalog = false;
        for (RuleExperimentGroup group : groups) {
            String mode = GROUP_TEST.equals(group.getGroupType()) ? experiment.getTestRoutingMode() : experiment.getRoutingMode();
            if (!isActive(group) || !ROUTING_CONDITION.equals(mode)) continue;
            if (!hasText(group.getConditionConfig())) {
                if (!hasText(group.getConditionExpression()) && (GROUP_TEST.equals(group.getGroupType())
                        || !hasText(experiment.getConditionRuleCode()) || hasInlineConditionGroups(productionGroups(groups)))) {
                    throw new IllegalArgumentException("分组 " + group.getGroupCode() + " 缺少命中条件或兜底标记");
                }
                continue;
            }
            JSONObject tree = visualCondition(group);
            if (Boolean.TRUE.equals(tree.getBoolean("fallback"))) continue;
            trees.put(group, tree);
            needsFieldCatalog |= group.getConditionConfig().contains("\"_varId\"");
            for (var ref : OperandDependencyCollector.collectReferences(tree)) {
                if (ref.getVersionId() != null) continue;
                if ("FUNCTION".equals(ref.getRefType())) functionIds.add(ref.getRefId());
                else needsFieldCatalog = true;
            }
        }
        if (trees.isEmpty()) return new RouteConditions(Map.of(), List.of());
        Long projectId = experiment.getProjectId();
        List<RuleFunction> available = functionIds.isEmpty() ? List.of() : ruleFunctionService.listByProject(projectId);
        List<RuleFunction> direct = available.stream().filter(f -> functionIds.contains(f.getId())).toList();
        // SCRIPT 方法可以继续调用当前项目可见的其它方法，沿用规则执行的函数作用域。
        List<RuleFunction> functions = direct.stream().anyMatch(f -> "SCRIPT".equals(f.getImplType())) ? available : direct;
        var metadata = ruleFunctionService.compileMetadata(functions);
        VarContext context = needsFieldCatalog ? compileService.buildVarContext(projectId, metadata)
                : metadata.context(Map.of(), Map.of());
        Map<RuleExperimentGroup, String> expressions = new java.util.IdentityHashMap<>();
        trees.forEach((group, tree) -> {
            try {
                if (resourceVersions != null) resourceVersions.validate(tree, projectId);
                expressions.put(group, ConditionCompiler.compileRequired(tree, context));
            } catch (RuntimeException error) {
                throw new IllegalArgumentException("分组 " + group.getGroupCode() + "：" + error.getMessage(), error);
            }
        });
        return new RouteConditions(expressions, functions);
    }

    /**
     * 用已绑定参数计算分流条件并记录判定过程。
     *
     * @param group 当前实验分组的配置
     * @param params 按原始字段名提供的执行参数
     * @param routeTrace 用于追加本阶段路由过程的轨迹列表
     * @param conditions 预先准备的路由表达式及依赖函数
     * @return 当前组的路由条件成立时为 true
     */
    private boolean matchesConditionGroup(RuleExperimentGroup group, Map<String, Object> params,
                                          List<Map<String, Object>> routeTrace, RouteConditions conditions) {
        String expression = conditions.expressions().getOrDefault(group, group.getConditionExpression());
        if (!hasText(expression)) return true;
        RuleResult result;
        if (conditions.functions().isEmpty() || !conditions.expressions().containsKey(group)) {
            result = qlExpressEngine.execute(expression, params, true);
        } else {
            try (var ignored = RuntimeContextBridge.currentContext().bindFunctions(
                    functionRegistrar.prepareFunctions(conditions.functions(), qlExpressEngine.getRunner()))) {
                result = qlExpressEngine.execute(functionRegistrar.buildScriptFunctionPrefix(conditions.functions()) + expression, params, true);
            }
        }
        Object value = result.getResult();
        boolean matched = result.isSuccess() && Boolean.TRUE.equals(value);
        if (!GROUP_TEST.equals(group.getGroupType())) {
            com.hengshucredit.rule.server.ruletest.TestRunBindings.routeCondition(
                    group.getId(),group.getGroupName(),result.isSuccess() ? value : null);
        }
        if (routeTrace != null) {
            Map<String, Object> condition = routeEvent("CONDITION_EVALUATED", "groupCode", group.getGroupCode());
            condition.put("expression", expression);
            condition.put("matched", matched);
            condition.put("result", value);
            condition.put("trace", result.getTraces());
            condition.put("errorMessage", result.getErrorMessage());
            routeTrace.add(condition);
        }
        if (!result.isSuccess()) throw new RoutingFailure("分组 " + group.getGroupCode() + " 条件执行失败：" + result.getErrorMessage());
        return matched;
    }

    /**
     * 按实验、分组、请求键和配置摘要核对既有测试执行。
     *
     * @param experimentId 分流实验主键
     * @param groupId 实验组主键
     * @param requestKey 分流或幂等使用的请求键
     * @param configDigest 当前实验配置的指纹
     * @return 同一配置和请求下已执行该测试组时为 true
     */
    private boolean hasExecutedTestGroup(Long experimentId, Long groupId, String requestKey,
                                         String configDigest) {
        if (!hasText(requestKey)) {
            return false;
        }
        return executionLogMapper.selectCount(new LambdaQueryWrapper<RuleExperimentExecutionLog>()
                .eq(RuleExperimentExecutionLog::getExperimentId, experimentId)
                .eq(RuleExperimentExecutionLog::getGroupId, groupId)
                .eq(RuleExperimentExecutionLog::getRequestKey, requestKey)
                .eq(RuleExperimentExecutionLog::getConfigDigest, configDigest)
                .eq(RuleExperimentExecutionLog::getStage, "TEST")) > 0;
    }

    /**
     * 在实验所属范围内按规则编码查找可执行发布记录。
     *
     * @param experiment 分流实验配置
     * @param ruleCode 规则原始编码
     * @return 符合实验访问范围的已发布规则
     */
    private RulePublished findPublishedRule(RuleExperiment experiment, String ruleCode) {
        if (!hasText(ruleCode)) {
            throw new IllegalArgumentException("实验组缺少规则编码");
        }
        LambdaQueryWrapper<RulePublished> wrapper = new LambdaQueryWrapper<RulePublished>()
                .eq(RulePublished::getRuleCode, ruleCode)
                .eq(RulePublished::getStatus, 1);
        RulePublished published = publishedMapper.selectOne(wrapper);
        if (published == null) {
            throw new IllegalArgumentException("已发布规则不存在或未启用: " + ruleCode);
        }
        ensurePublishedRuleAvailable(experiment, published);
        return published;
    }

    /**
     * 根据实验组的规则主键和版本模式读取实际发布快照。
     *
     * @param experiment 分流实验配置
     * @param group 当前实验分组的配置
     * @return 组绑定的业务版本或当前线上版本
     */
    private RulePublished findPublishedRule(RuleExperiment experiment, RuleExperimentGroup group) {
        if (group == null) {
            throw new IllegalArgumentException("实验组不能为空");
        }
        validateGroupVersion(group);
        if (group.getRuleId() == null) {
            return findPublishedRule(experiment, group.getRuleCode());
        }
        LambdaQueryWrapper<RulePublished> wrapper = new LambdaQueryWrapper<RulePublished>()
                .eq(RulePublished::getDefinitionId, group.getRuleId())
                .eq(RulePublished::getStatus, 1);
        RulePublished published = publishedMapper.selectOne(wrapper);
        if (published == null) {
            throw new IllegalArgumentException("已发布规则不存在或未启用: " + group.getRuleId());
        }
        ensurePublishedRuleAvailable(experiment, published);
        return "FIXED".equals(group.getVersionMode()) ? versionBindings.resolvePublished(published, group.getVersionBindingId()) : published;
    }

    /**
     * 检查实验归属与发布规则可用范围，未发布或不可访问时拒绝执行。
     *
     * @param experiment 分流实验配置
     * @param published 已发布规则及其执行内容
     */
    private void ensurePublishedRuleAvailable(RuleExperiment experiment, RulePublished published) {
        if (definitionService == null || definitionService.isDefinitionAvailableInProject(
                published.getDefinitionId(), experiment.getProjectId() == null ? Long.valueOf(0) : experiment.getProjectId())) {
            return;
        }
        throw new IllegalArgumentException("规则不属于当前项目或未关联到当前项目: " + published.getDefinitionId());
    }

    /**
     * 同步分组的规则主键及当前展示编码，并核对规则在实验范围内可用。
     *
     * @param experiment 分流实验配置
     * @param group 当前实验分组的配置
     */
    private void syncGroupRuleReference(RuleExperiment experiment, RuleExperimentGroup group) {
        RuleDefinition definition;
        if (group.getRuleId() != null) {
            definition = definitionService.getById(group.getRuleId());
        } else if (hasText(group.getRuleCode())) {
            definition = definitionService.getOne(new LambdaQueryWrapper<RuleDefinition>()
                    .eq(RuleDefinition::getRuleCode, group.getRuleCode()), false);
        } else {
            throw new IllegalArgumentException("实验组缺少执行规则");
        }
        if (definition == null || !Integer.valueOf(1).equals(definition.getStatus())) {
            throw new IllegalArgumentException("规则不存在或未启用: "
                    + (group.getRuleId() == null ? group.getRuleCode() : group.getRuleId()));
        }
        if (!definitionService.isDefinitionAvailableInProject(definition.getId(),
                experiment.getProjectId() == null ? Long.valueOf(0) : experiment.getProjectId())) {
            throw new IllegalArgumentException("规则不属于当前项目或未关联到当前项目: " + definition.getId());
        }
        group.setRuleId(definition.getId());
        group.setRuleCode(definition.getRuleCode());
        validateGroupVersion(group);
    }

    /**
     * 规范规则版本模式，固定版本必须提供匹配的业务版本绑定。
     *
     * @param group 当前实验分组的配置
     */
    public void validateGroupVersion(RuleExperimentGroup group) {
        if (group.getVersionMode() == null) group.setVersionMode("LATEST");
        if ("LATEST".equals(group.getVersionMode())) {
            if (group.getVersionBindingId() != null) throw new IllegalArgumentException("最新版策略不能携带固定版本 ID");
        } else if ("FIXED".equals(group.getVersionMode())) {
            if (group.getRuleId() == null || group.getVersionBindingId() == null) throw new IllegalArgumentException("请选择实验组的规则和指定版本");
            var version = versionBindings.resolveSnapshot(group.getRuleId(), group.getVersionBindingId());
            if (version.getArtifactId() == null || version.getRevisionId() == null) throw new IllegalArgumentException("实验组指定规则版本缺少执行制品");
        } else throw new IllegalArgumentException("未知实验组规则版本策略");
    }

    /**
     * 审批预检与执行共用相同分流约束。
     *
     * @param experiment 分流实验配置
     */
    public void validateExperiment(RuleExperiment experiment) {
        compileRoutes(experiment);
    }

    private RouteConditions compileRoutes(RuleExperiment experiment) {
        validatedRequestKey(experiment);
        List<RuleExperimentGroup> groups = experiment.getGroups() == null
                ? Collections.emptyList()
                : experiment.getGroups();
        validateRuntimeGroups(experiment, groups);
        validateGlobalRules(experiment, groups);
        return prepareRouteConditions(experiment, groups);
    }

    /** 编译预览仅展示路由和绑定结果，不返回被引用规则的脚本。 */
    public record CompiledGroup(String groupCode, String groupType, Long ruleId, Integer ruleVersion,
                                BigDecimal ratio, boolean fallback, String expression) {}

    /** 使用审批和运行时相同的条件编译器，核对每个启用组实际可用的已发布规则，不执行或保存实验。 */
    public List<CompiledGroup> compileExperiment(RuleExperiment experiment) {
        Long projectId = experiment.getProjectId();
        consoleProjects.requirePermission("experiment:view", projectId);
        consoleProjects.requirePermission(experiment.getId() == null ? "experiment:create" : "experiment:edit", projectId);
        consoleProjects.requirePermission("rule:view", projectId);
        if (!ROUTING_RATIO.equals(experiment.getRoutingMode()) && !ROUTING_CONDITION.equals(experiment.getRoutingMode())
                || !ROUTING_RATIO.equals(experiment.getTestRoutingMode()) && !ROUTING_CONDITION.equals(experiment.getTestRoutingMode())) {
            throw new IllegalArgumentException("请选择有效的生产和测试分流方式");
        }
        Set<String> codes = new LinkedHashSet<>();
        if (experiment.getGroups() == null) throw new IllegalArgumentException("请配置实验组");
        for (RuleExperimentGroup group : experiment.getGroups()) {
            if (group == null || !hasText(group.getGroupCode()) || !codes.add(group.getGroupCode()))
                throw new IllegalArgumentException("实验组编码不能为空或重复");
            if (!GROUP_CHAMPION.equals(group.getGroupType()) && !GROUP_CHALLENGER.equals(group.getGroupType())
                    && !GROUP_TEST.equals(group.getGroupType())) throw new IllegalArgumentException("实验组类型无效");
            if (group.getRuleId() == null || group.getRuleId() <= 0)
                throw new IllegalArgumentException("分组 " + group.getGroupCode() + " 缺少执行规则");
        }
        fieldValidationService.normalizeExperimentConfiguration(projectId, experiment.getInputValidationConfig());
        RouteConditions conditions = compileRoutes(experiment);
        testConditionRule(experiment);
        List<CompiledGroup> plan = new ArrayList<>();
        for (RuleExperimentGroup group : experiment.getGroups()) {
            if (!isActive(group)) continue;
            RulePublished rule = findPublishedRule(experiment, group);
            String mode = GROUP_TEST.equals(group.getGroupType()) ? experiment.getTestRoutingMode() : experiment.getRoutingMode();
            boolean ratio = ROUTING_RATIO.equals(mode);
            boolean fallback = !ratio && isFallbackGroup(group);
            String expression = ratio || fallback ? null : conditions.expressions().getOrDefault(group, group.getConditionExpression());
            if (hasText(expression)) {
                try {
                    qlExpressEngine.getRunner().parseToSerializableCache(expression);
                } catch (RuntimeException invalid) {
                    throw new IllegalArgumentException("分组 " + group.getGroupCode() + " 条件表达式编译失败", invalid);
                }
            }
            plan.add(new CompiledGroup(group.getGroupCode(), group.getGroupType(), rule.getDefinitionId(),
                    rule.getVersion(), ratio ? group.getTrafficRatio() : null, fallback, expression));
        }
        return plan;
    }

    /**
     * 核验实际参与生产和对照的分组配置，检查路由模式、权重及兜底约束。
     *
     * @param experiment 分流实验配置
     * @param groups 本次实验涉及的分组配置
     */
    private void validateRuntimeGroups(RuleExperiment experiment, List<RuleExperimentGroup> groups) {
        if (experiment.getRoutingErrorPolicy() != null && !Set.of("FALLBACK", "PAUSE").contains(experiment.getRoutingErrorPolicy()))
            throw new IllegalArgumentException("分流异常策略必须选择执行兜底组或等待修复");
        for (RuleExperimentGroup group : groups) {
            BigDecimal ratio = group == null ? null : group.getTrafficRatio();
            if (ratio != null && (ratio.signum() < 0 || ratio.compareTo(ONE_HUNDRED) > 0 || ratio.stripTrailingZeros().scale() > 2))
                throw new IllegalArgumentException("分流比例必须在0%至100%之间，最多保留两位小数（0.01%）");
        }
        if (championGroup(groups) == null) {
            throw new IllegalArgumentException("分流实验必须且只能配置一组冠军组");
        }
        int championCount = activeGroups(groups, GROUP_CHAMPION).size();
        if (championCount != 1) {
            throw new IllegalArgumentException("分流实验必须且只能配置一组冠军组");
        }
        if (ROUTING_RATIO.equals(experiment.getRoutingMode())) {
            BigDecimal total = BigDecimal.ZERO;
            for (RuleExperimentGroup group : productionGroups(groups)) {
                total = total.add(group.getTrafficRatio() == null ? BigDecimal.ZERO : group.getTrafficRatio());
            }
            if (total.compareTo(ONE_HUNDRED) != 0) {
                throw new IllegalArgumentException("冠军组和挑战组分流比例之和必须为100%");
            }
        }
        if (ROUTING_CONDITION.equals(experiment.getRoutingMode())
                && !hasText(experiment.getConditionRuleCode())
                && hasInlineConditionGroups(productionGroups(groups))
                && !hasFallbackGroup(productionGroups(groups))) {
            throw new IllegalArgumentException("冠军挑战条件分流必须配置兜底动作");
        }

        List<RuleExperimentGroup> testGroups = activeGroups(groups, GROUP_TEST);
        if (ROUTING_RATIO.equals(experiment.getTestRoutingMode()) && !testGroups.isEmpty()) {
            BigDecimal total = BigDecimal.ZERO;
            for (RuleExperimentGroup group : testGroups) {
                total = total.add(group.getTrafficRatio() == null ? BigDecimal.ZERO : group.getTrafficRatio());
            }
            if (total.compareTo(ONE_HUNDRED) != 0) {
                throw new IllegalArgumentException("测试组分流比例之和必须为100%");
            }
        }
        if (ROUTING_CONDITION.equals(experiment.getTestRoutingMode())
                && hasVisualConditionGroups(testGroups)
                && !hasFallbackGroup(testGroups)) {
            throw new IllegalArgumentException("测试组条件分流必须配置兜底动作");
        }
    }

    /**
     * 对全局实验检查组内引用的规则是否同样适用于全局。
     *
     * @param experiment 分流实验配置
     * @param groups 本次实验涉及的分组配置
     */
    private void validateGlobalRules(RuleExperiment experiment, List<RuleExperimentGroup> groups) {
        if (experiment.getProjectId() != null && experiment.getProjectId() != 0) return;
        Set<Long> requiredIds = new LinkedHashSet<>();
        Set<String> requiredCodes = new LinkedHashSet<>();
        if (hasText(experiment.getConditionRuleCode())) requiredCodes.add(experiment.getConditionRuleCode());
        for (var group : groups) {
            if (group.getRuleId() != null) requiredIds.add(group.getRuleId());
            else if (hasText(group.getRuleCode())) requiredCodes.add(group.getRuleCode());
            else throw new IllegalArgumentException("实验组缺少执行规则");
        }
        var query = new LambdaQueryWrapper<RulePublished>()
                .select(RulePublished::getDefinitionId, RulePublished::getRuleCode)
                .eq(RulePublished::getStatus, 1)
                .inSql(RulePublished::getDefinitionId, RulePublishedMapper.GLOBAL_DEFINITION)
                .and(w -> {
                    if (!requiredIds.isEmpty()) w.in(RulePublished::getDefinitionId, requiredIds);
                    if (!requiredCodes.isEmpty()) w.or().in(RulePublished::getRuleCode, requiredCodes);
                });
        // 在计算任何分流条件之前一次核对整份配置，避免测试组或兜底策略把越权当作普通分流失败。
        for (var published : publishedMapper.selectList(query)) {
            requiredIds.remove(published.getDefinitionId());
            requiredCodes.remove(published.getRuleCode());
        }
        if (!requiredIds.isEmpty() || !requiredCodes.isEmpty())
            throw new IllegalArgumentException("全局实验的分组规则和条件规则必须是已发布的全局规则");
    }

    /**
     * 选出参加主决策路由的生产组。
     *
     * @param groups 本次实验涉及的分组配置
     * @return 可参加分流的冠军和挑战组
     */
    private List<RuleExperimentGroup> productionGroups(List<RuleExperimentGroup> groups) {
        List<RuleExperimentGroup> result = new ArrayList<>();
        for (RuleExperimentGroup group : groups) {
            if (isActive(group) && (GROUP_CHAMPION.equals(group.getGroupType()) || GROUP_CHALLENGER.equals(group.getGroupType()))) {
                result.add(group);
            }
        }
        result.sort(groupComparator());
        return result;
    }

    /**
     * 检查分组是否声明内联条件表达式。
     *
     * @param groups 本次实验涉及的分组配置
     * @return 存在需直接求值的条件组时为 true
     */
    private boolean hasInlineConditionGroups(List<RuleExperimentGroup> groups) {
        for (RuleExperimentGroup group : groups) {
            if (hasText(group.getConditionConfig()) || hasText(group.getConditionExpression())) {
                return true;
            }
        }
        return false;
    }

    /**
     * 检查分组中是否有可视化条件配置。
     *
     * @param groups 本次实验涉及的分组配置
     * @return 存在结构化条件组时为 true
     */
    private boolean hasVisualConditionGroups(List<RuleExperimentGroup> groups) {
        for (RuleExperimentGroup group : groups) {
            if (hasText(group.getConditionConfig())) {
                return true;
            }
        }
        return false;
    }

    /**
     * 检查是否显式设置了异常或未命中的备用组。
     *
     * @param groups 本次实验涉及的分组配置
     * @return 存在兜底组时为 true
     */
    private boolean hasFallbackGroup(List<RuleExperimentGroup> groups) {
        for (RuleExperimentGroup group : groups) {
            if (isFallbackGroup(group)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 按分组类型筛选启用项，并使用配置顺序排列。
     *
     * @param groups 本次实验涉及的分组配置
     * @param groupType 冠军、挑战或测试组类型
     * @return 可参加对应阶段的实验组列表
     */
    private List<RuleExperimentGroup> activeGroups(List<RuleExperimentGroup> groups, String groupType) {
        List<RuleExperimentGroup> result = new ArrayList<>();
        for (RuleExperimentGroup group : groups) {
            if (isActive(group) && groupType.equals(group.getGroupType())) {
                result.add(group);
            }
        }
        result.sort(groupComparator());
        return result;
    }

    /**
     * 在启用的冠军组中选择配置顺序最早的一项。
     *
     * @param groups 本次实验涉及的分组配置
     * @return 首个冠军组，未配置时为空
     */
    private RuleExperimentGroup championGroup(List<RuleExperimentGroup> groups) {
        List<RuleExperimentGroup> champions = activeGroups(groups, GROUP_CHAMPION);
        return champions.isEmpty() ? null : champions.get(0);
    }

    /**
     * 定义分组选择时使用的顺序，未设置顺序的组按零处理。
     *
     * @return 按 sortOrder 升序的比较器
     */
    private Comparator<RuleExperimentGroup> groupComparator() {
        return Comparator.comparing(g -> g.getSortOrder() == null ? 0 : g.getSortOrder());
    }

    /**
     * 判断分组能否参与执行，兼容没有状态值的历史配置。
     *
     * @param group 当前实验分组的配置
     * @return 组存在且状态为空或为 1 时为 true
     */
    private boolean isActive(RuleExperimentGroup group) {
        return group != null && (group.getStatus() == null || group.getStatus() == 1);
    }

    /**
     * 使用条件规则的分流值定位匹配的生产组。
     *
     * @param groups 本次实验涉及的分组配置
     * @param routeValue 条件规则返回的分组标识
     * @return 命中的分组，无有效值或未匹配时为空
     */
    private RuleExperimentGroup findGroupByRouteValue(List<RuleExperimentGroup> groups, String routeValue) {
        if (!hasText(routeValue)) {
            return null;
        }
        for (RuleExperimentGroup group : groups) {
            if (routeValue.equals(group.getGroupCode()) || routeValue.equals(group.getConditionValue())) {
                return group;
            }
        }
        return null;
    }

    /**
     * 从条件规则的业务结果中提取路由目标。
     *
     * @param routeResult 作为路由条件的规则输出
     * @return 可用于选择实验组的编码
     */
    private String extractRouteGroupCode(Object routeResult) {
        if (routeResult instanceof Map) {
            Map<?, ?> map = (Map<?, ?>) routeResult;
            Object value = firstNonNull(map.get("groupCode"), map.get("routeGroup"), map.get("experimentGroup"), map.get("result"));
            return value == null ? null : String.valueOf(value);
        }
        return routeResult == null ? null : String.valueOf(routeResult);
    }

    /**
     * 用实验编码和请求键生成稳定百分比分桶，缺少请求键时尝试当前订单追踪号，仍无标识则随机选择。
     *
     * @param experimentCode 分流实验编码
     * @param requestKey 分流或幂等使用的请求键
     * @return 从 0 到 99.99 的分流位置
     */
    private BigDecimal routeBucket(String experimentCode, String requestKey) {
        if (!hasText(requestKey) && experimentStates != null) requestKey = experimentStates.activeTrace();
        if (!hasText(requestKey) && ProductionTestRecovery.current()!=null) requestKey = ProductionTestRecovery.current().traceId();
        if (!hasText(requestKey)) {
            return BigDecimal.valueOf(java.util.concurrent.ThreadLocalRandom.current().nextInt(10000), 2);
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("MD5");
            byte[] bytes = digest.digest((experimentCode + ":" + requestKey).getBytes(StandardCharsets.UTF_8));
            int value = 0;
            for (int i = 0; i < 4; i++) {
                value = (value << 8) | (bytes[i] & 0xff);
            }
            return preciseBucket(value);
        } catch (Exception e) {
            return preciseBucket((experimentCode + ":" + requestKey).hashCode());
        }
    }

    /**
     * 保留旧整数百分比桶，并在每个桶内进一步划分百分位。
     *
     * @param hash 实验和请求键组合得到的哈希值
     * @return 与原整数路由兼容的两位小数位置
     */
    private BigDecimal preciseBucket(int hash) {
        // 保留旧整数桶，仅细分桶内位置；整数百分比的既有命中不变。
        int whole = Math.floorMod(hash, 100);
        int fraction = Math.floorMod(Math.floorDiv(hash, 100), 100);
        return BigDecimal.valueOf(whole * 100L + fraction, 2);
    }

    /**
     * 按实验编码筛选当前处于启用状态的实验。
     *
     * @param experimentCode 分流实验编码
     * @return 可执行实验，未命中时为空
     */
    private RuleExperiment findEnabledExperiment(String experimentCode) {
        if (!hasText(experimentCode)) {
            return null;
        }
        return getOne(new LambdaQueryWrapper<RuleExperiment>()
                .eq(RuleExperiment::getExperimentCode, experimentCode)
                .eq(RuleExperiment::getStatus, 1));
    }

    /**
     * 按实验主键读取分组并保留配置顺序。
     *
     * @param experimentId 分流实验主键
     * @return 该实验下的分组定义
     */
    private List<RuleExperimentGroup> listGroups(Long experimentId) {
        if (experimentId == null) {
            return Collections.emptyList();
        }
        return groupMapper.selectList(new LambdaQueryWrapper<RuleExperimentGroup>()
                .eq(RuleExperimentGroup::getExperimentId, experimentId)
                .orderByAsc(RuleExperimentGroup::getSortOrder)
                .orderByAsc(RuleExperimentGroup::getId));
    }

    /**
     * 为批量查询的实验补齐对应的分组内容。
     *
     * @param experiments 当前页待补齐的实验实体
     */
    private void fillGroups(List<RuleExperiment> experiments) {
        if (experiments == null) {
            return;
        }
        for (RuleExperiment experiment : experiments) {
            experiment.setGroups(listGroups(experiment.getId()));
        }
    }

    /**
     * 在校验前为实验补齐默认路由方式、启停和测试互斥配置。
     *
     * @param experiment 分流实验配置
     */
    private void normalizeExperiment(RuleExperiment experiment) {
        if (!hasText(experiment.getRoutingMode())) {
            experiment.setRoutingMode(ROUTING_RATIO);
        }
        if (experiment.getStatus() == null) {
            experiment.setStatus(1);
        }
        if (experiment.getTestExclusive() == null) {
            experiment.setTestExclusive(1);
        }
        if (!hasText(experiment.getTestRoutingMode())) {
            experiment.setTestRoutingMode(ROUTING_CONDITION);
        }
    }

    /**
     * 在校验前统一分组的缺省状态、排序及相关路由属性。
     *
     * @param group 当前实验分组的配置
     */
    private void normalizeGroup(RuleExperimentGroup group) {
        if (group.getStatus() == null) {
            group.setStatus(1);
        }
        if (group.getInvokeExternalSource() == null) {
            group.setInvokeExternalSource(GROUP_TEST.equals(group.getGroupType()) ? 0 : 1);
        }
        if (group.getTrafficRatio() == null) {
            group.setTrafficRatio(BigDecimal.ZERO);
        }
        if (group.getSortOrder() == null) {
            group.setSortOrder(0);
        }
    }

    /**
     * 校验已配置的分流键为带 kind 的操作数，解析失败时避免在错误信息中回显业务数据。
     *
     * @param experiment 分流实验配置
     * @return 通过检查的操作数原文，未配置时保留空值
     */
    private static String validatedRequestKey(RuleExperiment experiment) {
        String value = experiment.getRequestKeyPath();
        if (value == null || value.isBlank()) return value;
        try {
            if (JSON.parse(value) instanceof JSONObject operand && operand.getString("kind") != null
                    && !operand.getString("kind").isBlank()) return value;
        } catch (com.alibaba.fastjson.JSONException invalid) {
            // 业务请求不回显可能含有样例值的原始 JSON。
        }
        throw new IllegalArgumentException("实验请求键必须为有效操作数，请在内容选择器中重新选择字段或表达式");
    }

    /**
     * 先取显式请求键，再计算配置的操作数，最后尝试请求号或订单号等常用字段。
     *
     * @param experiment 分流实验配置
     * @param request 本次分流参数、请求键和可选版本
     * @param params 按原始字段名提供的执行参数
     * @return 有效的分流键，没有可用标识时为空
     */
    private String resolveRequestKey(RuleExperiment experiment, RuleExperimentExecuteRequest request,
                                     Map<String, Object> params) {
        if (request != null && hasText(request.getRequestKey())) {
            return request.getRequestKey();
        }
        Object configured = hasText(experiment.getRequestKeyPath())
                ? OperandValueResolver.resolve(validatedRequestKey(experiment), params,
                referenceValues(experiment.getProjectId(), params), this::invokeOperandFunction)
                : null;
        if (configured != null && hasText(String.valueOf(configured))) {
            return String.valueOf(configured);
        }
        String[] fallbackPaths = {"requestId", "orderNo", "applyNo", "applicationNo", "loanNo"};
        for (String path : fallbackPaths) {
            Object value = readPath(params, path);
            if (value != null && hasText(String.valueOf(value))) {
                return String.valueOf(value);
            }
        }
        return null;
    }

    /**
     * 根据项目内的字段引用关系整理请求键表达式所需取值。
     *
     * @param projectId 当前业务所属项目主键
     * @param values 当前请求中已准备的字段
     * @return 按资源引用组织的可用字段值
     */
    private Map<String, Object> referenceValues(Long projectId, Map<String, Object> values) {
        if (variableService == null) return Collections.emptyMap();
        return OperandValueResolver.buildReferenceValues(
                variableService.buildRefScriptNameMap(projectId), values,
                variableService.buildRefConstantValueMap(projectId));
    }

    /**
     * 按函数标识与参数执行请求键表达式中的函数调用。
     *
     * @param functionId 函数定义主键
     * @param functionCode 函数原始编码
     * @param args 按函数签名排列的实参
     * @return 函数返回的操作数值
     */
    private Object invokeOperandFunction(Long functionId, String functionCode, List<Object> args) {
        return ruleFunctionService == null
                ? BuiltinFunctionInvoker.invoke(functionCode, args)
                : ruleFunctionService.invoke(functionId, args);
    }

    /**
     * 解析本次实验统一使用的请求时间，优先保留显式提交的时刻。
     *
     * @param request 本次分流参数、请求键和可选版本
     * @param params 按原始字段名提供的执行参数
     * @return 传入分组及名单匹配流程的时间
     */
    private LocalDateTime resolveRequestTime(RuleExperimentExecuteRequest request, Map<String, Object> params) {
        if (request != null && request.getRequestTime() != null) {
            return request.getRequestTime();
        }
        Object value = firstNonNull(readPath(params, "requestTime"), readPath(params, "applyTime"), readPath(params, "createTime"));
        if (value instanceof LocalDateTime) {
            return (LocalDateTime) value;
        }
        if (value != null && hasText(String.valueOf(value))) {
            String text = String.valueOf(value).replace('T', ' ');
            try {
                return LocalDateTime.parse(text, DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
            } catch (Exception ignored) {
                return LocalDateTime.now();
            }
        }
        return LocalDateTime.now();
    }

    /**
     * 逐段读取用于生成分流键或请求时间的字段路径。
     *
     * @param root 输入数据根节点
     * @param path 点分隔的目标路径
     * @return 路径对应的业务值，无匹配时为空
     */
    private Object readPath(Object root, String path) {
        if (root == null || !hasText(path)) {
            return null;
        }
        Object current = root;
        for (String part : path.split("\\.")) {
            if (current instanceof Map) {
                current = ((Map<?, ?>) current).get(part);
            } else {
                return null;
            }
        }
        return current;
    }

    /**
     * 按给定优先级检查候选业务值。
     *
     * @param values 按优先级排列的候选值
     * @return 首个非 null 值，全部缺失时为空
     */
    private Object firstNonNull(Object... values) {
        if (values == null) {
            return null;
        }
        for (Object value : values) {
            if (value != null) {
                return value;
            }
        }
        return null;
    }

    /**
     * 按原顺序选择首个有效文本并保留原值。
     *
     * @param values 按优先级排列的候选值
     * @return 首个非空白字符串，无可用文本时为空
     */
    private String firstNonBlank(String... values) {
        if (values == null) return null;
        for (String value : values) if (hasText(value)) return value;
        return null;
    }

    /**
     * 检查实验配置项或请求标识是否已实际填写。
     *
     * @param value 待检查的原始字段值
     * @return 存在非空白字符时为 true
     */
    private boolean hasText(String value) {
        return value != null && !value.trim().isEmpty();
    }

    /**
     * 按优先级选择第一个有效文本并清理首尾空白。
     *
     * @param values 按优先级排列的候选值
     * @return 清理后的首个可用文本，全部为空时返回 null
     */
    private String firstText(String... values) {
        for (String value : values) {
            if (hasText(value)) return value.trim();
        }
        return null;
    }

    /**
     * 从结构化条件读取兜底标记，无法解析的配置不视为兜底组。
     *
     * @param group 当前实验分组的配置
     * @return 已明确设置 fallback 为 true 时返回 true
     */
    private boolean isFallbackGroup(RuleExperimentGroup group) {
        if (group == null || !hasText(group.getConditionConfig())) {
            return false;
        }
        try {
            JSONObject json = JSON.parseObject(group.getConditionConfig());
            return Boolean.TRUE.equals(json.getBoolean("fallback"));
        } catch (Exception ignored) {
            return false;
        }
    }

    /**
     * 查看实验历史以供对照配置或发起恢复。
     *
     * @param experimentId 分流实验主键
     * @return 实验版本快照清单
     */
    public List<RuleExperimentVersion> listVersions(Long experimentId) {
        return experimentVersionMapper.selectList(new LambdaQueryWrapper<RuleExperimentVersion>()
                .eq(RuleExperimentVersion::getExperimentId, experimentId)
                .orderByDesc(RuleExperimentVersion::getVersion));
    }

    /**
     * 定位指定实验的历史配置。
     *
     * @param experimentId 分流实验主键
     * @param version 要查看或恢复的历史版本号
     * @return 对应历史版本，未命中时为空
     */
    public RuleExperimentVersion getVersion(Long experimentId, Integer version) {
        return experimentVersionMapper.selectOne(new LambdaQueryWrapper<RuleExperimentVersion>()
                .eq(RuleExperimentVersion::getExperimentId, experimentId)
                .eq(RuleExperimentVersion::getVersion, version));
    }

    /**
     * 同时比较实验定义与分组快照。
     *
     * @param experimentId 分流实验主键
     * @param leftVersion 比较基准版本号
     * @param rightVersion 待比较的版本号
     * @return 两个历史版本的配置差异
     */
    public Map<String, Object> compareVersions(Long experimentId, Integer leftVersion, Integer rightVersion) {
        RuleExperimentVersion left = getVersion(experimentId, leftVersion);
        RuleExperimentVersion right = getVersion(experimentId, rightVersion);
        if (left == null || right == null) {
            throw new IllegalArgumentException("Version not found");
        }
        Map<String, Object> result = new HashMap<>();
        result.put("left", left);
        result.put("right", right);
        result.put("experimentChanged", !sameText(left.getExperimentJson(), right.getExperimentJson()));
        result.put("groupsChanged", !sameText(left.getGroupsJson(), right.getGroupsJson()));
        return result;
    }

    /**
     * 从指定历史版本还原实验及其分组，保留版本变更历史。
     *
     * @param experimentId 分流实验主键
     * @param version 要查看或恢复的历史版本号
     */
    @Transactional
    public void rollbackToVersion(Long experimentId, Integer version) {
        RuleExperimentVersion snapshot = getVersion(experimentId, version);
        if (snapshot == null) {
            throw new IllegalArgumentException("Version not found");
        }
        RuleExperiment experiment = JSON.parseObject(snapshot.getExperimentJson(), RuleExperiment.class);
        experiment.setId(experimentId);
        if (experiment.getRoutingErrorPolicy() == null) experiment.setRoutingErrorPolicy("FALLBACK");
        experiment.setGroups(null);
        updateById(experiment);
        groupMapper.delete(new LambdaQueryWrapper<RuleExperimentGroup>()
                .eq(RuleExperimentGroup::getExperimentId, experimentId));
        List<RuleExperimentGroup> groups = JSON.parseArray(snapshot.getGroupsJson(), RuleExperimentGroup.class);
        if (groups != null) {
            for (RuleExperimentGroup group : groups) {
                group.setId(null);
                group.setExperimentId(experimentId);
                groupMapper.insert(group);
            }
        }
        saveVersionSnapshot(experimentId, "rollback to v" + version);
    }

    /**
     * 为当前实验和分组创建带变更说明的版本快照。
     *
     * @param experimentId 分流实验主键
     * @param changeLog 操作人提供的版本变更说明
     */
    private void saveVersionSnapshot(Long experimentId, String changeLog) {
        recordAppliedVersion(experimentId, null, changeLog, null);
    }

    /**
     * 审批生效时冻结配置和分组，允许复用指定业务号，仍为快照分配新序号。
     *
     * @param experimentId 分流实验主键
     * @param reusedVersion 需要复用的业务版本号
     * @param changeLog 操作人提供的版本变更说明
     * @param actor 已确认的控制台操作人标识
     * @return 本次写入使用的版本号
     */
    public int recordAppliedVersion(Long experimentId, Integer reusedVersion, String changeLog, String actor) {
        if (experimentId == null) throw new IllegalArgumentException("实验 ID 不能为空");
        RuleExperiment experiment = getById(experimentId);
        if (experiment == null) throw new IllegalArgumentException("实验不存在");
        int businessVersion = reusedVersion == null ? listVersions(experimentId).stream()
                .mapToInt(RuleExperimentVersion::getDisplayVersion).max().orElse(0) + 1 : reusedVersion;
        List<RuleExperimentGroup> groups = listGroups(experimentId);
        RuleExperimentVersion version = new RuleExperimentVersion();
        version.setExperimentId(experimentId);
        version.setVersion(nextVersion(experimentId));
        version.setBusinessVersion(businessVersion);
        version.setExperimentJson(JSON.toJSONString(experiment));
        version.setGroupsJson(JSON.toJSONString(groups));
        version.setChangeLog(changeLog);
        version.setPublishTime(LocalDateTime.now());
        version.setPublishBy(actor);
        if (experimentVersionMapper.insert(version) != 1) throw new IllegalStateException("实验版本写入失败");
        return businessVersion;
    }

    /**
     * 根据该实验已有快照序号计算下一个不可变序号。
     *
     * @param experimentId 分流实验主键
     * @return 可分配的新版本序号
     */
    private int nextVersion(Long experimentId) {
        List<RuleExperimentVersion> versions = listVersions(experimentId);
        if (versions == null || versions.isEmpty()) return 1;
        Integer current = versions.get(0).getVersion();
        return (current == null ? 0 : current) + 1;
    }

    /**
     * 比较两版实验配置文本，允许两侧为空。
     *
     * @param left 基准版本配置
     * @param right 待比较版本配置
     * @return 文本一致时为 true
     */
    private boolean sameText(String left, String right) {
        if (left == null) return right == null;
        return left.equals(right);
    }

    /** 路由结果包含执行所用取值和条件证据，确认后不依赖后续变更。 */
    private record ProductionRoute(SavedChoice choice,String requestKey,List<Map<String,Object>> frames) {}
    private record TestRoutes(List<SavedChoice> choices,List<RuleExperimentGroupResult> failures) {}

    /** 恢复只允许取已核验的同一个组，不按可变编码回查，不重新抽签、判断条件。 */
    private record SavedChoice(Long groupId,String reason,List<Map<String,Object>> trace,Map<String,Object> values) {
        static SavedChoice of(RouteChoice choice,Map<String,Object> values) {
            return new SavedChoice(choice.group.getId(),choice.reason,choice.routeTrace,values);
        }
        RouteChoice restore(List<RuleExperimentGroup> groups) {
            var group = groups.stream().filter(item -> groupId!=null && groupId.equals(item.getId())).findFirst()
                    .orElseThrow(() -> new IllegalStateException("已选实验组不在审批范围，禁止重新分流"));
            var choice = new RouteChoice(group,reason,trace);
            choice.values = values;
            return choice;
        }
    }

    /** 一次分流选择的目标组、命中理由及形成结论的轨迹。 */
    private static class RouteChoice {
        private final RuleExperimentGroup group;
        private Map<String,Object> values;
        private final String reason;
        private final List<Map<String, Object>> routeTrace;

        /**
         * 保留本次路由结论，供实际执行和分组日志共同使用。
         *
         * @param group 当前实验分组的配置
         * @param reason 本组被选中或跳过的原因
         * @param routeTrace 用于追加本阶段路由过程的轨迹列表
         */
        private RouteChoice(RuleExperimentGroup group, String reason,
                            List<Map<String, Object>> routeTrace) {
            this.group = group;
            this.reason = reason;
            this.routeTrace = routeTrace;
        }
    }
}
