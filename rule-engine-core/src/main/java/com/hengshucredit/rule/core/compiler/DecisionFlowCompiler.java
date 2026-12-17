package com.hengshucredit.rule.core.compiler;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;

import java.util.*;

/**
 * 决策流编译器 - 支持 DAG 结构（含聚合节点）
 *
 * 校验 nodes/edges 图结构的合法性，将图编译为单一 QLExpress 脚本。
 * 支持分支汇合（join 节点），适用于分叉后有公共后续逻辑的场景。
 *
 * <p>VarContext 通过参数传递，不使用 ThreadLocal。
 */
public class DecisionFlowCompiler implements RuleCompiler {

    /**
     * 编译无需解析受管引用的决策流。
     *
     * @param modelJson 节点和连线构成的模型 JSON
     * @return 决策流脚本或失败原因
     */
    @Override
    public CompileResult compile(String modelJson) {
        return compile(modelJson, null);
    }

    /**
     * 按允许分支汇合的流程规则校验模型并生成脚本。
     *
     * @param modelJson 决策流模型 JSON
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     * @return 带任务输出的编译结果
     */
    @Override
    public CompileResult compile(String modelJson, VarContext varContext) {
        return doCompile(modelJson, varContext);
    }

    /**
     * 先校验流程图，再收集任务赋值目标，从唯一入口生成脚本并补充输出初始化和返回映射。
     *
     * @param modelJson 决策流模型 JSON
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     * @return 可执行脚本或决策流编译诊断
     */
    private CompileResult doCompile(String modelJson, VarContext varContext) {
        try {
            JSONObject model = JSON.parseObject(modelJson);
            JSONArray nodes = model.getJSONArray("nodes");
            JSONArray edges = model.getJSONArray("edges");

            if (nodes == null || nodes.isEmpty()) {
                return CompileResult.fail("决策流模型缺少 nodes");
            }
            if (edges == null) {
                return CompileResult.fail("决策流模型缺少 edges");
            }

            DecisionGraphValidator.ValidationResult graph =
                    DecisionGraphValidator.validate(nodes, edges, false);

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
            return CompileResult.fail("决策流编译失败: " + e.getMessage());
        }
    }

}
