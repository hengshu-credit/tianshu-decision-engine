package com.hengshucredit.rule.server.service;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.hengshucredit.rule.core.compiler.VarContext;
import com.hengshucredit.rule.model.dto.ResolutionPlan;
import com.hengshucredit.rule.model.dto.ResolvedField;
import com.hengshucredit.rule.model.dto.RuleExecuteResult;
import com.hengshucredit.rule.model.dto.RuleExpressionRequest;
import com.hengshucredit.rule.model.dto.RuleTestSchema;
import com.hengshucredit.rule.model.entity.RuleDefinition;
import com.hengshucredit.rule.model.entity.RuleDefinitionInputField;
import com.hengshucredit.rule.model.entity.RuleListLibrary;
import com.hengshucredit.rule.model.entity.RuleVariable;
import org.springframework.stereotype.Service;

import jakarta.annotation.Resource;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 只针对当前结构化表达式生成测试字段并执行，不读取或执行规则内容。 */
@Service
public class RuleExpressionTestService {
    @Resource private ResourceVersionService resourceVersions;

    private static final String MODE_CURRENT = "CURRENT";
    private static final String MODE_DEEP = "DEEP";
    private static final String LIST_QUERY_VALUE = "__expressionListQueryValue";

    @Resource
    private RuleDefinitionService definitionService;

    @Resource
    private RuleVariableService variableService;

    @Resource
    private RuleFunctionService functionService;

    @Resource
    private RuleListService ruleListService;

    @Resource
    private ListMatchMatrix listMatchMatrix;

    @Resource
    private RuleFieldAnalyzer ruleFieldAnalyzer;

    @Resource
    private RuleTestSchemaService testSchemaService;

    @Resource
    private VariableSourceResolver variableSourceResolver;

    /**
     * 按 CURRENT 或 DEEP 模式分析依赖，补充名单查询节点并生成测试表单。
     *
     * @param request 指定规则上下文、解析模式及当前表达式节点的测试请求
     * @return 需要填写的输入、运行节点、示例和诊断
     */
    public RuleTestSchema buildSchema(RuleExpressionRequest request) {
        ExpressionContext context = context(request);
        ResolutionPlan plan = MODE_DEEP.equals(context.mode)
                ? deepPlan(context) : currentPlan(context);
        appendListQueryPlan(plan, context);
        if (resourceVersions != null) for (RuleDefinitionInputField field : resourceVersions.inputs(context.operand, context.definition.getProjectId()))
            if (plan.getExternalInputs().stream().noneMatch(existing -> java.util.Objects.equals(existing.getScriptName(), field.getScriptName())))
                plan.getExternalInputs().add(toResolved(field));
        return testSchemaService.build(plan);
    }

    /**
     * 只执行当前表达式，按解析模式准备参数并记录本次耗时与失败原因。
     *
     * @param request 指定规则上下文、解析模式及当前表达式节点的测试请求
     * @return 表达式值和计算状态，不修改规则设计
     */
    public RuleExecuteResult execute(RuleExpressionRequest request) {
        long started = System.currentTimeMillis();
        RuleExecuteResult result = new RuleExecuteResult();
        try {
            ExpressionContext context = context(request);
            Map<String, Object> values = new LinkedHashMap<>();
            if (request.getParams() != null) values.putAll(request.getParams());
            VariableResolveOptions versionOptions = VariableResolveOptions.consoleTest();
            try (var versions = resourceVersions == null ? null : resourceVersions.bind(context.definition.getProjectId(), values, versionOptions)) {
            if (MODE_DEEP.equals(context.mode)) {
                VariableResolveOptions options = VariableResolveOptions.consoleTest();
                options.setForceRefreshSource(true);
                options.setRequiredNamesUpstreamOnly(true);
                options.setRequiredScriptNames(requiredScriptNames(context));
                variableSourceResolver.resolveInto(context.definition.getProjectId(), values, options);
            }
            Object value;
            if ("LIST_QUERY".equals(context.operand.getString("kind"))) {
                value = executeListQuery(context.operand, values);
            } else {
                Map<String, Object> referenceValues = OperandValueResolver.buildReferenceValues(
                        context.referencePaths, values, context.constantValues);
                value = OperandValueResolver.resolve(context.operand, values, referenceValues,
                        (functionId, functionCode, args) -> functionService.invoke(functionId, args));
            }
            result.setSuccess(true);
            result.setResult(value);
            }
        } catch (RuntimeException e) {
            result.setSuccess(false);
            result.setErrorMessage(e.getMessage() == null ? "表达式测试失败" : e.getMessage());
        }
        result.setExecuteTimeMs(System.currentTimeMillis() - started);
        return result;
    }

    /**
     * 把表达式直接引用的字段作为手工输入，按字段身份去重。
     *
     * @param context 已解析项目资源及表达式引用的试算环境
     * @return 仅涵盖当前层的输入计划
     */
    private ResolutionPlan currentPlan(ExpressionContext context) {
        ResolutionPlan plan = new ResolutionPlan();
        Map<String, ResolvedField> inputs = new LinkedHashMap<>();
        for (JSONObject reference : context.references) {
            ResolvedField field = directField(reference, context);
            if (field == null || "CONSTANT".equals(field.getRefType())) continue;
            inputs.putIfAbsent(fieldKey(field), field);
        }
        plan.setExternalInputs(new ArrayList<>(inputs.values()));
        return plan;
    }

    /**
     * 将名单查询所需的额外字段和匹配逻辑节点合并到原计划。
     *
     * @param plan 待补充的依赖解析结果
     * @param context 已解析项目资源及表达式引用的试算环境
     */
    private void appendListQueryPlan(ResolutionPlan plan, ExpressionContext context) {
        if (!"LIST_QUERY".equals(context.operand.getString("kind"))) return;
        ResolvedField input = new ResolvedField();
        input.setRefType("PATH");
        input.setCode(LIST_QUERY_VALUE);
        input.setLabel("待匹配值");
        input.setScriptName(LIST_QUERY_VALUE);
        input.setValueType("STRING");
        input.setSourceType("INPUT");
        plan.getExternalInputs().add(input);

        ResolvedField runtimeNode = new ResolvedField();
        JSONArray listIds = context.operand.getJSONArray("listIds");
        runtimeNode.setRefId(listIds == null || listIds.isEmpty() ? null : listIds.getLong(0));
        runtimeNode.setRefType("LIST_QUERY");
        runtimeNode.setCode("listMatch");
        runtimeNode.setLabel("名单匹配");
        runtimeNode.setScriptName("listMatch");
        runtimeNode.setValueType("BOOLEAN");
        runtimeNode.setSourceType("LIST");
        plan.getRuntimeNodes().add(runtimeNode);
        plan.getDiagnostics().add("名单查询测试会真实匹配名单数据");
    }

    /**
     * 从操作数解析匹配值、名单主键和组合方式，再执行名单查询。
     *
     * @param operand 需要解析的结构化操作数
     * @param values 当前输入或选项集合
     * @return 当前输入对应的名单匹配结论
     */
    private Object executeListQuery(JSONObject operand, Map<String, Object> values) {
        Object queryValue = values.get(LIST_QUERY_VALUE);
        if (queryValue == null || String.valueOf(queryValue).trim().isEmpty()) {
            throw new IllegalArgumentException("名单查询待匹配值不能为空");
        }
        return listMatchMatrix.match(longValues(operand.getJSONArray("listIds")),
                Collections.singletonList(queryValue), operand.getString("combinationMode"),
                operand.getString("matchMode"), stringValues(operand.getJSONArray("itemTypes")), null);
    }

    /**
     * 递归展开表达式引用的真实上游并区分引擎计算节点。
     *
     * @param context 已解析项目资源及表达式引用的试算环境
     * @return 外部输入和运行时节点分离的依赖计划
     */
    private ResolutionPlan deepPlan(ExpressionContext context) {
        ResolutionPlan plan = new ResolutionPlan();
        Map<String, ResolvedField> directPaths = new LinkedHashMap<>();
        List<RuleDefinitionInputField> managedInputs = new ArrayList<>();
        Map<String, ResolvedField> runtimeNodes = new LinkedHashMap<>();
        for (JSONObject reference : context.references) {
            ResolvedField field = directField(reference, context);
            if (field == null || "CONSTANT".equals(field.getRefType())) continue;
            if ("PATH".equals(reference.getString("kind"))) {
                directPaths.putIfAbsent(fieldKey(field), field);
                continue;
            }
            managedInputs.add(toInputField(field));
            ResolvedField runtimeNode = runtimeNode(field);
            if (runtimeNode != null) runtimeNodes.putIfAbsent(fieldKey(runtimeNode), runtimeNode);
        }
        Map<String, ResolvedField> externalInputs = new LinkedHashMap<>(directPaths);
        for (RuleDefinitionInputField input : ruleFieldAnalyzer.resolveInputFields(
                managedInputs, context.definition.getProjectId())) {
            ResolvedField field = toResolved(input);
            externalInputs.putIfAbsent(fieldKey(field), field);
        }
        plan.setExternalInputs(new ArrayList<>(externalInputs.values()));
        plan.setRuntimeNodes(new ArrayList<>(runtimeNodes.values()));
        return plan;
    }

    /**
     * 按引用类型、主键和指定版本解析当前操作数所需字段，拒绝身份不完整的受管引用。
     *
     * @param reference 表达式中的受管字段引用
     * @param context 已解析项目资源及表达式引用的试算环境
     * @return 解析出的直接字段，无需作为独立输入时可为空
     */
    private ResolvedField directField(JSONObject reference, ExpressionContext context) {
        if (reference == null) return null;
        if (com.hengshucredit.rule.core.compiler.OperandVersion.fixedVersionId(reference) != null) {
            if (resourceVersions != null) resourceVersions.validate(reference, context.definition.getProjectId());
            // 固定版本来源由专门执行器解析，不能把当前同 ID 来源加入执行计划。
            if (!"INPUT".equals(reference.getString("varSource")) && !"PATH".equals(reference.getString("kind"))) return null;
            ResolvedField historical = new ResolvedField();
            historical.setRefType("PATH"); historical.setCode(reference.getString("code"));
            historical.setScriptName(reference.getString("code")); historical.setLabel(reference.getString("label"));
            historical.setValueType(reference.getString("valueType")); historical.setSourceType("INPUT");
            return historical;
        }
        String kind = reference.getString("kind");
        ResolvedField field = new ResolvedField();
        field.setCode(firstText(reference.getString("code"), reference.getString("value")));
        field.setLabel(firstText(reference.getString("label"), field.getCode()));
        field.setValueType(reference.getString("valueType"));
        if ("PATH".equals(kind)) {
            field.setRefType("PATH");
            field.setScriptName(firstText(reference.getString("value"), reference.getString("code")));
            field.setSourceType("INPUT");
            return field;
        }
        Long refId = reference.getLong("refId");
        String refType = upper(reference.getString("refType"));
        if (refId == null || refType == null) {
            throw new IllegalArgumentException("受管字段引用缺少 ID 或引用类型");
        }
        String key = refType + ":" + refId;
        if ("CONSTANT".equals(refType)) {
            if (!context.constantValues.containsKey(key)) {
                throw new IllegalArgumentException("常量引用不存在、已停用或值不合法，ID=" + refId);
            }
        } else if (!context.referencePaths.containsKey(key)) {
            throw new IllegalArgumentException("字段引用不存在或已停用，" + key);
        }
        field.setRefId(refId);
        field.setRefType(refType);
        field.setScriptName("CONSTANT".equals(refType)
                ? field.getCode() : context.referencePaths.get(key));
        field.setSourceType(sourceType(refType));
        return field;
    }

    /**
     * 将运行时解析的来源变量转成面向测试页的中间节点。
     *
     * @param field 当前处理的字段定义
     * @return 中间节点信息，普通直接输入可为空
     */
    private ResolvedField runtimeNode(ResolvedField field) {
        String sourceType = null;
        String label = field.getLabel();
        String valueType = field.getValueType();
        if ("VARIABLE".equals(field.getRefType())) {
            RuleVariable variable = variableService.getById(field.getRefId());
            if (variable != null && !"INPUT".equals(variable.getVarSource())
                    && !"CONSTANT".equals(variable.getVarSource())) {
                sourceType = variable.getVarSource();
                label = firstText(variable.getVarLabel(), label);
                valueType = firstText(variable.getVarType(), valueType);
            }
        } else if ("MODEL".equals(field.getRefType()) || "MODEL_OUTPUT".equals(field.getRefType())) {
            sourceType = "MODEL";
        }
        if (sourceType == null) return null;
        ResolvedField node = new ResolvedField();
        node.setRefId(field.getRefId());
        node.setRefType(field.getRefType());
        node.setCode(field.getCode());
        node.setLabel(label);
        node.setScriptName(field.getScriptName());
        node.setValueType(valueType);
        node.setSourceType(sourceType);
        return node;
    }

    /**
     * 从已验证的表达式引用收集执行阶段需要解析的脚本名称。
     *
     * @param context 已解析项目资源及表达式引用的试算环境
     * @return 去重后的目标脚本名集合
     */
    private Set<String> requiredScriptNames(ExpressionContext context) {
        Set<String> names = new LinkedHashSet<>();
        for (JSONObject reference : context.references) {
            if (!"REFERENCE".equals(reference.getString("kind"))) continue;
            if ("FIXED".equals(reference.getString("versionMode"))) continue;
            String refType = upper(reference.getString("refType"));
            Long refId = reference.getLong("refId");
            if (refType == null || refId == null || "CONSTANT".equals(refType)) continue;
            String name = context.referencePaths.get(refType + ":" + refId);
            if (name != null && !name.trim().isEmpty()) names.add(name);
        }
        return names;
    }

    /**
     * 将直接引用转换为字段分析器可展开的规则输入。
     *
     * @param source 表达式已定位的直接字段
     * @return 保留资源类型和主键的输入字段
     */
    private RuleDefinitionInputField toInputField(ResolvedField source) {
        RuleDefinitionInputField field = new RuleDefinitionInputField();
        field.setVarId(source.getRefId());
        field.setRefType(source.getRefType());
        field.setFieldName(source.getCode());
        field.setFieldLabel(source.getLabel());
        field.setScriptName(source.getScriptName());
        field.setFieldType(source.getValueType());
        field.setStatus(1);
        return field;
    }

    /**
     * 将规则输入中的默认值、示例与有效值转换为测试字段。
     *
     * @param source 依赖展开后的规则输入
     * @return 可在测试表单中展示的字段
     */
    private ResolvedField toResolved(RuleDefinitionInputField source) {
        ResolvedField field = new ResolvedField();
        field.setRefId(source.getVarId());
        field.setRefType(source.getRefType());
        field.setCode(firstText(source.getFieldName(), source.getScriptName()));
        field.setLabel(firstText(source.getFieldLabel(), source.getFieldName(), source.getScriptName()));
        field.setScriptName(firstText(source.getScriptName(), source.getFieldName()));
        field.setValueType(source.getFieldType());
        field.setDefaultValue(source.getDefaultValue());
        field.setExampleValue(source.getExampleValue());
        field.setValidValues(source.getValidValues());
        field.setSourceType(sourceType(source.getRefType()));
        return field;
    }

    /**
     * 校验规则、解析模式和操作数，装配项目可见的引用路径、常量值和函数上下文。
     *
     * @param request 指定规则上下文、解析模式及当前表达式节点的测试请求
     * @return 只服务于本次表达式试算的环境
     */
    private ExpressionContext context(RuleExpressionRequest request) {
        if (request == null || request.getRuleId() == null) {
            throw new IllegalArgumentException("规则 ID 不能为空");
        }
        RuleDefinition definition = definitionService.getById(request.getRuleId());
        if (definition == null) throw new IllegalArgumentException("规则定义不存在");
        if (request.getOperand() == null || request.getOperand().isEmpty()) {
            throw new IllegalArgumentException("表达式不能为空");
        }
        String mode = upper(request.getResolutionMode());
        if (mode == null || mode.isEmpty()) mode = MODE_CURRENT;
        if (!MODE_CURRENT.equals(mode) && !MODE_DEEP.equals(mode)) {
            throw new IllegalArgumentException("不支持的表达式测试模式: " + request.getResolutionMode());
        }
        ExpressionContext context = new ExpressionContext();
        context.definition = definition;
        context.mode = mode;
        context.operand = (JSONObject) JSON.toJSON(request.getOperand());
        context.references = OperandValueResolver.collectReferences(JSON.toJSONString(request.getOperand()));
        context.referencePaths = variableService.buildRefScriptNameMap(definition.getProjectId());
        context.constantValues = variableService.buildRefConstantValueMap(definition.getProjectId());
        context.functions = functionService.buildCompileMetadata(definition.getProjectId()).context(Map.of(), Map.of());
        for (JSONObject reference : context.references) {
            directField(reference, context);
        }
        validateManagedNodes(context.operand, context);
        return context;
    }

    /**
     * 沿操作数结构递归核验受管函数、字段、名单和嵌套表达式的合法性。
     *
     * @param operand 需要解析的结构化操作数
     * @param context 已解析项目资源及表达式引用的试算环境
     */
    private void validateManagedNodes(JSONObject operand, ExpressionContext context) {
        if (operand == null) return;
        String kind = operand.getString("kind");
        if (com.hengshucredit.rule.core.compiler.OperandVersion.fixedVersionId(operand) != null) {
            if (resourceVersions != null) resourceVersions.validate(operand, context.definition.getProjectId());
            if ("FUNCTION".equals(kind)) validateChildren(operand.getJSONArray("args"), context);
            return;
        }
        if ("FUNCTION".equals(kind)) {
            Long functionId = operand.getLong("functionId");
            JSONArray args = operand.getJSONArray("args");
            context.functions.resolveFunction(functionId, args == null ? 0 : args.size());
            validateChildren(args, context);
            return;
        }
        if ("LIST_QUERY".equals(kind)) {
            validateListQuery(operand, context.definition.getProjectId());
            return;
        }
        if ("OPERATION".equals(kind)) {
            JSONArray terms = operand.getJSONArray("terms");
            if (terms != null) {
                for (int i = 0; i < terms.size(); i++) {
                    JSONObject term = terms.getJSONObject(i);
                    validateManagedNodes(term == null ? null : term.getJSONObject("operand"), context);
                }
            }
            return;
        }
        if ("ARRAY".equals(kind)) {
            validateChildren(operand.getJSONArray("items"), context);
        } else if ("ACCESS".equals(kind)) {
            validateManagedNodes(operand.getJSONObject("target"), context);
            validateManagedNodes(operand.getJSONObject("accessor"), context);
        } else if ("CAST".equals(kind)) {
            validateManagedNodes(operand.getJSONObject("operand"), context);
        }
    }

    /**
     * 对数组中的每一项递归检查受管节点，未配置时跳过。
     *
     * @param children 参数、运算项或子条件数组
     * @param context 已解析项目资源及表达式引用的试算环境
     */
    private void validateChildren(JSONArray children, ExpressionContext context) {
        if (children == null) return;
        for (int i = 0; i < children.size(); i++) {
            validateManagedNodes(children.getJSONObject(i), context);
        }
    }

    /**
     * 检查名单查询至少指定一个名单，核对状态、作用域和查询字段。
     *
     * @param operand 需要解析的结构化操作数
     * @param projectId 当前业务所属项目主键
     */
    private void validateListQuery(JSONObject operand, Long projectId) {
        JSONArray listIds = operand.getJSONArray("listIds");
        if (listIds == null || listIds.isEmpty()) {
            throw new IllegalArgumentException("名单查询至少选择一个名单");
        }
        if (firstText(operand.getString("combinationMode")) == null) {
            throw new IllegalArgumentException("名单组合模式不能为空");
        }
        if (firstText(operand.getString("matchMode")) == null) {
            throw new IllegalArgumentException("名单匹配模式不能为空");
        }
        for (Long listId : longValues(listIds)) {
            RuleListLibrary library = ruleListService.getById(listId);
            boolean global = library != null && RuleListService.SCOPE_GLOBAL.equalsIgnoreCase(library.getScope());
            boolean projectOwned = library != null && projectId != null && projectId.equals(library.getProjectId());
            if (library == null || !Integer.valueOf(1).equals(library.getStatus()) || (!global && !projectOwned)) {
                throw new IllegalArgumentException("名单引用不存在或已停用，ID=" + listId);
            }
        }
    }

    /**
     * 从 JSON 数组读取可用于名单引用的长整数标识。
     *
     * @param values 当前输入或选项集合
     * @return 按输入次序取得的主键列表
     */
    private List<Long> longValues(JSONArray values) {
        List<Long> result = new ArrayList<>();
        if (values == null) return result;
        for (int i = 0; i < values.size(); i++) result.add(values.getLong(i));
        return result;
    }

    /**
     * 从 JSON 数组按原顺序提取文本参数。
     *
     * @param values 当前输入或选项集合
     * @return 用于名单查询的字符串列表
     */
    private List<String> stringValues(JSONArray values) {
        List<String> result = new ArrayList<>();
        if (values == null) return result;
        for (int i = 0; i < values.size(); i++) result.add(values.getString(i));
        return result;
    }

    /**
     * 优先用引用类型和主键定位字段，无主键时取脚本名或编码作为展示去重依据。
     *
     * @param field 当前处理的字段定义
     * @return 当前测试计划使用的去重键
     */
    private String fieldKey(ResolvedField field) {
        return firstText(field.getRefType(), "") + ":"
                + (field.getRefId() == null ? firstText(field.getScriptName(), field.getCode()) : field.getRefId());
    }

    /**
     * 从实际引用类型判断测试表单中的来源分类。
     *
     * @param refType 引用所属资源类型，与主键共同定位目标
     * @return 对应的数据对象、常量或其他来源类型
     */
    private String sourceType(String refType) {
        if ("DATA_OBJECT".equals(refType)) return "DATA_OBJECT";
        if ("CONSTANT".equals(refType)) return "CONSTANT";
        if ("MODEL".equals(refType) || "MODEL_OUTPUT".equals(refType)) return "MODEL";
        return "INPUT";
    }

    /**
     * 清理并统一解析模式等枚举标记。
     *
     * @param value 待检查的原始字段值
     * @return 大写的标记文本，null 保持为空
     */
    private String upper(String value) {
        return value == null ? null : value.trim().toUpperCase();
    }

    /**
     * 为字段路径和标签选择优先的可用文本。
     *
     * @param values 当前输入或选项集合
     * @return 去掉首尾空白的第一个非空值，均缺失时为空
     */
    private String firstText(String... values) {
        for (String value : values) {
            if (value != null && !value.trim().isEmpty()) return value.trim();
        }
        return null;
    }

    /** 单次表达式试算的规则身份、解析模式、直接引用与函数目录，避免依赖完整规则运行现场。 */
    private static class ExpressionContext {
        private RuleDefinition definition;
        private String mode;
        private JSONObject operand;
        private List<JSONObject> references;
        private Map<String, String> referencePaths;
        private Map<String, Object> constantValues;
        private VarContext functions;
    }
}
