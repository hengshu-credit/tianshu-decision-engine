package com.hengshucredit.rule.server.service;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.alibaba.fastjson.parser.Feature;
import com.hengshucredit.rule.model.dto.ResolutionPlan;
import com.hengshucredit.rule.model.dto.ResolvedField;
import com.hengshucredit.rule.model.dto.RuleTestSchema;
import com.hengshucredit.rule.model.dto.RuleTestSchemaRequest;
import org.springframework.stereotype.Service;

import jakarta.annotation.Resource;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.math.BigDecimal;

/** 根据统一的字段依赖计划生成测试输入、运行节点、输出与嵌套样例，保留所选目标的版本身份。 */
@Service
public class RuleTestSchemaService {

    @Resource
    private FieldDependencyResolver fieldDependencyResolver;
    @Resource
    private RuleTestTargetResolver testTargetResolver;

    @Resource @org.springframework.context.annotation.Lazy
    private com.hengshucredit.rule.server.testdata.TestMockService mockService;

    /**
     * 按字段示例及当前允许的生成规则填充请求样例，标注数据是否由系统生成。
     *
     * @param schema 已经确定字段结构的测试契约
     * @param snapshot 当前版本的冻结执行快照
     * @param projectId 业务所属项目主键，空值表示全局
     * @return 补入样例后的原测试契约
     */
    public RuleTestSchema withExamples(RuleTestSchema schema, com.hengshucredit.rule.server.artifact.ArtifactRuntimeSnapshotService.RuntimeSnapshot snapshot, Long projectId) {
        if (mockService != null && !schema.getInputs().isEmpty()) {
            schema.setGeneratedExamples(true);
            var values = mockService.examples(schema.getInputs(),snapshot,projectId);
            schema.setSampleParams(JSON.parseObject(values.toString(), new com.alibaba.fastjson.TypeReference<LinkedHashMap<String,Object>>() {},
                    Feature.DisableSpecialKeyDetect, Feature.UseBigDecimal));
        }
        return schema;
    }

    /**
     * 按目标类型及执行来源选择规则快照或资源依赖计划，并按需附上设计内容和样例。
     *
     * @param request 本次操作的请求内容
     * @return 与实际执行目标相符的测试字段及诊断
     */
    public RuleTestSchema build(RuleTestSchemaRequest request) {
        if (request != null && "RULE".equalsIgnoreCase(request.getTargetType()) && request.getExecutionSource() != null) {
            RuleTestTargetResolver.Target target = testTargetResolver.resolve(request.getTargetId(), request.getExecutionSource(),
                    request.getModelJson(), request.getModelType(), request.getProjectId());
            RuleTestSchema schema = build(target);
            if (request.isIncludeDesign()) schema.setModelJson(target.modelJson());
            return withDefaultOrExamples(schema,request,target.snapshot(),target.projectId());
        }
        RuleTestSchema schema = build(fieldDependencyResolver.resolve(request));
        Long projectId = request.getProjectId();
        if (defaults != null && request.getTargetId() != null)
            projectId = defaults.ownerProject(request.getTargetType(),request.getTargetId());
        return withDefaultOrExamples(schema,request,null,projectId);
    }

    @Resource private com.hengshucredit.rule.server.testdata.TestInputDefaults defaults;

    /**
     * 优先使用资源保存的默认输入，缺少时按当前字段及生成配置组装示例。
     *
     * @param schema 已经确定字段结构的测试契约
     * @param request 本次操作的请求内容
     * @param snapshot 当前版本的冻结执行快照
     * @param projectId 业务所属项目主键，空值表示全局
     * @return 已标记默认值来源并填充参数的契约
     */
    private RuleTestSchema withDefaultOrExamples(RuleTestSchema schema, RuleTestSchemaRequest request,
            com.hengshucredit.rule.server.artifact.ArtifactRuntimeSnapshotService.RuntimeSnapshot snapshot, Long projectId) {
        boolean rulePreview = "RULE".equalsIgnoreCase(request.getTargetType());
        String json = defaults == null || request.getTargetId() == null || request.getTargetId() <= 0
                || (request.getModelJson() != null && !rulePreview)
                ? null : defaults.read(request.getTargetType(),request.getTargetId());
        if (json != null) {
            schema.setSavedDefault(true);
            schema.setGeneratedExamples(true);
            schema.setSampleParams(JSON.parseObject(json, new com.alibaba.fastjson.TypeReference<LinkedHashMap<String,Object>>() {},
                    Feature.DisableSpecialKeyDetect, Feature.UseBigDecimal));
            return schema;
        }
        return withExamples(schema,snapshot,projectId);
    }

    /**
     * 根据固定模型版本及其依赖快照生成试算参数，避免混入当前字段配置。
     *
     * @param model 本次处理的模型及其配置
     * @param snapshot 当前版本的冻结执行快照
     * @return 模型版本对应的测试契约
     */
    public RuleTestSchema buildModelSnapshot(com.hengshucredit.rule.model.entity.RuleModel model,
            com.hengshucredit.rule.server.artifact.ArtifactRuntimeSnapshotService.RuntimeSnapshot snapshot) {
        return build(fieldDependencyResolver.resolveModelSnapshot(model, snapshot));
    }

    /**
     * 根据已解析的规则目标构造字段并写入同一执行身份。
     *
     * @param target 本次执行来源唯一确定的规则目标
     * @return 绑定目标版本的测试结构
     */
    public RuleTestSchema build(RuleTestTargetResolver.Target target) {
        RuleTestSchema schema = build(fieldDependencyResolver.resolveRuleFields(
                target.fields().getInputFields(), target.fields().getOutputFields(),
                target.snapshot() == null ? null : target.snapshot().getVariables()));
        schema.setExecutionIdentity(target.identity());
        return schema;
    }

    /** 单笔测试首次打开时复用已解析的目标加载样例，避免二次解析切换版本。 */
    public RuleTestSchema buildWithExamples(RuleTestTargetResolver.Target target) {
        RuleTestSchema schema = build(target);
        RuleTestSchemaRequest request = new RuleTestSchemaRequest();
        request.setTargetType("RULE");
        request.setTargetId(target.definition().getId());
        return withDefaultOrExamples(schema, request, target.snapshot(), target.projectId());
    }

    /**
     * 预期比较直接复用本次选定的输出契约，无需重新查找运行输入。
     *
     * @param target 本次执行来源唯一确定的规则目标
     * @return 本次用例可用于稳定字段断言的输出列表
     */
    public List<ResolvedField> outputFields(RuleTestTargetResolver.Target target) {
        return fieldDependencyResolver.resolveRuleFields(List.of(), target.fields().getOutputFields(), List.of()).getOutputs();
    }

    /**
     * 对尚未提交的衍生变量草稿解析当前请求所需字段并生成示例。
     *
     * @param variable 待处理的变量实体
     * @return 衍生草稿可直接试算的字段结构
     */
    public RuleTestSchema buildDerivedDraft(com.hengshucredit.rule.model.entity.RuleVariable variable) {
        return withExamples(build(fieldDependencyResolver.resolveDerivedDraft(variable)),null,variable.getProjectId());
    }

    /**
     * 根据依赖计划整理字段和运行节点，按脚本路径填入示例，路径冲突保留诊断。
     *
     * @param plan 已解析的字段依赖及执行计划
     * @return 含输入、输出、样例与问题列表的测试契约
     */
    public RuleTestSchema build(ResolutionPlan plan) {
        RuleTestSchema schema = new RuleTestSchema();
        schema.setInputs(new ArrayList<>(plan.getExternalInputs()));
        schema.setRuntimeNodes(new ArrayList<>(plan.getRuntimeNodes()));
        schema.setOutputs(new ArrayList<>(plan.getOutputs()));
        schema.setDiagnostics(new ArrayList<>(plan.getDiagnostics()));
        Map<String, Object> params = new LinkedHashMap<>();
        for (ResolvedField field : plan.getExternalInputs()) {
            String path = firstText(field.getScriptName(), field.getCode());
            if (path != null) {
                String conflict = setPathValue(params, path, sampleValue(field));
                if (conflict != null) schema.getDiagnostics().add(conflict);
            }
        }
        schema.setSampleParams(params);
        return schema;
    }

    /**
     * 依次尝试示例、默认值和类型对应的空结构，为未显式配置的字段提供起始值。
     *
     * @param field 已解析的测试字段
     * @return 可写入样例请求的字段值
     */
    private Object sampleValue(ResolvedField field) {
        String type = field.getValueType() == null ? "STRING" : field.getValueType().toUpperCase(Locale.ROOT);
        if (field.getExampleValue() != null && !field.getExampleValue().isEmpty()) {
            return parseConfiguredValue(field.getExampleValue(), type);
        }
        if (field.getDefaultValue() != null && !field.getDefaultValue().isEmpty()) {
            return parseConfiguredValue(field.getDefaultValue(), type);
        }
        if ("INTEGER".equals(type) || "INT".equals(type) || "LONG".equals(type)) return 0;
        if ("NUMBER".equals(type) || "DOUBLE".equals(type) || "FLOAT".equals(type)
                || "DECIMAL".equals(type) || "PROBABILITY".equals(type)) return 0d;
        if ("BOOLEAN".equals(type) || "BOOL".equals(type)) return false;
        if ("ARRAY".equals(type) || "LIST".equals(type) || "VECTOR".equals(type)) return new ArrayList<>();
        if ("OBJECT".equals(type) || "MAP".equals(type)) return new LinkedHashMap<>();
        return "";
    }

    /**
     * 按字段类型解析保存的字面量，保留显式空值与空字符串语义，无法按类型解析时兼容文本值。
     *
     * @param value 保存的示例或默认值文本
     * @param type 目标字段类型
     * @return 转换后的类型值或原始文本
     */
    public static Object parseConfiguredValue(String value, String type) {
        String raw = value == null ? "" : value.trim();
        if ("null".equalsIgnoreCase(raw)) return null;
        if ("\"\"".equals(raw) || "''".equals(raw)) return "";
        try {
            if ("INTEGER".equals(type) || "INT".equals(type)) return Integer.valueOf(raw);
            if ("LONG".equals(type)) return Long.valueOf(raw);
            if ("NUMBER".equals(type) || "DOUBLE".equals(type) || "FLOAT".equals(type)
                    || "DECIMAL".equals(type) || "PROBABILITY".equals(type)) {
                if ("Infinity".equals(raw)) return Double.POSITIVE_INFINITY;
                if ("-Infinity".equals(raw)) return Double.NEGATIVE_INFINITY;
                return new BigDecimal(raw);
            }
            if ("BOOLEAN".equals(type) || "BOOL".equals(type)) return Boolean.valueOf(raw);
            if ("ARRAY".equals(type) || "LIST".equals(type) || "VECTOR".equals(type)) {
                Object parsed = JSON.parse(raw, Feature.DisableSpecialKeyDetect, Feature.UseBigDecimal);
                return parsed instanceof JSONArray ? parsed : raw;
            }
            if ("OBJECT".equals(type) || "MAP".equals(type)) {
                Object parsed = JSON.parse(raw, Feature.DisableSpecialKeyDetect, Feature.UseBigDecimal);
                return parsed instanceof JSONObject ? parsed : raw;
            }
        } catch (Exception ignored) {
            return stripQuotedString(raw);
        }
        return stripQuotedString(raw);
    }

    /**
     * 移除成对的外层单引号或双引号，保留引号内的实际输入。
     *
     * @param raw 候选字面量
     * @return 去除成对引号后的字符串
     */
    private static String stripQuotedString(String raw) {
        if (raw == null) return "";
        if ((raw.startsWith("\"") && raw.endsWith("\"")) || (raw.startsWith("'") && raw.endsWith("'"))) {
            return raw.substring(1, raw.length() - 1);
        }
        return raw;
    }

    /**
     * 将示例沿字段路径写入嵌套参数，父级已有标量或同路径结构冲突时返回诊断。
     *
     * @param target 当前样例输入映射
     * @param path 点分脚本路径
     * @param value 待写入的示例字段值
     * @return 冲突原因，写入无冲突时为空
     */
    @SuppressWarnings("unchecked")
    private String setPathValue(Map<String, Object> target, String path, Object value) {
        String[] parts = path.split("\\.");
        Map<String, Object> probe = target;
        for (int i = 0; i < parts.length - 1; i++) {
            String part = parts[i].trim();
            if (part.isEmpty()) continue;
            Object child = probe.get(part);
            if (child == null) break;
            if (!(child instanceof Map)) {
                return "测试参数路径冲突[" + path + "]: 父路径[" + part + "]已经是普通值";
            }
            probe = (Map<String, Object>) child;
        }
        Map<String, Object> current = target;
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i].trim();
            if (part.isEmpty()) continue;
            if (i == parts.length - 1) {
                Object existing = current.get(part);
                if (existing != null && (existing instanceof Map) != (value instanceof Map)) {
                    return "测试参数路径冲突[" + path + "]: 同一路径同时声明为对象和普通值";
                }
                current.put(part, value);
            } else {
                Object child = current.get(part);
                if (!(child instanceof Map)) {
                    child = new LinkedHashMap<String, Object>();
                    current.put(part, child);
                }
                current = (Map<String, Object>) child;
            }
        }
        return null;
    }

    /**
     * 依次选取非空白的路径或展示名。
     *
     * @param values 按优先级排列的候选值
     * @return 首个去除首尾空白的文本，无有效项时为空
     */
    private String firstText(String... values) {
        for (String value : values) {
            if (value != null && !value.trim().isEmpty()) return value.trim();
        }
        return null;
    }
}
