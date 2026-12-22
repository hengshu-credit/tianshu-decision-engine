package com.hengshucredit.rule.server.ruletest;

import com.alibaba.fastjson.JSON;
import com.hengshucredit.rule.model.dto.ResolvedField;
import com.hengshucredit.rule.model.dto.RuleResult;
import com.hengshucredit.rule.model.dto.RuleTestExecutionIdentity;
import com.hengshucredit.rule.model.dto.RuleTestExecutionSource;
import com.hengshucredit.rule.model.dto.RuleTestSchema;
import com.hengshucredit.rule.model.entity.RuleExperiment;
import com.hengshucredit.rule.server.artifact.Sha256Digests;
import com.hengshucredit.rule.server.derived.HistoryFieldValues;
import com.hengshucredit.rule.server.service.FieldDependencyResolver;
import com.hengshucredit.rule.server.service.ResourceVersionService;
import com.hengshucredit.rule.server.service.RuleExperimentService;
import com.hengshucredit.rule.server.service.RuleFieldAnalyzer;
import com.hengshucredit.rule.server.service.RuleTestSchemaService;
import com.hengshucredit.rule.server.service.RuleTestTargetResolver;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.time.temporal.ChronoField;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/** 单笔、批量、历史样本和文件共用所选版本的字段契约。执行前重新校验整批数据。 */
@Service
public class TestRunDataService {
    static final int MAX_ROWS = 500;
    static final int MAX_FILE_BYTES = 10 * 1024 * 1024;
    static final DateTimeFormatter TIME = new DateTimeFormatterBuilder()
            .appendPattern("uuuu-MM-dd HH:mm:ss").appendFraction(ChronoField.NANO_OF_SECOND, 0, 9, true)
            .toFormatter().withResolverStyle(ResolverStyle.STRICT);
    private static final Set<String> RESERVED = Set.of("trace_id", "create_time", "__route_random");
    @Resource private RuleTestTargetResolver targets;
    @Resource private RuleTestSchemaService schemas;
    @Resource private FieldDependencyResolver dependencies;
    @Resource private ResourceVersionService versions;
    @Resource private RuleExperimentService experiments;
    @Resource private TestRunHistory history;
    @Resource private OfflineTestFields offlineFields;
    @Resource private com.hengshucredit.rule.server.artifact.RuleDependencyClosureService closures;

    public RuleTestSchema schema(TestRunRequest request) {
        if (request.offline()) return com.hengshucredit.rule.server.service.ModelFileStore.localOnly(() -> resolveSchema(request));
        return resolveSchema(request);
    }

    private RuleTestSchema resolveSchema(TestRunRequest request) {
        if (request.experiment()) return experimentSchema(request);
        var target = targets.resolve(request.targetId(), request.executionSource(), null, null, request.projectId());
        boolean initial = request.rows() == null || request.rows().isEmpty();
        RuleTestSchema schema = initial && !request.batch() && request.offline()
                ? schemas.buildWithExamples(target) : schemas.build(target);
        if (initial) schema.setModelJson(target.modelJson());
        TestRunBindings.collect(targets,target,schema);
        if (!request.offline() && !initial && target.snapshot()==null) {
            schema.getRuleBindings().put("DEPENDENCIES",TestRunBindings.mutableDigest(closures,target));
        }
        if (request.offline()) offlineFields.add(target, schema);
        return prepare(schema, request.offline(), false);
    }

    /** 兼容入口也按已解析的画布或制品生成相同的离线字段。 */
    public RuleTestSchema offlineSchema(RuleTestTargetResolver.Target target) {
        RuleTestSchema schema = schemas.build(target);
        offlineFields.add(target, schema);
        return prepare(schema, true, false);
    }

    private RuleTestSchema experimentSchema(TestRunRequest request) {
        RuleExperiment live = experiments.getDetail(request.targetId());
        if (live == null) throw new IllegalArgumentException("分流实验不存在");
        Long version = request.versionId();
        RuleExperiment selected = version == null ? live : JSON.parseObject(versions
                .configurationVersion("EXPERIMENT", request.targetId(), version).getSnapshotJson(), RuleExperiment.class);
        if (!Objects.equals(live.getProjectId(), selected.getProjectId())) {
            throw new IllegalArgumentException("分流实验历史版本不属于当前项目");
        }
        var fields = version == null ? experiments.resolveTestFields(request.targetId())
                : experiments.resolveVersionTestFields(request.targetId(), version);
        String digest = version == null ? experiments.executionFingerprint(live) : experiments.fixedFingerprint(live, version);
        return experimentFields(selected, fields, request.offline(), version == null ? "LATEST" : "VERSION", version, digest);
    }

    /** 只从当前编辑内容解析离线输入，未保存的实验也有独立的配置和组规则指纹。 */
    RuleTestSchema previewExperiment(RuleExperiment preview) {
        experiments.compileExperiment(preview);
        for (var group : preview.getGroups()) if (group.getStatus() == null) group.setStatus(1);
        var fields = experiments.resolveTestFields(preview);
        return experimentFields(preview, fields, true, "PREVIEW", null, experiments.previewFingerprint(preview));
    }

    private RuleTestSchema experimentFields(RuleExperiment selected, RuleFieldAnalyzer.ResolvedFields fields,
                                             boolean offline, String sourceType, Long version, String digest) {
        var schema = schemas.build(dependencies.resolveRuleFields(fields.getInputFields(), fields.getOutputFields(), null));
        RuleTestExecutionIdentity identity = new RuleTestExecutionIdentity();
        identity.setSourceType(sourceType);
        if (version != null) identity.setSourceId(version.toString());
        StringBuilder fingerprint = new StringBuilder(digest);
        List<ResolvedField> outputs = new ArrayList<>();
        for (var group : selected.getGroups()) {
            if (!Integer.valueOf(1).equals(group.getStatus()) || group.getRuleId() == null) continue;
            var source = new RuleTestExecutionSource();
            source.setSourceType("FIXED".equals(group.getVersionMode()) ? "BUSINESS_VERSION" : "LATEST");
            if ("FIXED".equals(group.getVersionMode())) source.setSourceId(String.valueOf(group.getVersionBindingId()));
            var target = targets.resolve(group.getRuleId(), source, null, null, selected.getProjectId());
            TestRunBindings.collect(targets,target,schema);
            fingerprint.append(':').append(target.identity().getArtifactDigest());
            if (!"TEST".equals(group.getGroupType())) outputs.addAll(schemas.outputFields(target));
            if (offline) offlineFields.add(target, schema);
        }
        schema.setOutputs(outputs);
        var condition = experiments.testConditionRule(selected);
        if (condition != null) {
            var source = new RuleTestExecutionSource();
            source.setSourceType("REVISION");
            source.setSourceId(String.valueOf(condition.getRevisionId()));
            var target = targets.resolve(condition.getDefinitionId(), source, null, null, selected.getProjectId());
            TestRunBindings.collect(targets,target,schema);
            fingerprint.append(':').append(target.identity().getArtifactDigest());
            if (offline) offlineFields.add(target, schema);
        } else if (offline && "CONDITION".equals(selected.getRoutingMode())) {
            offlineFields.addConditions(selected, schema);
        }
        identity.setModelDigest(Sha256Digests.text(fingerprint.toString()));
        schema.setExecutionIdentity(identity);
        return prepare(schema, offline, "RATIO".equals(selected.getRoutingMode()));
    }

    static RuleTestSchema prepare(RuleTestSchema schema, boolean offline, boolean ratio) {
        Map<String, ResolvedField> inputs = new LinkedHashMap<>();
        if (offline) {
            add(inputs, field("create_time", "进件时间", "STRING", "SYSTEM"));
            add(inputs, field("trace_id", "全局追踪 ID", "STRING", "SYSTEM"));
        }
        Map<String, Object> examples = new LinkedHashMap<>();
        for (var input : schema.getInputs()) {
            String path = input.getScriptName();
            if (RESERVED.contains(path) || "CONSTANT".equals(input.getSourceType())
                    || "MODEL".equals(input.getSourceType()) || "ENGINE".equals(input.getSourceType())) continue;
            add(inputs, input);
            if (HistoryFieldValues.present(schema.getSampleParams(), path)) {
                put(examples, path, HistoryFieldValues.read(schema.getSampleParams(), path));
            }
        }
        if (offline) {
            for (var node : schema.getRuntimeNodes()) {
                if (!RESERVED.contains(node.getScriptName()) && !"CONSTANT".equals(node.getSourceType())
                        && !"ENGINE".equals(node.getSourceType())) add(inputs, node);
            }
            if (ratio) add(inputs, field("__route_random", "分流随机值", "DECIMAL", "ROUTE"));
        }
        Map<String, ResolvedField> outputs = new LinkedHashMap<>();
        for (var field : schema.getOutputs()) add(outputs, field);
        schema.setInputs(new ArrayList<>(inputs.values()));
        schema.setOutputs(new ArrayList<>(outputs.values()));
        schema.setSampleParams(examples);
        return schema;
    }

    static ResolvedField field(String path, String label, String type, String source) {
        var field = new ResolvedField();
        field.setCode(path);
        field.setScriptName(path);
        field.setLabel(label == null || label.isBlank() ? path : label);
        field.setValueType(type);
        field.setSourceType(source);
        field.setRefType(source);
        return field;
    }

    private static void add(Map<String, ResolvedField> fields, ResolvedField field) {
        String path = field.getScriptName();
        if (path == null || path.isBlank()) throw new IllegalArgumentException("测试字段缺少执行路径");
        var other = fields.putIfAbsent(path, field);
        if (other != null && (!Objects.equals(other.getRefId(), field.getRefId())
                || !Objects.equals(other.getRefType(), field.getRefType())
                || !Objects.equals(other.getValueType(), field.getValueType()))) {
            throw new IllegalArgumentException("同一区域存在不同引用的同名字段，无法确定取值：" + path);
        }
    }

    public List<Map<String, Object>> history(TestRunRequest request, int limit, LocalDateTime start, LocalDateTime end) {
        if (limit < 1 || limit > MAX_ROWS) throw new IllegalArgumentException("历史样本数量须为 1 至 " + MAX_ROWS);
        if (start != null && end != null && !start.isBefore(end)) throw new IllegalArgumentException("开始时间应早于结束时间");
        return history.load(request, schema(request), limit, start, end);
    }

    public byte[] workbook(TestRunRequest request, List<RuleResult> results) {
        return workbook(request, results, schema(request));
    }

    public byte[] workbook(TestRunRequest request, List<RuleResult> results, RuleTestSchema frozen) {
        return new TestRunWorkbook(request, frozen).write(results);
    }

    public List<Map<String, Object>> parse(TestRunRequest request, byte[] file) {
        RuleTestSchema schema = schema(request);
        var rows = new TestRunWorkbook(request, schema).read(file);
        checkRows(rows, schema, request.offline(), true);
        return rows;
    }

    public void validate(TestRunRequest request, RuleTestSchema schema) {
        checkRows(request.rows(), schema, request.offline(), request.batch());
    }

    private void checkRows(List<Map<String, Object>> rows, RuleTestSchema schema, boolean offline, boolean batch) {
        if (rows == null || rows.isEmpty() || rows.size() > MAX_ROWS || (!batch && rows.size() != 1)) {
            throw new IllegalArgumentException(batch ? "批量测试须提供 1 至 " + MAX_ROWS + " 笔数据" : "单笔测试须提供一笔输入");
        }
        Set<String> allowed = schema.getInputs().stream().map(ResolvedField::getScriptName).collect(Collectors.toSet());
        Map<String, List<String>> traceRows = new LinkedHashMap<>();
        for (int i = 0; i < rows.size(); i++) {
            var row = rows.get(i);
            int number = batch ? i + 4 : 1;
            String prefix = "第 " + number + " 行 ";
            if (row == null) throw new IllegalArgumentException(prefix + "输入格式错误");
            checkKeys(row, allowed, "", prefix);
            if (!offline) {
                for (var source : schema.getRuntimeNodes()) {
                    String path = source.getScriptName();
                    if (HistoryFieldValues.present(row, path)) {
                        throw new IllegalArgumentException(prefix + "生产调用不允许覆盖来源字段 " + path);
                    }
                }
            }
            if (offline) {
                try { businessTime(row.get("create_time")); }
                catch (IllegalArgumentException e) { throw new IllegalArgumentException(prefix + e.getMessage()); }
                if (!(row.get("trace_id") instanceof String trace) || trace.isBlank() || !trace.equals(trace.strip())) {
                    throw new IllegalArgumentException(prefix + "trace_id 必须为非空文本且无首尾空白");
                }
                if (trace.getBytes(StandardCharsets.UTF_8).length > 512) {
                    throw new IllegalArgumentException(prefix + "trace_id 不能超过 512 字节");
                }
                traceRows.computeIfAbsent(trace, key -> new ArrayList<>()).add(String.valueOf(number));
                Object random = row.get("__route_random");
                if (random != null && !validRandom(random)) {
                    throw new IllegalArgumentException(prefix + "__route_random 应在 [0, 100) 内，最多两位小数");
                }
            }
            for (var input : schema.getInputs()) {
                String path = input.getScriptName();
                Object value = HistoryFieldValues.read(row, path);
                if (value != null) TestRunWorkbook.checkValue(input, value, prefix + path);
            }
        }
        String duplicates = traceRows.entrySet().stream().filter(e -> e.getValue().size() > 1)
                .map(e -> e.getKey() + " 在本批第 " + String.join("、", e.getValue()) + " 行重复")
                .collect(Collectors.joining("，"));
        if (!duplicates.isEmpty()) throw new IllegalArgumentException(duplicates);
    }

    private static void checkKeys(Map<?, ?> row, Set<String> allowed, String parent, String prefix) {
        row.forEach((key, value) -> {
            String path = parent + key;
            if (key instanceof String name && !name.contains(".")) {
                if (allowed.contains(path)) return;
                if (value instanceof Map<?, ?> nested && allowed.stream().anyMatch(p -> p.startsWith(path + "."))) {
                    checkKeys(nested, allowed, path + ".", prefix);
                    return;
                }
            }
            throw new IllegalArgumentException(prefix + "不允许提供字段 " + path);
        });
    }

    static boolean validRandom(Object value) {
        try {
            BigDecimal random = new BigDecimal(value.toString());
            return random.signum() >= 0 && random.compareTo(BigDecimal.valueOf(100)) < 0 && random.scale() <= 2;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    public static LocalDateTime businessTime(Object value) {
        if (value instanceof String text) {
            try {
                if (text.contains("T") && (text.endsWith("Z") || text.matches(".*[+-]\\d{2}:\\d{2}$"))) {
                    return OffsetDateTime.parse(text).atZoneSameInstant(ZoneId.systemDefault()).toLocalDateTime();
                }
                return LocalDateTime.parse(text.replace('T', ' '), TIME);
            } catch (DateTimeParseException ignored) {
                // 文件和直接提交的行统一报告错误。
            }
        }
        throw new IllegalArgumentException("create_time 应为有效的进件时间 yyyy-MM-dd HH:mm:ss");
    }

    @SuppressWarnings("unchecked")
    static void put(Map<String, Object> row, String path, Object value) {
        String[] parts = path.split("\\.");
        for (int i = 0; i < parts.length - 1; i++) {
            Object child = row.computeIfAbsent(parts[i], key -> new LinkedHashMap<String, Object>());
            if (!(child instanceof Map<?, ?>)) throw new IllegalArgumentException("测试字段路径冲突：" + path);
            row = (Map<String, Object>) child;
        }
        row.put(parts[parts.length - 1], value);
    }
}
