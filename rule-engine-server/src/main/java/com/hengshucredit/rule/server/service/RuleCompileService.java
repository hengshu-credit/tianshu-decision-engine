package com.hengshucredit.rule.server.service;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.hengshucredit.rule.core.compiler.*;
import com.hengshucredit.rule.core.engine.QLExpressEngineFactory;
import com.hengshucredit.rule.core.script.QLScriptAnalysis;
import com.hengshucredit.rule.core.script.QLScriptAnalyzer;
import com.hengshucredit.rule.model.entity.RuleDefinition;
import com.hengshucredit.rule.model.entity.RuleDefinitionContent;
import com.hengshucredit.rule.server.mapper.RuleDefinitionContentMapper;
import org.springframework.stereotype.Service;

import jakarta.annotation.Resource;
import java.time.LocalDateTime;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/**
 * 服务端模型编译入口。把规则类型和项目内的资源映射交给 core 编译器。
 * 设计器预检、已保存工作区编译和单表达式试算对写入、调用环检查的要求不同，调用前先选入口。
 */
@Service
public class RuleCompileService {
    @Resource private ResourceVersionService resourceVersions;

    private final Map<String, RuleCompiler> compilers = new HashMap<>();

    @Resource
    private RuleDefinitionService definitionService;

    @Resource
    private RuleDefinitionContentMapper contentMapper;

    @Resource
    private RuleVariableService variableService;

    @Resource
    private RuleFunctionService functionService;

    @Resource
    private RuleCallCycleService ruleCallCycleService;
    @Resource
    private RuleReferenceNamespaceGuard referenceNamespaceGuard;

    /** 注册模型类型与编译器。实例会被多个请求共享，新增实现时将画布和中间状态限制在单次调用内。 */
    public RuleCompileService() {
        compilers.put("TABLE", new DecisionTableCompiler());
        compilers.put("TREE", new DecisionTreeCompiler());
        compilers.put("FLOW", new DecisionFlowCompiler());
        compilers.put("CROSS", new CrossTableCompiler());
        compilers.put("SCORE", new ScorecardCompiler());
        compilers.put("CROSS_ADV", new AdvancedCrossTableCompiler());
        compilers.put("SCORE_ADV", new AdvancedScorecardCompiler());
        compilers.put("SCRIPT", new ScriptPassthroughCompiler());
        compilers.put("RULE_SET", new RuleSetCompiler());
    }

    /**
     * 读取工作区并回写编译状态、脚本和时间。模型类型、调用环等前置检查失败时提前返回，
     * 不会写入新的编译状态。设计器的未保存画布应走预览入口。
     *
     * @param definitionId 规则定义主键，模型类型和项目均从定义读取
     * @return 本次编译结果。编译成功会切回 visual 模式，不生成发布版本
     */
    public CompileResult compile(Long definitionId) {
        RuleDefinition definition = definitionService.getById(definitionId);
        if (definition == null) {
            return CompileResult.fail("规则定义不存在");
        }

        RuleDefinitionContent content = definitionService.getContent(definitionId);
        if (content == null) {
            return CompileResult.fail("规则内容不存在");
        }
        requireLocalWorkspace(definition, content);

        RuleCompiler compiler = compilers.get(definition.getModelType());
        if (compiler == null) {
            return CompileResult.fail("暂不支持的模型类型: " + definition.getModelType());
        }

        String modelJson = content.getModelJson();
        CompileResult failure = validateDependencies(definitionId, definition.getProjectId(), modelJson, true);
        if (failure != null) return failure;

        CompileResult result = compiler.compile(modelJson, buildVarContext(definition.getProjectId()));
        content.setCompileStatus(result.isSuccess() ? 1 : 2);
        content.setCompiledScript(result.getCompiledScript());
        content.setCompiledType(result.getCompiledType());
        content.setCompileMessage(result.isSuccess() ? null : result.getErrorMessage());
        content.setCompileTime(LocalDateTime.now());
        if (result.isSuccess()) {
            content.setScriptMode("visual");
        }
        contentMapper.updateById(content);

        return result;
    }

    /**
     * 在编译前确认工作区中的引用可按当前环境资源主键解释。
     *
     * @param definition 目标规则定义及其项目归属
     * @param content 待编译的工作区内容
     */
    protected void requireLocalWorkspace(RuleDefinition definition, RuleDefinitionContent content) {
        referenceNamespaceGuard.requireLocalWorkspace(definition, content);
    }

    /**
     * 编译当前画布并检查规则调用环，供试算等需要可执行脚本的路径使用。不会修改工作区。
     *
     * @param definitionId 用于确定项目和调用环起点的规则定义主键
     * @param modelJson 当前画布序列化后的模型原文
     * @param modelType 可选类型编码，空白时使用已保存定义的模型类型
     * @return 编译结果，失败时由调用方处理诊断
     */
    public CompileResult compilePreview(Long definitionId, String modelJson, String modelType) {
        return compilePreview(definitionId, modelJson, modelType, true);
    }

    /**
     * 供预检生成脚本并静态解析 QL。此处跳过独立调用环检查，依赖问题由预检汇总。
     *
     * @param definitionId 所属规则定义主键
     * @param modelJson 待验证的完整模型文本
     * @param modelType 模型类型编码，例如 TABLE 或 SCRIPT，省略时使用定义值
     * @return 转换结果或首个 QL 解析错误，不执行脚本
     */
    public CompileResult compileSyntaxPreview(Long definitionId, String modelJson, String modelType) {
        CompileResult result = compilePreview(definitionId, modelJson, modelType, false);
        if (!result.isSuccess()) return result;
        QLScriptAnalysis analysis = new QLScriptAnalyzer().analyze(result.getCompiledScript());
        return analysis.getDiagnostics().stream()
                .filter(diagnostic -> "ERROR".equals(diagnostic.getSeverity()))
                .findFirst()
                .map(diagnostic -> CompileResult.fail("QL_PARSE_ERROR: " + diagnostic.getMessage()))
                .orElse(result);
    }

    /**
     * 编译未保存的画布，可在预览前检查调用环路及引用依赖。
     *
     * @param definitionId 规则定义主键
     * @param modelJson 待解析的规则模型 JSON 原文
     * @param modelType 选择规则编译和字段分析方式的设计器类型
     * @param validateCycle 是否在编译前一并检查循环调用
     * @return 生成的脚本或编译失败诊断，不覆盖工作区
     */
    private CompileResult compilePreview(Long definitionId, String modelJson, String modelType,
                                          boolean validateCycle) {
        RuleDefinition definition = definitionService.getById(definitionId);
        if (definition == null) {
            return CompileResult.fail("规则定义不存在");
        }
        if (modelJson == null || modelJson.trim().isEmpty()) {
            return CompileResult.fail("规则模型内容不能为空");
        }
        String effectiveType = modelType == null || modelType.trim().isEmpty()
                ? definition.getModelType() : modelType.trim().toUpperCase();
        RuleCompiler compiler = compilers.get(effectiveType);
        if (compiler == null) {
            return CompileResult.fail("暂不支持的模型类型: " + effectiveType);
        }
        CompileResult failure = validateDependencies(definitionId, definition.getProjectId(), modelJson, validateCycle);
        if (failure != null) return failure;
        return compiler.compile(modelJson, buildVarContext(definition.getProjectId()));
    }

    /**
     * 工作区编译和预览共用依赖检查。先检查调用环，再按当前项目核对固定版本。
     * 校验失败时尚未进入模型转换，工作区应保留原编译状态。
     *
     * @param definitionId 规则调用图的起点
     * @param projectId 资源版本可见范围所属的项目
     * @param modelJson 将要交给编译器的同一份设计原文
     * @param validateCycle 纯语法预览传 false，仍需验证模型中的固定版本
     * @return 首个阻断编译的诊断，通过时返回 null
     */
    private CompileResult validateDependencies(Long definitionId, Long projectId, String modelJson,
                                               boolean validateCycle) {
        if (validateCycle) {
            String cycleError = ruleCallCycleService.validateNoCycle(definitionId, modelJson);
            if (cycleError != null) return CompileResult.fail(cycleError);
        }
        if (resourceVersions != null) {
            try {
                resourceVersions.validate(JSON.parse(modelJson), projectId);
            } catch (IllegalArgumentException error) {
                return CompileResult.fail(error.getMessage());
            }
        }
        return null;
    }

    /**
     * 编译表达式编辑器中的单个操作数，不读取或改写规则内容和版本。
     *
     * @param definitionId 确定项目资源范围的规则定义主键
     * @param operand 结构化操作数，例如 {@code {"kind":"REFERENCE","refType":"VARIABLE","refId":17,"code":"age"}}
     * @return 可供试算的 QL 片段或引用诊断，实际取值留到执行阶段
     */
    public CompileResult compileExpression(Long definitionId, Map<String, Object> operand) {
        RuleDefinition definition = definitionService.getById(definitionId);
        if (definition == null) {
            return CompileResult.fail("规则定义不存在");
        }
        if (operand == null || operand.isEmpty()) {
            return CompileResult.fail("表达式不能为空");
        }
        try {
            Map<String, String> refIdToScriptName = variableService.buildRefScriptNameMap(definition.getProjectId());
            Map<Long, String> constantIdToExpression = variableService.buildRefConstantExpressionMap(definition.getProjectId());
            VarContext context = functionService.buildCompileMetadata(definition.getProjectId())
                    .context(refIdToScriptName, constantIdToExpression);
            JSONObject json = (JSONObject) JSON.toJSON(operand);
            if (resourceVersions != null) resourceVersions.validate(json, definition.getProjectId());
            validateExpressionReferences(json, refIdToScriptName, constantIdToExpression);
            return CompileResult.ok(OperandCompiler.compile(json, context), "QLEXPRESS");
        } catch (RuntimeException e) {
            return CompileResult.fail(e.getMessage() == null ? "表达式编译失败" : e.getMessage());
        }
    }

    /**
     * 逐层检查函数实参、运算项、访问器、转换和数组中的引用。已固定版本的非函数引用由资源版本校验处理，固定函数的实参仍需逐项检查。
     *
     * @param operand 需要解析的结构化操作数
     * @param refIdToScriptName 按引用主键解析脚本名称的索引
     * @param constantIdToExpression 按常量主键解析表达式的索引
     */
    private void validateExpressionReferences(JSONObject operand,
                                              Map<String, String> refIdToScriptName,
                                              Map<Long, String> constantIdToExpression) {
        if (operand == null) return;
        String kind = operand.getString("kind");
        if (OperandVersion.fixedVersionId(operand) != null && !"FUNCTION".equals(kind)) return;
        if ("REFERENCE".equals(kind)) {
            Long refId = operand.getLong("refId");
            String refType = operand.getString("refType");
            if (refId == null || refType == null || refType.trim().isEmpty()) {
                throw new IllegalArgumentException("受管字段引用缺少 ID 或引用类型");
            }
            if ("EXTERNAL_API".equalsIgnoreCase(refType)) {
                if (refId <= 0) throw new IllegalArgumentException("外数 API 引用 ID 必须是正整数");
                return;
            }
            if ("CONSTANT".equalsIgnoreCase(refType)) {
                if (!constantIdToExpression.containsKey(refId)) {
                    throw new IllegalArgumentException("常量引用不存在、已停用或值不合法，ID=" + refId);
                }
            } else {
                String key = refType.trim().toUpperCase() + ":" + refId;
                if (!refIdToScriptName.containsKey(key)) {
                    throw new IllegalArgumentException("字段引用不存在或已停用，" + key);
                }
            }
        }
        if ("FUNCTION".equals(kind)) {
            validateExpressionArray(operand.getJSONArray("args"), refIdToScriptName, constantIdToExpression);
        } else if ("OPERATION".equals(kind)) {
            JSONArray terms = operand.getJSONArray("terms");
            if (terms != null) {
                for (int i = 0; i < terms.size(); i++) {
                    JSONObject term = terms.getJSONObject(i);
                    validateExpressionReferences(term == null ? null : term.getJSONObject("operand"),
                            refIdToScriptName, constantIdToExpression);
                }
            }
        } else if ("ACCESS".equals(kind)) {
            validateExpressionReferences(operand.getJSONObject("target"), refIdToScriptName, constantIdToExpression);
            validateExpressionReferences(operand.getJSONObject("accessor"), refIdToScriptName, constantIdToExpression);
        } else if ("CAST".equals(kind)) {
            validateExpressionReferences(operand.getJSONObject("operand"), refIdToScriptName, constantIdToExpression);
        } else if ("ARRAY".equals(kind)) {
            validateExpressionArray(operand.getJSONArray("items"), refIdToScriptName, constantIdToExpression);
        }
    }

    /**
     * 对表达式数组的各子节点递归检查字段及常量引用。
     *
     * @param values 当前层的操作数数组
     * @param refIdToScriptName 按引用主键解析脚本名称的索引
     * @param constantIdToExpression 按常量主键解析表达式的索引
     */
    private void validateExpressionArray(JSONArray values,
                                         Map<String, String> refIdToScriptName,
                                         Map<Long, String> constantIdToExpression) {
        if (values == null) return;
        for (int i = 0; i < values.size(); i++) {
            validateExpressionReferences(values.getJSONObject(i), refIdToScriptName, constantIdToExpression);
        }
    }

    /**
     * 装载项目函数编译元信息并构造变量上下文。
     *
     * @param projectId 当前业务所属项目主键
     * @return 解析引用主键、脚本名和常量表达式所需的编译上下文
     */
    private VarContext buildVarContext(Long projectId) {
        return buildVarContext(projectId, functionService.buildCompileMetadata(projectId));
    }

    /**
     * 组装同一项目范围的字段、常量和函数元数据。可复用调用方已加载的函数签名。
     *
     * @param projectId 规则所属项目，按变量服务的可见范围加载资源
     * @param functions 本次编译使用的受管函数元数据
     * @return 只供本次编译使用的资源解析上下文
     */
    VarContext buildVarContext(Long projectId, RuleFunctionService.CompileMetadata functions) {
        Map<String, String> refIdToScriptName = variableService.buildRefScriptNameMap(projectId);
        Map<Long, String> constantIdToExpression = variableService.buildRefConstantExpressionMap(projectId);
        return functions.context(refIdToScriptName, constantIdToExpression);
    }

    /**
     * 兼容手写脚本校验。先编译，再以空参数实际试跑，按异常信息识别语法错误。
     * 仅需静态解析时使用 compileSyntaxPreview，避免触发执行。
     *
     * @param script 手写 QL 文本或含 script 字段的模型文本
     * @return 非语法类试跑异常仍可能返回成功，不代表业务输入可执行
     */
    public CompileResult validateScript(String script) {
        CompileResult compileResult = new ScriptPassthroughCompiler().compile(script);
        if (!compileResult.isSuccess()) {
            return compileResult;
        }
        String compiledScript = compileResult.getCompiledScript();
        try {
            com.alibaba.qlexpress4.Express4Runner runner = QLExpressEngineFactory.getInstance();
            runner.execute(compiledScript, Collections.emptyMap(),
                    com.alibaba.qlexpress4.QLOptions.builder().cache(false).build());
            return CompileResult.ok(compiledScript, "QLEXPRESS");
        } catch (Exception e) {
            String msg = e.getMessage() != null ? e.getMessage() : "";
            if (isSyntaxError(msg)) {
                return CompileResult.fail(msg);
            }
            return CompileResult.ok(compiledScript, "QLEXPRESS");
        }
    }

    /**
     * 区分语法错误和运行时错误（变量缺失等）。
     *
     * @param msg 底层脚本执行异常的诊断文本
     * @return 消息呈现解析或语法错误特征时为 true
     */
    private boolean isSyntaxError(String msg) {
        String lower = msg.toLowerCase();
        return lower.contains("parse") || lower.contains("syntax")
                || lower.contains("unexpected") || lower.contains("token")
                || lower.contains("解析") || lower.contains("语法");
    }
}
