package com.hengshucredit.rule.server.search;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/** 运维事件仅接受声明过的字段，避免将整个 gRPC 消息或日志上下文投影到 ES。 */
public final class OperationalEvent {
    private static final Pattern HEX_ID = Pattern.compile("[a-f0-9]{32}");
    private static final Pattern DIGEST = Pattern.compile("[a-f0-9]{64}");
    private static final Pattern IDENTIFIER = Pattern.compile("[a-zA-Z0-9._:@-]{1,128}");
    private static final Pattern CODE = Pattern.compile("[A-Z][A-Z0-9_]{0,63}");
    private static final Pattern DECIMAL_ID = Pattern.compile("(?:0|[1-9][0-9]{0,18})");
    private static final Pattern CLASS_NAME = Pattern.compile("[a-zA-Z0-9_.$]{1,256}");
    private static final Set<String> MODES = Set.of("ONLINE", "PREVIEW", "RUNTIME");
    private static final Set<String> LEVELS = Set.of("ERROR", "WARN", "INFO", "DEBUG", "TRACE");
    private final String eventId;
    private final ElasticLogClient.Document document;

    /**
     * 将事件时间按 UTC 分月，用来源、节点和事件主键保证重试写入同一文档。
     *
     * @param source 引擎或 Python 运行时
     * @param nodeId 产生事件的节点标识
     * @param id 来源事件标识
     * @param at 事件发生时刻
     * @param fields 接收公共身份和时间字段的映射
     */
    private OperationalEvent(String source, String nodeId, String id, Instant at, Map<String, Object> fields) {
        LocalDateTime utc = LocalDateTime.ofInstant(at, ZoneOffset.UTC);
        if (utc.getYear() < 1 || utc.getYear() > 9999) throw invalid();
        eventId = id;
        fields.put("created_at", at.toString());
        fields.put("source", source);
        fields.put("node_id", nodeId);
        fields.put("event_id", id);
        document = new ElasticLogClient.Document(ElasticLogClient.OPERATIONS,
                new ElasticLogClient.Ref(0, utc, 1), Map.copyOf(fields), source + ":" + nodeId + ":" + id);
    }

    /**
     * 为没有关联请求的引擎日志创建运维事件。
     *
     * @param eventId 事件唯一标识
     * @param occurredAt 事件发生时间
     * @param nodeId 产生事件的节点标识
     * @param level 日志级别
     * @param logger 日志记录器名称
     * @param messageTemplate 未展开业务参数的消息模板
     * @param exceptionType 异常类别
     * @return 已绑定引擎节点的运维事件
     */
    public static OperationalEvent engine(UUID eventId, Instant occurredAt, String nodeId, String level,
            String logger, String messageTemplate, String exceptionType) {
        return engine(eventId, occurredAt, nodeId, level, logger, messageTemplate, exceptionType, null);
    }

    /**
     * 校验日志级别、节点和类标识，只保留符合约束的追踪号及有限长度的模板。
     *
     * @param eventId 事件唯一标识
     * @param occurredAt 事件发生时间
     * @param nodeId 产生事件的节点标识
     * @param level 日志级别
     * @param logger 日志记录器名称
     * @param messageTemplate 未展开业务参数的消息模板
     * @param exceptionType 异常类别
     * @param traceId 关联的执行追踪号
     * @return 可写入运维索引的引擎事件
     */
    public static OperationalEvent engine(UUID eventId, Instant occurredAt, String nodeId, String level,
            String logger, String messageTemplate, String exceptionType, String traceId) {
        if (!IDENTIFIER.matcher(nodeId).matches() || !LEVELS.contains(level)
                || !CLASS_NAME.matcher(logger).matches()) throw invalid();
        var fields = new LinkedHashMap<String, Object>();
        fields.put("level", level);
        fields.put("event_type", "ENGINE_LOG");
        fields.put("logger", logger);
        if (traceId != null && IDENTIFIER.matcher(traceId).matches()) fields.put("trace_id", traceId);
        if (messageTemplate != null && !messageTemplate.isBlank())
            fields.put("message_template", messageTemplate.substring(0, Math.min(512, messageTemplate.length())));
        if (exceptionType != null && !exceptionType.isEmpty()) {
            if (!CLASS_NAME.matcher(exceptionType).matches()) throw invalid();
            fields.put("exception_type", exceptionType);
        }
        return new OperationalEvent("ENGINE", nodeId, Objects.requireNonNull(eventId).toString(), occurredAt, fields);
    }

    /**
     * 检查 Python 运行时节点标识是否满足十六进制格式。
     *
     * @param nodeId 产生事件的节点标识
     * @return 节点身份格式有效时为 true
     */
    static boolean validNode(String nodeId) {
        return nodeId != null && HEX_ID.matcher(nodeId).matches();
    }

    /**
     * 核对上报节点与批次来源一致，仅抽取受允许的阶段、耗时、摘要和计数。
     *
     * @param nodeId 产生事件的节点标识
     * @param item 外部运行时提供的事件内容
     * @return 经过字段验证的 Python 生命周期事件
     */
    static OperationalEvent python(String nodeId, JsonNode item) {
        if (!validNode(nodeId) || !nodeId.equals(item.path("nodeId").textValue())) throw invalid();
        String id = required(item, "eventId", HEX_ID);
        String mode = required(item, "mode", CODE);
        if (!MODES.contains(mode)) throw invalid();
        var fields = new LinkedHashMap<String, Object>();
        fields.put("mode", mode);
        fields.put("event_type", "PYTHON_LIFECYCLE");
        fields.put("stage", required(item, "stage", CODE));
        fields.put("outcome", required(item, "outcome", CODE));
        fields.put("elapsed_ms", nonnegative(item, "elapsedMs"));
        for (var idField : Map.of("projectId", "project_id", "modelId", "model_id").entrySet()) {
            if (item.hasNonNull(idField.getKey()))
                fields.put(idField.getValue(), Long.parseLong(required(item, idField.getKey(), DECIMAL_ID)));
        }
        optionalText(fields, item, "executionDigest", "model_execution_digest", DIGEST);
        optionalText(fields, item, "executionVersion", "execution_version", DIGEST);
        optionalText(fields, item, "environmentVersionId", "environment_version_id", DIGEST);
        optionalText(fields, item, "generation", "generation", HEX_ID);
        optionalText(fields, item, "traceId", "trace_id", IDENTIFIER);
        optionalText(fields, item, "taskId", "task_id", IDENTIFIER);
        optionalText(fields, item, "attemptId", "attempt_id", IDENTIFIER);
        for (var counter : Map.of("inputBytes", "input_bytes", "outputBytes", "output_bytes",
                "warmupCases", "warmup_cases", "resourceModules", "resource_modules",
                "requirementCount", "requirement_count", "candidateCount", "candidate_count").entrySet()) {
            if (item.hasNonNull(counter.getKey()))
                fields.put(counter.getValue(), nonnegative(item, counter.getKey()));
        }
        return new OperationalEvent("PYTHON_RUNTIME", nodeId, id,
                Instant.ofEpochMilli(nonnegative(item, "occurredAtMs")), fields);
    }

    /**
     * 对可选文本先校验格式，再按索引字段名写入文档。
     *
     * @param fields 来源事件转换后的字段集合
     * @param item 原始事件
     * @param name 原始属性名
     * @param target 目标字段名
     * @param pattern 该属性允许的格式
     */
    private static void optionalText(Map<String, Object> fields, JsonNode item, String name, String target, Pattern pattern) {
        if (item.hasNonNull(name) && !"".equals(item.get(name).textValue()))
            fields.put(target, required(item, name, pattern));
    }

    /**
     * 读取必填文本并按约定模式完整匹配。
     *
     * @param item 外部运行时提供的事件内容
     * @param field 事件属性名
     * @param pattern 允许的文本格式
     * @return 通过检查的原始文本
     */
    private static String required(JsonNode item, String field, Pattern pattern) {
        String value = item.path(field).textValue();
        if (value == null || !pattern.matcher(value).matches()) throw invalid();
        return value;
    }

    /**
     * 校验事件计数或毫秒时间戳为非负整数。
     *
     * @param item 外部运行时提供的事件内容
     * @param field 事件属性名
     * @return 可由 long 表示的数值
     */
    private static long nonnegative(JsonNode item, String field) {
        JsonNode value = item.path(field);
        if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() < 0) throw invalid();
        return value.longValue();
    }

    /**
     * 为无效运维数据构造不含事件原文的错误。
     *
     * @return 统一的参数异常
     */
    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("运维事件字段无效");
    }

    /**
     * 为来源端逐项确认取得原事件身份。
     *
     * @return 发送前登记的事件 ID
     */
    String eventId() { return eventId; }
    /**
     * 取得创建事件时已确定身份的运维文档。
     *
     * @return 可重试发送的同一文档
     */
    ElasticLogClient.Document document() { return document; }
}
