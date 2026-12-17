package com.hengshucredit.rule.server.service;

import com.alibaba.fastjson.JSONObject;
import com.hengshucredit.rule.model.dto.ResolutionPlan;
import com.hengshucredit.rule.model.dto.ResolvedField;
import com.hengshucredit.rule.model.dto.RuleTestSchemaRequest;
import com.hengshucredit.rule.model.entity.RuleDefinition;
import com.hengshucredit.rule.model.entity.RuleDefinitionContent;
import com.hengshucredit.rule.model.entity.RuleDefinitionInputField;
import com.hengshucredit.rule.model.entity.RuleDefinitionOutputField;
import com.hengshucredit.rule.model.entity.RuleModel;
import com.hengshucredit.rule.model.entity.RuleModelInputField;
import com.hengshucredit.rule.model.entity.RuleModelOutputField;
import com.hengshucredit.rule.model.entity.RuleVariable;
import org.springframework.stereotype.Service;

import jakarta.annotation.Resource;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 规则、模型和变量共用的字段依赖解析入口。
 * 具体依赖展开委托给 RuleFieldAnalyzer，避免测试、持久化和执行维护平行规则。
 */
@Service
public class FieldDependencyResolver {
    @Resource @org.springframework.context.annotation.Lazy private ResourceVersionService resourceVersions;

    @Resource
    private RuleDefinitionService definitionService;

    @Resource
    private RuleModelService modelService;

    @Resource
    private RuleVariableService variableService;

    @Resource
    private RuleFieldAnalyzer ruleFieldAnalyzer;

    @Resource
    private RuleExperimentService experimentService;

    /**
     * 按资源类型选择字段解析入口。调用入口见 {@code RuleTestSchemaService.build}。
     *
     * @param request 测试输入结构请求
     * @return 解析方案
     */
    public ResolutionPlan resolve(RuleTestSchemaRequest request) {
        if (request == null || !hasText(request.getTargetType())) {
            throw new IllegalArgumentException("targetType不能为空");
        }
        String targetType = request.getTargetType().trim().toUpperCase(Locale.ROOT);
        if ("RULE".equals(targetType)) {
            return resolveRule(request);
        }
        if ("MODEL".equals(targetType)) {
            return resolveModel(request);
        }
        if ("VARIABLE".equals(targetType)) {
            return resolveVariable(request);
        }
        if ("EXPERIMENT".equals(targetType)) {
            return resolveExperiment(request);
        }
        throw new IllegalArgumentException("不支持的targetType: " + request.getTargetType());
    }

    /**
     * 解析规则使用的输入输出及间接依赖。供 {@code resolve} 使用。
     *
     * @param request 测试输入结构请求
     * @return 解析方案
     */
    private ResolutionPlan resolveRule(RuleTestSchemaRequest request) {
        Long definitionId = request.getTargetId();
        List<RuleDefinitionInputField> inputs;
        List<RuleDefinitionOutputField> outputs;
        if (hasText(request.getModelJson())) {
            Long projectId = request.getProjectId();
            String modelType = request.getModelType();
            if (definitionId != null) {
                RuleDefinition definition = definitionService.getById(definitionId);
                if (definition != null) {
                    if (projectId == null) projectId = definition.getProjectId();
                    if (!hasText(modelType)) modelType = definition.getModelType();
                }
            }
            RuleFieldAnalyzer.ResolvedFields fields = ruleFieldAnalyzer.resolveFields(
                    definitionId, request.getModelJson(), modelType, projectId);
            inputs = fields.getInputFields();
            outputs = fields.getOutputFields();
        } else {
            requireTargetId(definitionId);
            RuleDefinition definition = definitionService.getById(definitionId);
            RuleDefinitionContent content = definitionService.getContent(definitionId);
            if (definition != null && content != null && hasText(content.getModelJson())) {
                RuleFieldAnalyzer.ResolvedFields fields = ruleFieldAnalyzer.resolveFields(
                        definitionId, content.getModelJson(), definition.getModelType(), definition.getProjectId());
                inputs = fields.getInputFields();
                outputs = fields.getOutputFields();
            } else {
                inputs = definitionService.listInputFields(definitionId);
                outputs = definitionService.listOutputFields(definitionId);
            }
        }
        return planFromRuleFields(inputs, outputs);
    }

    /**
     * 从模型配置提取需要的业务输入。供 {@code resolve} 使用。
     *
     * @param request 测试输入结构请求
     * @return 解析方案
     */
    private ResolutionPlan resolveModel(RuleTestSchemaRequest request) {
        Long modelId = request.getTargetId();
        requireTargetId(modelId);
        RuleModel model = modelService.getDetail(modelId);
        if (model == null) {
            throw new IllegalArgumentException("模型不存在: " + modelId);
        }
        List<RuleDefinitionInputField> rawInputs = new ArrayList<>();
        for (RuleModelInputField field : safe(modelService.listInputFields(modelId))) {
            rawInputs.addAll(copyModelInputDependencies(field));
        }
        List<RuleDefinitionInputField> inputs = ruleFieldAnalyzer.resolveInputFields(rawInputs, model.getProjectId());
        ResolutionPlan plan = new ResolutionPlan();
        plan.setExternalInputs(toResolvedInputs(inputs));
        List<ResolvedField> outputs = new ArrayList<>();
        for (RuleModelOutputField field : safe(modelService.listOutputFields(modelId))) {
            outputs.add(toResolved(field));
        }
        plan.setOutputs(outputs);
        return plan;
    }

    /**
     * 从冻结模型提取字段，避免读取最新配置。调用入口见 {@code RuleTestSchemaService.buildModelSnapshot}。
     *
     * @param model 模型配置与文件信息
     * @param snapshot 本次执行使用的冻结资源快照
     * @return 解析方案
     */
    public ResolutionPlan resolveModelSnapshot(RuleModel model,
            com.hengshucredit.rule.server.artifact.ArtifactRuntimeSnapshotService.RuntimeSnapshot snapshot) {
        ResolutionPlan plan = resolveRuleFields(ruleFieldAnalyzer.resolveFrozenModelInputFields(model, snapshot),
                List.of(), snapshot.getVariables());
        List<ResolvedField> outputs = new ArrayList<>();
        for (RuleModelOutputField output : model.getOutputFields()) {
            ResolvedField field = toResolved(output);
            field.setRefId(output.getId()); field.setRefType("MODEL_OUTPUT");
            field.setScriptName(firstText(output.getFieldName(), output.getFeatureName(), output.getScriptName()));
            outputs.add(field);
        }
        plan.setOutputs(outputs);
        return plan;
    }

    /**
     * 汇总变量来源依赖的字段。供 {@code resolve} 使用。
     *
     * @param request 测试输入结构请求
     * @return 解析方案
     */
    private ResolutionPlan resolveVariable(RuleTestSchemaRequest request) {
        Long variableId = request.getTargetId();
        requireTargetId(variableId);
        RuleVariable variable = variableService.getById(variableId);
        if (variable == null) {
            throw new IllegalArgumentException("变量不存在: " + variableId);
        }
        RuleDefinitionInputField root = new RuleDefinitionInputField();
        root.setVarId(variable.getId());
        root.setRefType("CONSTANT".equals(variable.getVarSource()) ? "CONSTANT" : "VARIABLE");
        root.setFieldName(variable.getVarCode());
        root.setFieldLabel(variable.getVarLabel());
        root.setScriptName(firstText(variable.getScriptName(), variable.getVarCode()));
        root.setFieldType(variable.getVarType());
        root.setDefaultValue(variable.getDefaultValue());
        root.setStatus(1);

        ResolutionPlan plan = new ResolutionPlan();
        plan.setExternalInputs(toResolvedInputs(ruleFieldAnalyzer.resolveInputFields(
                Collections.singletonList(root), variable.getProjectId())));
        ResolvedField variableField = toResolved(root);
        variableField.setSourceType(variable.getVarSource());
        plan.setOutputs(Collections.singletonList(variableField));
        if (!"INPUT".equals(variable.getVarSource()) && !"CONSTANT".equals(variable.getVarSource())) {
            plan.setRuntimeNodes(Collections.singletonList(variableField));
        }
        return plan;
    }

    /**
     * 合并实验所关联规则的入参。供 {@code resolve} 使用。
     *
     * @param request 测试输入结构请求
     * @return 解析方案
     */
    private ResolutionPlan resolveExperiment(RuleTestSchemaRequest request) {
        Long experimentId = request.getTargetId();
        requireTargetId(experimentId);
        RuleFieldAnalyzer.ResolvedFields fields = "FIXED".equals(request.getVersionMode())
                ? experimentService.resolveVersionTestFields(experimentId, request.getVersionId())
                : experimentService.resolveTestFields(experimentId);
        return planFromRuleFields(fields.getInputFields(), fields.getOutputFields());
    }

    /**
     * 解析尚未保存的衍生变量依赖。调用入口见 {@code RuleTestSchemaService.buildDerivedDraft}。
     *
     * @param variable 变量定义和取值来源配置
     * @return 解析方案
     */
    public ResolutionPlan resolveDerivedDraft(RuleVariable variable) {
        if (variable == null || !"DERIVED".equals(variable.getVarSource())) {
            throw new IllegalArgumentException("仅支持生成衍生字段草稿的上游结构");
        }
        JSONObject config = com.alibaba.fastjson.JSON.parseObject(variable.getSourceConfig());
        com.hengshucredit.rule.server.derived.DerivedVariableConfig.validate(config);
        List<RuleDefinitionInputField> inputs = new ArrayList<>();
        Map<String, String> paths = variableService.buildRefScriptNameMap(variable.getProjectId());
        for (JSONObject operand : com.hengshucredit.rule.server.derived.DerivedVariableConfig.currentInputs(config)) {
            for (var reference : OperandDependencyCollector.collectReferences(operand)) {
                if (reference.getVersionId() != null) continue;
                if ("FUNCTION".equals(reference.getRefType())) continue;
                String path = paths.get(reference.getRefType() + ":" + reference.getRefId());
                if (path == null) throw new IllegalArgumentException("衍生上游引用字段不可用");
                RuleDefinitionInputField field = new RuleDefinitionInputField();
                field.setVarId(reference.getRefId()); field.setRefType(reference.getRefType());
                field.setFieldName(path); field.setScriptName(path); field.setStatus(1);
                inputs.add(field);
            }
        }
        ResolutionPlan plan = planFromRuleFields(ruleFieldAnalyzer.resolveInputFields(inputs, variable.getProjectId()), List.of());
        if (resourceVersions != null) for (RuleDefinitionInputField field : resourceVersions.inputs(config, variable.getProjectId()))
            plan.getExternalInputs().add(toResolved(field));
        return plan;
    }

    /**
     * 从规则字段建立输入依赖解析方案。供 {@code resolveRule} 使用。
     *
     * @param inputs 规则输入字段集合
     * @param outputs 规则输出字段集合
     * @return 解析方案
     */
    private ResolutionPlan planFromRuleFields(List<RuleDefinitionInputField> inputs,
                                               List<RuleDefinitionOutputField> outputs) {
        return resolveRuleFields(inputs, outputs, null);
    }

    /**
     * 读取指定规则使用的字段信息。
     * A non-null frozen variable list is a closed namespace, including an empty list.
     * <p>调用入口见 {@code planFromRuleFields}。
     *
     * @param inputs 规则输入字段集合
     * @param outputs 规则输出字段集合
     * @param frozenVariables 冻结变量
     * @return 解析方案
     */
    public ResolutionPlan resolveRuleFields(List<RuleDefinitionInputField> inputs,
                                            List<RuleDefinitionOutputField> outputs,
                                            List<RuleVariable> frozenVariables) {
        ResolutionPlan plan = new ResolutionPlan();
        List<RuleDefinitionInputField> externalInputs = new ArrayList<>();
        List<ResolvedField> runtimeNodes = new ArrayList<>();
        for (RuleDefinitionInputField field : safe(inputs)) {
            RuleVariable variable = runtimeSourceVariable(field, frozenVariables);
            if (variable == null) {
                externalInputs.add(field);
                continue;
            }
            ResolvedField runtimeNode = toResolved(field);
            runtimeNode.setSourceType(variable.getVarSource());
            runtimeNodes.add(runtimeNode);
        }
        plan.setExternalInputs(toResolvedInputs(externalInputs));
        plan.setRuntimeNodes(runtimeNodes);
        List<ResolvedField> resolvedOutputs = new ArrayList<>();
        for (RuleDefinitionOutputField field : safe(outputs)) {
            resolvedOutputs.add(toResolved(field));
        }
        plan.setOutputs(resolvedOutputs);
        return plan;
    }

    /**
     * 将来源变量转换为运行时字段表示。供 {@code resolveRuleFields} 使用。
     *
     * @param field 规则输入字段契约
     * @param frozenVariables 冻结变量
     * @return 变量定义及取值来源，无可用值时返回 null
     */
    private RuleVariable runtimeSourceVariable(
            RuleDefinitionInputField field, List<RuleVariable> frozenVariables) {
        if (field == null || field.getVarId() == null
                || (!"VARIABLE".equalsIgnoreCase(field.getRefType())
                && !"CONSTANT".equalsIgnoreCase(field.getRefType()))
                || (frozenVariables == null && variableService == null)) {
            return null;
        }
        RuleVariable variable = frozenVariables == null ? variableService.getById(field.getVarId())
                : frozenVariables.stream().filter(item -> field.getVarId().equals(item.getId())).findFirst().orElse(null);
        if (variable == null || !hasText(variable.getVarSource())) {
            return null;
        }
        String source = variable.getVarSource().trim().toUpperCase(Locale.ROOT);
        if (!"CONSTANT".equals(source) && !"LIST".equals(source) && !"API".equals(source)
                && !"DB".equals(source) && !"SFTP".equals(source) && !"DERIVED".equals(source) && !"ENGINE".equals(source)) {
            return null;
        }
        if (!Integer.valueOf(1).equals(variable.getStatus())) {
            throw new IllegalArgumentException(
                    "运行来源变量已停用: VARIABLE:" + field.getVarId());
        }
        return variable;
    }

    /**
     * 将解析结果转换成可绑定的输入清单。供 {@code resolveModel} 使用。
     *
     * @param inputs 规则输入字段集合
     * @return 已解析字段列表
     */
    private List<ResolvedField> toResolvedInputs(List<RuleDefinitionInputField> inputs) {
        Map<String, ResolvedField> dedup = new LinkedHashMap<>();
        for (RuleDefinitionInputField field : safe(inputs)) {
            ResolvedField resolved = toResolved(field);
            String key = (resolved.getRefType() == null ? "" : resolved.getRefType()) + ":"
                    + (resolved.getRefId() == null ? resolved.getScriptName() : resolved.getRefId());
            dedup.putIfAbsent(key, resolved);
        }
        return new ArrayList<>(dedup.values());
    }

    /**
     * 将字段转换为统一的依赖描述。供 {@code resolveModel} 使用。
     *
     * @param field 规则输入字段契约
     * @return 已解析字段
     */
    private ResolvedField toResolved(RuleDefinitionInputField field) {
        ResolvedField resolved = baseResolved(field.getVarId(), field.getRefType(), field.getFieldName(),
                field.getFieldLabel(), field.getScriptName(), field.getFieldType());
        resolved.setDefaultValue(field.getDefaultValue());
        resolved.setExampleValue(field.getExampleValue());
        resolved.setValidValues(field.getValidValues());
        resolved.setSourceType(sourceType(field.getRefType()));
        return resolved;
    }

    /**
     * 将字段转换为统一的依赖描述。供 {@code resolveModel} 使用。
     *
     * @param field 规则输出字段契约
     * @return 已解析字段
     */
    private ResolvedField toResolved(RuleDefinitionOutputField field) {
        ResolvedField resolved = baseResolved(field.getVarId(), field.getRefType(), field.getFieldName(),
                field.getFieldLabel(), field.getScriptName(), field.getFieldType());
        resolved.setValidValues(field.getValidValues());
        resolved.setSourceType(sourceType(field.getRefType()));
        return resolved;
    }

    /**
     * 将字段转换为统一的依赖描述。供 {@code resolveModel} 使用。
     *
     * @param field 模型输出字段描述
     * @return 已解析字段
     */
    private ResolvedField toResolved(RuleModelOutputField field) {
        ResolvedField resolved = baseResolved(field.getVarId(), field.getRefType(), field.getFieldName(),
                field.getFieldLabel(), field.getScriptName(), field.getFieldType());
        resolved.setSourceType("MODEL_OUTPUT");
        return resolved;
    }

    /**
     * 填写规则与模型字段共用的元数据。供 {@code toResolved} 使用。
     *
     * @param refId 被引用资源的主键
     * @param refType 与引用主键配套的资源类型
     * @param code 业务编码
     * @param label 对外展示的标签
     * @param scriptName 规则脚本中的字段名
     * @param valueType 值类型
     * @return 已解析字段
     */
    private ResolvedField baseResolved(Long refId, String refType, String code, String label,
                                       String scriptName, String valueType) {
        ResolvedField field = new ResolvedField();
        field.setRefId(refId);
        field.setRefType(refType);
        field.setCode(firstText(scriptName, code));
        field.setLabel(firstText(label, code, scriptName));
        field.setScriptName(firstText(scriptName, code));
        field.setValueType(valueType);
        return field;
    }

    /**
     * 复制模型输入定义以供后续补充元数据。供 {@code copyModelInputDependencies} 使用。
     *
     * @param source 模型输入字段描述
     * @return 规则输入字段
     */
    private RuleDefinitionInputField copyModelInput(RuleModelInputField source) {
        RuleDefinitionInputField field = new RuleDefinitionInputField();
        field.setVarId(source.getVarId());
        field.setRefType(source.getRefType());
        field.setFieldName(source.getFieldName());
        field.setFieldLabel(source.getFieldLabel());
        field.setScriptName(source.getScriptName());
        field.setFieldType(source.getFieldType());
        field.setDefaultValue(source.getDefaultValue());
        field.setValidValues(source.getValidValues());
        field.setStatus(source.getStatus());
        return field;
    }

    /**
     * 复制模型输入所需的上游依赖。供 {@code resolveModel} 使用。
     *
     * @param source 模型输入字段描述
     * @return 规则输入字段列表
     */
    private List<RuleDefinitionInputField> copyModelInputDependencies(RuleModelInputField source) {
        if (!hasText(source.getSourceOperand())) {
            return Collections.singletonList(copyModelInput(source));
        }
        List<RuleDefinitionInputField> dependencies = new ArrayList<>();
        for (JSONObject operand : OperandValueResolver.collectReferences(source.getSourceOperand())) {
            if ("FIXED".equals(operand.getString("versionMode"))) continue;
            String refType = firstText(operand.getString("refType"), "VARIABLE");
            if ("CONSTANT".equalsIgnoreCase(refType)) continue;
            String path = firstText(operand.getString("value"), operand.getString("code"));
            if (!hasText(path)) continue;
            RuleDefinitionInputField dependency = new RuleDefinitionInputField();
            dependency.setVarId(operand.getLong("refId"));
            dependency.setRefType(refType.toUpperCase(Locale.ROOT));
            dependency.setFieldName(path);
            dependency.setFieldLabel(firstText(operand.getString("label"), path));
            dependency.setScriptName(path);
            dependency.setFieldType(source.getFieldType());
            dependency.setStatus(1);
            dependencies.add(dependency);
        }
        if (resourceVersions != null) dependencies.addAll(resourceVersions.inputs(com.alibaba.fastjson.JSON.parse(source.getSourceOperand()), null));
        return dependencies;
    }

    /**
     * 确定当前引用所属的来源类型。供 {@code toResolved} 使用。
     *
     * @param refType 与引用主键配套的资源类型，分支判断包括{@code DATA_OBJECT}、{@code CONSTANT}、{@code MODEL}、{@code MODEL_OUTPUT}
     * @return 当前引用所属的来源类型
     */
    private String sourceType(String refType) {
        if ("DATA_OBJECT".equals(refType)) return "DATA_OBJECT";
        if ("CONSTANT".equals(refType)) return "CONSTANT";
        if ("MODEL".equals(refType) || "MODEL_OUTPUT".equals(refType)) return "MODEL";
        return "INPUT";
    }

    /**
     * 检查调用目标已明确指定资源主键。供 {@code resolveRule} 使用。
     *
     * @param targetId 目标记录主键
     * @throws IllegalArgumentException targetId不能为空
     */
    private void requireTargetId(Long targetId) {
        if (targetId == null) throw new IllegalArgumentException("targetId不能为空");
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

    /**
     * 按调用方传入的顺序选择首个有效文本。
     *
     * @param values 同一上下文中的值集合
     * @return 按顺序找到的首个有效文本
     */
    private static String firstText(String... values) {
        for (String value : values) {
            if (hasText(value)) return value.trim();
        }
        return null;
    }

    /**
     * 将缺省集合按空集合处理。供 {@code resolveModel} 使用。
     *
     * @param <T> 调用方约定的返回值类型
     * @param values 输入值集合
     * @return 可遍历的字段列表
     */
    private static <T> List<T> safe(List<T> values) {
        return values == null ? Collections.emptyList() : values;
    }
}
