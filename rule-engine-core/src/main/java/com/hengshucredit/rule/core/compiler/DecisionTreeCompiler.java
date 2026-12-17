package com.hengshucredit.rule.core.compiler;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;

import java.util.*;

/**
 * 决策树编译器 - 严格树形结构
 *
 * 校验图必须是树形结构（禁止聚合节点、禁止多入边汇合），
 * 然后将 nodes/edges 编译为单一 QLExpress 脚本。
 *
 * <p>VarContext 通过参数传递，不使用 ThreadLocal。
 */
public class DecisionTreeCompiler implements RuleCompiler {

    /**
     * 编译无需解析受管引用的决策树。
     *
     * @param modelJson 包含树节点和连线的 JSON
     * @return 决策树脚本或编译诊断
     */
    @Override
    public CompileResult compile(String modelJson) {
        return compile(modelJson, null);
    }

    /**
     * 按严格树结构校验模型并解析动作和分支中的字段引用。
     *
     * @param modelJson 决策树模型 JSON
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     * @return 含任务输出的编译结果
     */
    @Override
    public CompileResult compile(String modelJson, VarContext varContext) {
        return doCompile(modelJson, varContext);
    }

    /**
     * 拒绝聚合节点和多入边汇合，从唯一入口展开树并为任务输出补齐结果映射。
     *
     * @param modelJson 决策树模型 JSON
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     * @return 可执行脚本或决策树编译诊断
     */
    private CompileResult doCompile(String modelJson, VarContext varContext) {
        try {
            JSONObject model = JSON.parseObject(modelJson);
            JSONArray nodes = model.getJSONArray("nodes");
            JSONArray edges = model.getJSONArray("edges");

            if (nodes == null || edges == null) {
                return CompileResult.fail("决策树模型缺少 nodes 或 edges");
            }

            DecisionGraphValidator.ValidationResult graph =
                    DecisionGraphValidator.validate(nodes, edges, true);

            LinkedHashSet<String> outputVars = new LinkedHashSet<>();
            ActionDataOutputVarCollector.collectFromGraphTaskNodes(nodes, outputVars, varContext);
            String script = GraphScriptGenerator.generate(
                    graph.getNodeMap(), graph.getOutgoing(), graph.getStartId(),
                    varContext, outputVars);
            StringBuilder sb = new StringBuilder(script);
            if (!outputVars.isEmpty()) {
                RuleScriptResultCollector.prependOutputNullInits(sb, outputVars);
                RuleScriptResultCollector.appendResultMapReturn(sb, outputVars);
            }

            return CompileResult.ok(sb.toString(), "QLEXPRESS");
        } catch (Exception e) {
            return CompileResult.fail("决策树编译失败: " + e.getMessage());
        }
    }
}
