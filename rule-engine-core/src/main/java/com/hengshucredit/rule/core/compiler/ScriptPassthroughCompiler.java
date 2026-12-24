package com.hengshucredit.rule.core.compiler;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.alibaba.qlexpress4.aparser.QLParser;
import com.alibaba.qlexpress4.aparser.QLParserBaseVisitor;
import com.alibaba.qlexpress4.exception.QLSyntaxException;
import com.hengshucredit.rule.core.engine.QLExpressEngineFactory;
import com.hengshucredit.rule.core.script.QLScriptAnalysis;
import com.hengshucredit.rule.core.script.QLScriptAnalyzer;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * SCRIPT 模型的编译器。保留用户脚本的业务逻辑，按引用内联常量，
 * 并在没有显式结果且存在公开输出时补充返回映射。原始设计内容与最终执行脚本可能不同。
 */
public class ScriptPassthroughCompiler implements RuleCompiler {

    private final QLScriptAnalyzer scriptAnalyzer = new QLScriptAnalyzer();

    /**
     * 直接编译原始 QL 文本或脚本模型，未传项目上下文时跳过常量内联。
     *
     * @param modelJson 脚本原文或设计器 JSON
     * @return 生成脚本或失败诊断
     */
    @Override
    public CompileResult compile(String modelJson) {
        return compile(modelJson, null);
    }

    /**
     * 解析设计器的脚本模型，兼容无法解析为 JSON 对象的原始 QL 文本。
     *
     * @param modelJson 例如 {@code {"script":"return 42;","scriptVarRefs":[]}}
     * @param varContext 项目元数据，缺少上下文时跳过常量内联
     * @return 生成的脚本，或空内容、无效引用和语法诊断
     */
    @Override
    public CompileResult compile(String modelJson, VarContext varContext) {
        if (modelJson == null || modelJson.trim().isEmpty() || "{}".equals(modelJson.trim())) {
            return CompileResult.fail("脚本内容为空，请先编写脚本再编译");
        }

        JSONObject model;
        try {
            model = JSON.parseObject(modelJson);
        } catch (RuntimeException e) {
            model = null;
        }
        String script = model == null ? modelJson : model.getString("script");
        if (script == null || script.trim().isEmpty()) {
            return CompileResult.fail("脚本内容为空，请先编写脚本再编译");
        }
        try {
            return CompileResult.ok(wrapResultIfNeeded(
                    inlineConstants(resolveManagedCalls(script,varContext),
                            model == null ? null : model.getJSONArray("scriptVarRefs"),
                            varContext)), "QLEXPRESS");
        } catch (IllegalArgumentException e) {
            return CompileResult.fail(e.getMessage());
        }
    }

    /** 通过稳定 ID 解析受管脚本函数。原生调用保留 ID，由执行上下文绑定。 */
    private static String resolveManagedCalls(String script, VarContext context) {
        if (context == null || !script.contains("invokeFunctionById")) return script;
        var text = new StringBuilder(script);
        record Edit(int start,int end,String code) {}
        var edits = new ArrayList<Edit>();
        var tree = QLExpressEngineFactory.getInstance().parseToSyntaxTree(script);
        tree.accept(new QLParserBaseVisitor<Void>() {
            @Override public Void visitVarIdExpr(QLParser.VarIdExprContext call) {
                if ("invokeFunctionById".equals(call.varId().getText()) && call.argumentList()!=null) {
                    var args=call.argumentList().expression();
                    String token=args.get(0).getText();
                    if (!token.matches("['\"][1-9][0-9]*['\"]"))
                        throw new IllegalArgumentException("受管函数调用需要静态 ID");
                    Long id=Long.valueOf(token.substring(1,token.length()-1));
                    String name=context.resolveFunction(id,args.size()-1);
                    if (!context.usesNativeFunctionId(id)) {
                        com.hengshucredit.rule.core.function.FunctionScriptContract.requireIdentifier(name);
                        int end=args.size()>1 ? args.get(1).getStart().getStartIndex() : call.getStop().getStartIndex();
                        edits.add(new Edit(call.getStart().getStartIndex(),end,name+"("));
                    }
                }
                return super.visitVarIdExpr(call);
            }
        });
        for (int i=edits.size()-1; i>=0; i--) {
            var edit=edits.get(i);
            text.replace(edit.start(),edit.end(),edit.code());
        }
        return text.toString();
    }

    /**
     * 通过 scriptVarRefs 中的 varId 解析常量，再用 refCode 定位语法树中的读取位置。
     * 只替换对应标识符，避免误改字符串、同名成员和函数名。对同名赋值或声明直接报错。
     *
     * @param script 待处理的原始脚本
     * @param refs 设计器保存的字段引用列表
     * @param varContext 按常量 ID 提供表达式的上下文
     * @return 内联后的脚本，无常量引用或上下文时保留原文
     */
    private String inlineConstants(String script, JSONArray refs, VarContext varContext) {
        if (script == null || refs == null || refs.isEmpty() || varContext == null) return script;
        Map<String, String> expressions = new HashMap<>();
        for (int i = 0; i < refs.size(); i++) {
            JSONObject ref = refs.getJSONObject(i);
            if (ref != null && "CONSTANT".equalsIgnoreCase(ref.getString("refType"))) {
                String code = ref.getString("refCode");
                if (code != null && !code.isEmpty()) expressions.put(code, varContext.resolveConstant(ref.getLong("varId")));
            }
        }
        if (expressions.isEmpty()) return script;

        QLParser.ProgramContext tree;
        try {
            tree = QLExpressEngineFactory.getInstance().parseToSyntaxTree(script);
        } catch (QLSyntaxException invalid) {
            throw new IllegalArgumentException("QL_PARSE_ERROR: " + invalid.getMessage(), invalid);
        }
        var reads = new ArrayList<QLParser.VarIdContext>();
        tree.accept(new QLParserBaseVisitor<Void>() {
            /**
             * 记录常量标识符的读取位置，函数调用只继续访问实参，避免替换函数名。
             *
             * @param expression 当前变量或调用表达式
             * @return 访问结果为 null，命中的位置写入外部列表
             */
            @Override
            public Void visitVarIdExpr(QLParser.VarIdExprContext expression) {
                if (expression.LPAREN() == null && expressions.containsKey(expression.varId().getText())) {
                    reads.add(expression.varId());
                }
                // 函数名称和成员名称不引用常量，实参中的变量仍须绑定。
                if (expression.argumentList() != null) expression.argumentList().accept(this);
                return null;
            }

            /**
             * 检查声明和写入位置，阻止脚本重新绑定与常量同名的标识符。
             *
             * @param binding 当前绑定位置
             * @return 通过检查后返回 null
             * @throws IllegalArgumentException 尝试覆盖已引用常量
             */
            @Override
            public Void visitVarId(QLParser.VarIdContext binding) {
                // 读取已由 visitVarIdExpr 处理，其余绑定位置不能写入或声明同名常量。
                if (expressions.containsKey(binding.getText())) {
                    throw new IllegalArgumentException("常量字段不允许赋值或重新声明: " + binding.getText());
                }
                return null;
            }
        });
        StringBuilder out = new StringBuilder(script.length());
        int cursor = 0;
        for (var read : reads) {
            out.append(script, cursor, read.getStart().getStartIndex()).append(expressions.get(read.getText()));
            cursor = read.getStop().getStopIndex() + 1;
        }
        return out.append(script, cursor, script.length()).toString();
    }

    /**
     * 显式指定结果时沿用脚本。否则按首次出现顺序收集不重复的公开输出名并追加结果映射。
     *
     * @param script 已处理常量引用的脚本
     * @return 保留显式结果或补入输出映射的脚本
     * @throws IllegalArgumentException 脚本分析发现错误
     */
    private String wrapResultIfNeeded(String script) {
        QLScriptAnalysis analysis = scriptAnalyzer.analyze(script);
        if (analysis.hasErrors()) {
            throw new IllegalArgumentException(firstError(analysis));
        }
        if (analysis.hasExplicitResult()) {
            return script;
        }
        LinkedHashSet<String> outputs = analysis.getPublicOutputs().stream()
                .map(QLScriptAnalysis.OutputField::getName)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        if (outputs.isEmpty()) {
            return script;
        }
        StringBuilder wrapped = new StringBuilder(script.trim()).append('\n');
        RuleScriptResultCollector.appendResultMapReturn(wrapped, outputs);
        return wrapped.toString();
    }

    /**
     * 为编译失败提取第一条错误级诊断。
     *
     * @param analysis 脚本静态分析结果
     * @return 错误码及说明，找不到时使用解析失败提示
     */
    private String firstError(QLScriptAnalysis analysis) {
        return analysis.getDiagnostics().stream()
                .filter(item -> "ERROR".equals(item.getSeverity()))
                .map(item -> item.getCode() + ": " + item.getMessage())
                .findFirst()
                .orElse("QL_PARSE_ERROR: QL 脚本解析失败");
    }
}
