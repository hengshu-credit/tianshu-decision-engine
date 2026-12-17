package com.hengshucredit.rule.server.ruletest;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hengshucredit.rule.model.dto.ResolvedField;
import com.hengshucredit.rule.model.dto.RuleTestSchema;
import com.hengshucredit.rule.model.entity.RuleExecutionLog;
import com.hengshucredit.rule.model.entity.RuleExperimentExecutionLog;
import com.hengshucredit.rule.model.entity.RuleRuntimeCallLog;
import com.hengshucredit.rule.server.derived.HistoryFieldValues;
import com.hengshucredit.rule.server.mapper.RuleExecutionLogMapper;
import com.hengshucredit.rule.server.mapper.RuleExperimentExecutionLogMapper;
import com.hengshucredit.rule.server.search.LogSearchPages;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import com.hengshucredit.rule.server.service.RuleRuntimeCallLogService;
import jakarta.annotation.Resource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** 按当前账户与执行项目读取逻辑根日志，历史资料缺失时不以现有配置或同名结果补全。 */
@Service
public class TestRunHistory {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    @Resource private RuleExecutionLogMapper logs;
    @Resource private RuleExperimentExecutionLogMapper experiments;
    @Resource private RuleRuntimeCallLogService calls;
    @Resource private ConsoleProjectAccess access;
    @Autowired(required = false) private LogSearchPages search;

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<Map<String, Object>> load(TestRunRequest request, RuleTestSchema schema, int limit,
                                          LocalDateTime start, LocalDateTime end) {
        access.requirePermission("log:view", request.projectId());
        Long projectId = request.projectId() == null ? 0L : request.projectId();
        var query = new LambdaQueryWrapper<RuleExecutionLog>()
                .eq(RuleExecutionLog::getExecutionProjectId, projectId)
                .eq(RuleExecutionLog::getSuccess, 1)
                .isNotNull(RuleExecutionLog::getRootRuleId)
                .isNotNull(RuleExecutionLog::getTraceId)
                .isNotNull(RuleExecutionLog::getStartedAt)
                .ge(start != null, RuleExecutionLog::getStartedAt, start)
                .lt(end != null, RuleExecutionLog::getStartedAt, end)
                .orderByDesc(RuleExecutionLog::getStartedAt, RuleExecutionLog::getId);
        if (request.experiment()) {
            access.requirePermission("experiment:view", request.projectId());
            query.eq(RuleExecutionLog::getSource, "EXPERIMENT_LIVE")
                    .apply("trace_id IN (SELECT child_trace_id FROM rule_experiment_execution_log "
                            + "WHERE experiment_id = {0} AND execution_project_id = {1} AND stage = 'PRODUCTION' "
                            + "AND success = 1 AND experiment_trace_id = root_trace_id)", request.targetId(), projectId);
        } else {
            query.eq(RuleExecutionLog::getRootRuleId, request.targetId())
                    .in(RuleExecutionLog::getSource, "CLIENT_SERVER", "EXPERIMENT_LIVE");
        }
        boolean readCalls = schema.getInputs().stream().anyMatch(field ->
                "API".equals(field.getSourceType()) || "MODEL".equals(field.getSourceType())
                        || "DB".equals(field.getSourceType()));
        List<Map<String, Object>> rows = new ArrayList<>();
        var seen = new HashSet<String>();
        int size = Math.min(50, limit);
        for (int page = 1; rows.size() < limit; page++) {
            var window = new Page<RuleExecutionLog>(page, size, false);
            var records = (search == null ? logs.selectLogicalPage(window, query)
                    : search.executions(() -> logs.selectSearchPage(window, query))).getRecords();
            Map<String, RuleExperimentExecutionLog> routes = request.experiment() && !records.isEmpty()
                    ? routes(request.targetId(), projectId, records) : Map.of();
            for (var log : records) {
                if (!projectId.equals(log.getExecutionProjectId()) || log.getTraceId() == null
                        || log.getStartedAt() == null || !Integer.valueOf(1).equals(log.getSuccess())) continue;
                var route = routes.get(log.getTraceId());
                if (request.experiment()) {
                    if (route == null || !Objects.equals(route.getActorUserId(), log.getActorUserId())
                            || !"EXPERIMENT_LIVE".equals(log.getSource())) continue;
                } else if (!request.targetId().equals(log.getRootRuleId())) continue;
                String trace = route == null ? log.getTraceId() : route.getExperimentTraceId();
                if (!seen.add(trace)) continue;
                var row = restore(schema, log, readCalls
                        ? calls.sourceLogsByRootTraceId(log.getTraceId(), projectId) : List.of());
                if (route != null && request.offline()) {
                    row.put("trace_id", trace);
                    if (schema.getInputs().stream().anyMatch(f -> "ROUTE".equals(f.getRefType()))) {
                        row.put("__route_random", random(route));
                    }
                }
                rows.add(row);
                if (rows.size() == limit) break;
            }
            if (records.size() < size) break;
        }
        return rows;
    }

    private Map<String, RuleExperimentExecutionLog> routes(Long id, Long projectId, List<RuleExecutionLog> records) {
        var selected = experiments.selectList(new LambdaQueryWrapper<RuleExperimentExecutionLog>()
                .eq(RuleExperimentExecutionLog::getExecutionProjectId, projectId)
                .eq(RuleExperimentExecutionLog::getExperimentId, id)
                .eq(RuleExperimentExecutionLog::getStage, "PRODUCTION")
                .eq(RuleExperimentExecutionLog::getSuccess, 1)
                .in(RuleExperimentExecutionLog::getChildTraceId, records.stream().map(RuleExecutionLog::getTraceId).toList())
                .orderByDesc(RuleExperimentExecutionLog::getId));
        Map<String, RuleExperimentExecutionLog> result = new LinkedHashMap<>();
        for (var route : selected) {
            if (route.getExperimentTraceId() != null && route.getExperimentTraceId().equals(route.getRootTraceId())
                    && route.getConfigDigest() != null && !route.getConfigDigest().isBlank()) {
                result.putIfAbsent(route.getChildTraceId(), route);
            }
        }
        return result;
    }

    static Object random(RuleExperimentExecutionLog route) {
        Map<?, ?> trace = object(route.getTraceInfo());
        if (!"PRODUCTION".equals(route.getStage()) || !route.getStage().equals(trace.get("stage"))
                || !Objects.equals(route.getExperimentTraceId(), trace.get("experimentTraceId"))
                || !Objects.equals(route.getChildTraceId(), trace.get("childTraceId"))
                || !(trace.get("routingTrace") instanceof List<?> events)) return null;
        Object value = null;
        boolean ratio = false;
        for (Object event : events) {
            if (!(event instanceof Map<?, ?> step)) continue;
            if ("ROUTING_START".equals(step.get("type"))) {
                if (ratio || !"PRODUCTION".equals(step.get("stage")) || !"RATIO".equals(step.get("routingMode"))) return null;
                ratio = true;
            }
            if ("RANDOM_VALUE".equals(step.get("type"))) {
                if (!ratio || value != null || step.get("value") == null) return null;
                value = step.get("value");
            }
        }
        return value != null && TestRunDataService.validRandom(value) ? value : null;
    }

    static Map<String, Object> restore(RuleTestSchema schema, RuleExecutionLog log, List<RuleRuntimeCallLog> calls) {
        var row = new LinkedHashMap<String, Object>();
        var input = object(log.getInputParams());
        var fields = object(log.getHistoryFields());
        if (fields.get("fields") instanceof Map<?, ?> nested) fields = nested;
        for (var field : schema.getInputs()) {
            String path = field.getScriptName();
            String key = field.getRefType() + ":" + field.getRefId();
            Object value;
            if ("trace_id".equals(path)) value = log.getTraceId();
            else if ("create_time".equals(path)) value = TestRunDataService.TIME.format(log.getStartedAt());
            else if (!"API".equals(field.getSourceType()) && field.getRefId() != null
                    && fields.containsKey(key) && matchingVersion(schema, field, log)) {
                value = fields.get(key);
            }
            else if ("INPUT".equals(field.getSourceType()) || "DATA_OBJECT".equals(field.getSourceType())) {
                value = HistoryFieldValues.read(input, path);
            } else {
                var historical = callValue(field, key, log, calls);
                if (historical == null && "MODEL".equals(field.getSourceType())) continue;
                value = historical == null ? null : historical.value();
            }
            TestRunDataService.put(row, path, masked(value) ? null : value);
        }
        return row;
    }

    private static boolean matchingVersion(RuleTestSchema schema, ResolvedField field, RuleExecutionLog log) {
        if (!"MODEL".equals(field.getSourceType())
                && field.getDependencies().stream().noneMatch(key -> key.startsWith("VERSION:"))) return true;
        return log.getArtifactDigest() != null && schema.getExecutionIdentity() != null
                && log.getArtifactDigest().equals(schema.getExecutionIdentity().getArtifactDigest());
    }

    /** 有历史记录且值为 null 时禁止触发模型补算。 */
    private record HistoricalValue(Object value) {}

    private static HistoricalValue callValue(ResolvedField field, String key, RuleExecutionLog log,
                                              List<RuleRuntimeCallLog> calls) {
        List<Object> candidates = new ArrayList<>();
        for (var call : calls) {
            if (!Integer.valueOf(1).equals(call.getSuccess()) || !log.getTraceId().equals(call.getRootTraceId())
                    || !Objects.equals(log.getExecutionProjectId(), call.getProjectId())
                    || !Objects.equals(log.getActorUserId(), call.getActorUserId())) continue;
            if ("API".equals(field.getSourceType()) && field.getDependencies().contains("EXTERNAL_API:" + call.getTargetRefId())
                    && "API_INVOKE".equals(call.getActionType()) && call.getCallId() != null) {
                var history = object(call.getHistoryFields());
                if (history.containsKey(key)) candidates.add(history.get(key));
                else if ("EXTERNAL_API".equals(field.getRefType())) candidates.add(object(call.getResponseBody()).get("body"));
                else {
                    for (var assignment : calls) {
                        if (!"API_ASSIGNMENT".equals(assignment.getActionType())
                                || !call.getCallId().equals(assignment.getCallId())
                                || !Objects.equals(call.getTargetRefId(), assignment.getTargetRefId())
                                || !Objects.equals(call.getRootTraceId(), assignment.getRootTraceId())
                                || !Objects.equals(call.getProjectId(), assignment.getProjectId())
                                || !Objects.equals(call.getActorUserId(), assignment.getActorUserId())
                                || !Integer.valueOf(1).equals(assignment.getSuccess())) continue;
                        var step = object(assignment.getResponseBody());
                        if (step.get("variableId") instanceof Number id && Objects.equals(id.longValue(), field.getRefId())
                                && step.containsKey("value")) candidates.add(step.get("value"));
                    }
                }
            }
            if ("DB".equals(field.getSourceType()) && "VARIABLE".equals(field.getRefType())
                    && "DB_VARIABLE_QUERY".equals(call.getActionType())
                    && object(call.getRequestBody()).get("variableId") instanceof Number variable
                    && Objects.equals(variable.longValue(),field.getRefId())) {
                var response = object(call.getResponseBody());
                if (response.containsKey("extractedValue")) candidates.add(response.get("extractedValue"));
            }
            if ("MODEL".equals(field.getSourceType()) && "MODEL_EXECUTE".equals(call.getActionType())
                    && field.getDependencies().contains("MODEL:" + call.getTargetRefId())
                    && call.getModelDigest() != null && field.getDependencies().contains("DIGEST:" + call.getModelDigest())
                    && field.getDependencies().contains("MODEL_VERSION:" + call.getModelVersion())) {
                var outputs = object(call.getResponseBody()).get("outputs");
                String name = field.getScriptName().substring(field.getScriptName().indexOf('.') + 1);
                if (outputs instanceof Map<?, ?> values && values.containsKey(name)) candidates.add(values.get(name));
            }
        }
        return candidates.size() == 1 ? new HistoricalValue(candidates.get(0)) : null;
    }

    private static Map<?, ?> object(String raw) {
        if (raw != null && !raw.isBlank()) {
            try {
                if (JSON.readValue(raw, Object.class) instanceof Map<?, ?> result) return result;
            } catch (IOException ignored) {
                // 不把截断的原文、损坏的历史 JSON 或其他订单作为备用值。
            }
        }
        return Map.of();
    }

    private static boolean masked(Object value) {
        if (value instanceof String text) return "******".equals(text) || "[MASKED]".equals(text);
        if (value instanceof Map<?, ?> map) return map.values().stream().anyMatch(TestRunHistory::masked);
        if (value instanceof List<?> items) return items.stream().anyMatch(TestRunHistory::masked);
        return false;
    }
}
