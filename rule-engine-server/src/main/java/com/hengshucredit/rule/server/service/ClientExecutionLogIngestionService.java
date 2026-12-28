package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.core.trace.ServiceTrace;
import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.hengshucredit.rule.core.trace.TraceIdGenerator;
import com.hengshucredit.rule.model.entity.RuleDefinition;
import com.hengshucredit.rule.model.entity.RuleExecutionLog;
import com.hengshucredit.rule.model.entity.RuleProject;
import com.hengshucredit.rule.model.entity.RuleTraceRegistry;
import com.hengshucredit.rule.server.auth.ProjectAuthContext;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** HTTP 与 Kafka 共用的客户端诊断日志边界。登记、日志和计费在同一数据库事务中提交。 */
@Service
public class ClientExecutionLogIngestionService {
    @jakarta.annotation.Resource private com.hengshucredit.rule.server.billing.BillingExecution billingExecution;

    @Resource
    private RuleExecutionLogService logService;
    @Resource
    private RuleBillingService billingService;
    @Resource
    private RuleTraceRegistryService traceRegistryService;
    @Resource
    private RuleProjectService projectService;

    /**
     * 接收通过HTTP上报的执行日志，使用本次请求核验的项目身份。
     *
     * @param logs 日志
     * @param authContext 本次操作的项目鉴权上下文
     * @return 本次去重后新接收的日志条数
     */
    @Transactional
    public int ingestHttp(List<RuleExecutionLog> logs, ProjectAuthContext authContext) {
        if (logs == null || logs.isEmpty()) return 0;
        if (authContext == null || (!authContext.isGlobalAccess() && authContext.getProjectId() == null)) {
            throw invalid(401, "Unauthorized project token");
        }
        return ingest(logs, authContext, false);
    }

    /**
     * 接收Kafka执行日志，使用消息主题绑定的项目范围。
     *
     * @param log 记录执行身份、输入输出及耗时的日志
     * @param projectId 业务所属项目的主键
     * @return 本次去重后新接收的日志条数
     */
    @Transactional
    public int ingestKafka(RuleExecutionLog log, Long projectId) {
        RuleProject project = projectService.getById(projectId);
        if (project == null || !Integer.valueOf(1).equals(project.getStatus())) {
            throw invalid(403, "Kafka log project is not available");
        }
        if (log == null || !hasText(log.getTraceId())) {
            throw invalid(400, "Kafka log requires a traceId");
        }
        // 项目来自管理员配置的 topic 绑定，不接受载荷中的鉴权凭据归因。
        ProjectAuthContext scope = ProjectAuthContext.temporary(projectId, project.getProjectCode(),
                null, null, null, null, null, null);
        return ingest(List.of(log), scope, true);
    }

    /**
     * 统一校验日志归属并在同一事务登记追踪、日志与计费。供 {@code ingestHttp} 使用。
     *
     * @param logs 日志
     * @param auth 已核验的调用身份、项目范围和凭据归属
     * @param kafka 是否来自Kafka上报
     * @return 本次去重后新接收的日志条数
     */
    private int ingest(List<RuleExecutionLog> logs, ProjectAuthContext auth, boolean kafka) {
        List<RuleExecutionLog> scoped = new ArrayList<>();
        Map<String, RuleTraceRegistry> traces = new LinkedHashMap<>();
        Map<String, Map<String, RuleTraceRegistry>> trees = new LinkedHashMap<>();
        var billing = billingExecution == null ? null : billingExecution.syncScope(auth.getAuthId(), auth.getProjectId());
        for (RuleExecutionLog log : logs) {
            if (log == null) continue;
            RuleDefinition rule = resolveRule(log.getRuleCode(), null, auth.getProjectId(), auth.isGlobalAccess());
            Long traceProjectId = auth.isGlobalAccess() ? rule.getProjectId() : auth.getProjectId();
            if (!kafka && !auth.isGlobalAccess() && hasText(log.getProjectCode())
                    && !Objects.equals(log.getProjectCode(), auth.getProjectCode())) {
                throw invalid(403, "Project token does not match log project");
            }
            if (billing != null && billing.route(traceProjectId == null ? 0 : traceProjectId, rule.getId())
                    != com.hengshucredit.rule.server.billing.BillingSyncScope.Route.LOCAL)
                throw invalid(403,"受控规则只能由服务端执行及记账");
            sanitize(log, auth, rule, traceProjectId);
            Map<String, RuleTraceRegistry> tree = new LinkedHashMap<>();
            try {
                collectTraces(log, rule, traceProjectId, auth.isGlobalAccess(), tree);
            } catch (ClientLogValidationException e) {
                throw e;
            } catch (com.alibaba.fastjson.JSONException | IllegalArgumentException | ClassCastException e) {
                throw invalid(400, "客户端 traceInfo 格式无效");
            }
            for (RuleTraceRegistry trace : tree.values()) {
                RuleTraceRegistry previous = traces.putIfAbsent(trace.getTraceId(), trace);
                if (previous != null && !RuleTraceRegistryService.sameIdentity(previous, trace)) {
                    throw invalid(409, "客户端 traceId 在同一批次中关联了不同资源");
                }
            }
            if (hasText(log.getTraceId())) {
                Map<String, RuleTraceRegistry> previous = trees.putIfAbsent(log.getTraceId(), tree);
                if (previous != null && !previous.keySet().equals(tree.keySet())) {
                    throw invalid(409, "同一客户端 traceId 的追踪树不能在重投时新增或删除节点");
                }
            }
            scoped.add(log);
        }
        // 先按一致顺序登记入口，重复入口只校验已存在子节点，不产生游离的追踪登记。
        Map<String, Boolean> inserted = new LinkedHashMap<>();
        trees.keySet().stream().sorted().forEach(id ->
                inserted.put(id, traceRegistryService.registerClientTrace(traces.get(id))));
        for (Map.Entry<String, Map<String, RuleTraceRegistry>> tree : trees.entrySet()) {
            boolean freshRoot = Boolean.TRUE.equals(inserted.get(tree.getKey()));
            tree.getValue().values().stream().filter(trace -> !trace.getTraceId().equals(tree.getKey()))
                    .sorted(Comparator.comparing(RuleTraceRegistry::getTraceId)).forEach(trace -> {
                        if (freshRoot) traceRegistryService.registerClientTrace(trace);
                        else traceRegistryService.validateClientTrace(trace);
                    });
        }
        List<RuleExecutionLog> fresh = new ArrayList<>();
        for (RuleExecutionLog log : scoped) {
            if (!hasText(log.getTraceId()) || Boolean.TRUE.equals(inserted.remove(log.getTraceId()))) fresh.add(log);
        }
        // 重投不覆盖首次接收的 HTTP 鉴权归因，也不再次计费。
        logService.saveLogicalBatch(fresh);
        for (RuleExecutionLog log : fresh) billingService.recordEngineExecutionLog(log, auth);
        for (var entry : fresh) {
            ServiceTrace.event("sdk_receipt", "INFO", "protocol", kafka ? "kafka" : "http",
                    "root_trace_id", entry.getTraceId(), "project_id", entry.getExecutionProjectId(),
                    "success", Integer.valueOf(1).equals(entry.getSuccess()));
        }
        return fresh.size();
    }

    /**
     * 清理客户端不应自行指定的日志信息。供 {@code ingest} 使用。
     *
     * @param log 记录执行身份、输入输出及耗时的日志
     * @param auth 已核验的调用身份、项目范围和凭据归属
     * @param rule 规则的基本信息和项目归属
     * @param projectId 已核验的调用项目，全局鉴权下为规则实际归属
     */
    private void sanitize(RuleExecutionLog log, ProjectAuthContext auth, RuleDefinition rule, Long projectId) {
        log.setActorUserId(null);
        log.setId(null);
        log.setCreateTime(null);
        log.setProjectCode(auth.isGlobalAccess() && rule != null ? rule.getProjectCode() : auth.getProjectCode());
        log.setSource("CLIENT");
        // 与追踪登记使用相同的可信身份，绝不沿用客户端声明的 ID。
        log.setRootRuleId(rule.getId());
        log.setExecutionProjectId(projectId);
        log.setStartedAt(null);
        log.setHistoryFields(null);
        log.setAuthId(auth.getAuthId());
        log.setAuthCode(auth.getAuthCode());
        log.setAuthType(auth.getAuthType());
        log.setTokenId(auth.getTokenId());
        log.setTokenCode(auth.getTokenCode());
        log.setAuthPhase(auth.getAuthPhase());
        // 保留 SDK 实际执行的版本快照，仅缺失时沿用已有补全策略。
        logService.applyPublishedAttribution(log, log.getProjectCode());
    }

    /**
     * 根据已授权的执行范围定位上报规则。供 {@code ingest} 使用。
     *
     * @param ruleCode 规则调用编码
     * @param ruleId 规则主键
     * @param projectId 业务所属项目的主键
     * @param globalAccess 是否全局访问
     * @return 规则定义及所属项目信息
     */
    private RuleDefinition resolveRule(String ruleCode, Long ruleId, Long projectId, boolean globalAccess) {
        if (!hasText(ruleCode) || (!globalAccess && !billingService.isRuleAccessible(projectId, ruleCode))
                || (globalAccess && !billingService.isRuleAccessibleGlobally(ruleCode))) {
            throw invalid(403, "Rule is not available to authenticated project");
        }
        RuleDefinition rule = globalAccess
                ? billingService.findDefinitionByRuleCodeGlobally(ruleCode)
                : billingService.findDefinitionByRuleCode(ruleCode, projectId);
        if (rule == null || (ruleId != null && !ruleId.equals(rule.getId()))) {
            throw invalid(403, "Client trace rule identity does not match the available rule");
        }
        return rule;
    }

    /**
     * 从一批日志中提取需要登记的追踪信息。供 {@code ingest} 使用。
     *
     * @param log 记录执行身份、输入输出及耗时的日志
     * @param rule 规则的基本信息和项目归属
     * @param projectId 业务所属项目的主键
     * @param globalAccess 是否全局访问
     * @param traces 轨迹
     */
    private void collectTraces(RuleExecutionLog log, RuleDefinition rule, Long projectId, boolean globalAccess,
                               Map<String, RuleTraceRegistry> traces) {
        if (!hasText(log.getTraceId())) return; // 兼容旧 HTTP；Kafka 必须提供幂等身份。
        validateRuleTrace(log.getTraceId(), projectId, rule);
        if (!hasText(log.getTraceInfo())) {
            collectTrace(log.getTraceId(), projectId, "RULE", rule.getId(), rule.getRuleCode(), null, traces);
            return;
        }
        JSONArray roots = JSON.parseArray(log.getTraceInfo());
        if (roots == null || roots.size() != 1 || !(roots.get(0) instanceof JSONObject)) {
            throw invalid(400, "客户端 traceInfo 必须包含一个入口 trace");
        }
        JSONObject root = roots.getJSONObject(0);
        if (!log.getTraceId().equals(root.getString("traceId"))
                || !log.getRuleCode().equals(root.getString("ruleCode"))) {
            throw invalid(400, "执行日志与入口追踪树身份不一致");
        }
        collectRuleTrace(root, projectId, globalAccess, null, traces, 0);
    }

    /**
     * 遍历规则及子调用的追踪帧。供 {@code collectTraces} 使用。
     *
     * @param trace 当前追踪信息
     * @param projectId 业务所属项目的主键
     * @param globalAccess 是否全局访问
     * @param parentId 上级主键
     * @param traces 轨迹
     * @param depth 当前递归层级
     */
    private void collectRuleTrace(JSONObject trace, Long projectId, boolean globalAccess, String parentId,
                                  Map<String, RuleTraceRegistry> traces, int depth) {
        if (trace == null || depth > 128) throw invalid(400, "客户端追踪树结构无效或层级过深");
        String traceId = trace.getString("traceId");
        RuleDefinition rule = resolveRule(trace.getString("ruleCode"), trace.getLong("ruleId"), projectId,
                globalAccess);
        validateRuleTrace(traceId, projectId, rule);
        collectTrace(traceId, projectId, "RULE", rule.getId(), rule.getRuleCode(), parentId, traces);
        JSONArray events = trace.getJSONArray("events");
        if (events != null) {
            for (int i = 0; i < events.size(); i++) {
                JSONObject event = events.getJSONObject(i);
                if (event == null || !"MODULE_CALL".equals(event.getString("type"))) continue;
                String moduleId = event.getString("traceId");
                validateTraceScope(moduleId, projectId);
                String moduleType = event.getString("moduleType");
                if (!moduleId.startsWith(TraceIdGenerator.moduleTypeCode(moduleType))) {
                    throw invalid(400, "客户端模块 traceId 类型不匹配");
                }
                collectTrace(moduleId, projectId, moduleType, event.getLong("resourceId"),
                        event.getString("resourceCode"), traceId, traces);
            }
        }
        JSONArray children = trace.getJSONArray("children");
        if (children != null) {
            for (int i = 0; i < children.size(); i++) {
                collectRuleTrace(children.getJSONObject(i), projectId, globalAccess, traceId, traces, depth + 1);
            }
        }
    }

    /**
     * 检查规则追踪信息与当前上报记录是否一致。供 {@code collectTraces} 使用。
     *
     * @param traceId 执行追踪号
     * @param projectId 业务所属项目的主键
     * @param rule 规则的基本信息和项目归属
     */
    private void validateRuleTrace(String traceId, Long projectId, RuleDefinition rule) {
        validateTraceScope(traceId, projectId);
        if (!traceId.startsWith(TraceIdGenerator.ruleTypeCode(rule.getModelType()))
                || ("GLOBAL".equals(rule.getScope()) != "G".equals(traceId.substring(2, 3)))) {
            throw invalid(400, "客户端规则 traceId 类型或作用域不匹配");
        }
    }

    /**
     * 收集单条追踪记录及其归属。供 {@code collectTraces} 使用。
     *
     * @param traceId 执行追踪号
     * @param projectId 业务所属项目的主键
     * @param type 用于选择处理分支的类型
     * @param resourceId 资源在所属类型下的主键
     * @param code 业务编码
     * @param parentId 上级主键
     * @param traces 轨迹
     */
    private void collectTrace(String traceId, Long projectId, String type, Long resourceId,
                              String code, String parentId, Map<String, RuleTraceRegistry> traces) {
        RuleTraceRegistry registry = new RuleTraceRegistry();
        registry.setTraceId(traceId);
        registry.setTraceType(traceId.substring(0, 2));
        registry.setScopeType(traceId.substring(2, 3));
        registry.setScopeCode(traceId.substring(3, 7));
        // GLOBAL 是资源作用域，调用项目仍需登记以防跨项目认领 trace。
        registry.setProjectId(projectId);
        registry.setResourceType(type);
        registry.setResourceId(resourceId);
        registry.setResourceCode(code);
        registry.setParentTraceId(parentId);
        RuleTraceRegistry previous = traces.putIfAbsent(traceId, registry);
        if (previous != null && !RuleTraceRegistryService.sameIdentity(previous, registry)) {
            throw invalid(400, "客户端 traceId 在同一批次中关联了不同资源");
        }
    }

    /**
     * 核对每个追踪帧是否属于本次允许上报的项目。供 {@code collectRuleTrace} 使用。
     *
     * @param traceId 执行追踪号
     * @param projectId 业务所属项目的主键
     */
    private void validateTraceScope(String traceId, Long projectId) {
        if (!TraceIdGenerator.isValid(traceId)) throw invalid(400, "客户端 traceId 格式无效");
        String code = traceId.substring(3, 7);
        if ("G".equals(traceId.substring(2, 3))) {
            if (!TraceIdGenerator.GLOBAL_SCOPE_CODE.equals(code)) throw invalid(400, "全局 traceId 作用域编码无效");
        } else if (!TraceIdGenerator.projectScopeCode(projectId).equals(code)) {
            throw invalid(403, "客户端 traceId 与认证项目不匹配");
        }
    }

    /**
     * 构造表示输入无效的结果。供 {@code ingest} 使用。
     *
     * @param status 状态值
     * @param message 返回或记录的提示信息
     * @return 包含失败原因的 {@code ClientLogValidationException} 实例
     */
    private static ClientLogValidationException invalid(int status, String message) {
        return new ClientLogValidationException(status, message);
    }

    /**
     * 判断文本是否包含非空白字符。
     *
     * @param value 待检查的文本，可为 null
     * @return 文本非空且含有非空白字符时返回true
     */
    private static boolean hasText(String value) {
        return value != null && !value.trim().isEmpty();
    }
}

