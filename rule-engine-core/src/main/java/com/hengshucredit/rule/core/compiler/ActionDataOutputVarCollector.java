package com.hengshucredit.rule.core.compiler;

import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;

import java.util.LinkedHashSet;

/**
 * 从可视化动作块（actionData）中收集「会被赋值」的变量名，供决策树/决策流统一返回 Map 使用。
 * 仅解析结构化 actionData；纯文本 qlExpressScript 需自行保证返回值或后续扩展解析。
 */
public final class ActionDataOutputVarCollector {

    /**
     * 限制实例化，输出变量按调用方传入的集合累计。
     */
    private ActionDataOutputVarCollector() {
    }

    /**
     * 遍历图中全部 task 节点，汇总其 actionData 中的赋值目标变量名。
     *
     * @param nodes 决策树/决策流的 nodes 数组
     * @param out   收集结果（去重、顺序大致为节点与块出现顺序）
     */
    public static void collectFromGraphTaskNodes(JSONArray nodes, LinkedHashSet<String> out) {
        collectFromGraphTaskNodes(nodes, out, null);
    }

    /**
     * 遍历决策图的 task 节点，收集结构化动作实际写入的字段。
     *
     * @param nodes 图节点数组
     * @param out 按出现顺序去重的输出名集合
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     */
    public static void collectFromGraphTaskNodes(JSONArray nodes, LinkedHashSet<String> out, VarContext varContext) {
        if (nodes == null) {
            return;
        }
        for (int i = 0; i < nodes.size(); i++) {
            JSONObject n = nodes.getJSONObject(i);
            if (n == null || !"task".equals(n.getString("type"))) {
                continue;
            }
            collectFromActionData(n.getJSONArray("actionData"), out, varContext);
        }
    }

    /**
     * 递归遍历 actionData 数组，收集 assign/ternary/func-call 等块的目标变量。
     *
     * @param actionData 需遍历的动作数组
     * @param out 按出现顺序去重的输出名集合
     */
    public static void collectFromActionData(JSONArray actionData, LinkedHashSet<String> out) {
        collectFromActionData(actionData, out, null);
    }

    /**
     * 按执行顺序遍历动作块，把嵌套赋值目标合并到同一结果集合。
     *
     * @param actionData 动作定义数组
     * @param out 按出现顺序去重的输出名集合
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     */
    public static void collectFromActionData(JSONArray actionData, LinkedHashSet<String> out, VarContext varContext) {
        if (actionData == null) {
            return;
        }
        for (int i = 0; i < actionData.size(); i++) {
            collectBlock(actionData.getJSONObject(i), out, varContext);
        }
    }

    /**
     * 根据块类型递归收集子动作中的输出变量。
     *
     * @param block 当前动作块
     * @param out 按出现顺序去重的输出名集合
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     */
    private static void collectBlock(JSONObject block, LinkedHashSet<String> out, VarContext varContext) {
        if (block == null) {
            return;
        }
        String type = block.getString("type");
        if (type == null) {
            return;
        }
        switch (type) {
            case "assign":
                addTarget(out, block, "target", varContext);
                break;
            case "if-block":
                JSONArray branches = block.getJSONArray("branches");
                if (branches != null) {
                    for (int i = 0; i < branches.size(); i++) {
                        collectFromActionData(branches.getJSONObject(i).getJSONArray("actions"), out, varContext);
                    }
                }
                break;
            case "switch-block":
                JSONArray cases = block.getJSONArray("cases");
                if (cases != null) {
                    for (int i = 0; i < cases.size(); i++) {
                        collectFromActionData(cases.getJSONObject(i).getJSONArray("actions"), out, varContext);
                    }
                }
                collectFromActionData(block.getJSONArray("defaultActions"), out, varContext);
                break;
            case "func-call":
                addTarget(out, block, "target", varContext);
                break;
            case "api-call":
                if (block.getJSONObject("targetOperand") != null) addTarget(out, OperandCompiler.compile(block.getJSONObject("targetOperand"), varContext));
                break;
            case "rule-call":
                if (!block.containsKey("enableOutputMapping") || Boolean.TRUE.equals(block.getBoolean("enableOutputMapping"))) {
                    addTarget(out, block, "target", varContext);
                }
                break;
            case "foreach":
                collectFromActionData(block.getJSONArray("actions"), out, varContext);
                break;
            case "ternary":
                addTarget(out, block, "target", varContext);
                break;
            case "in-check":
                addTarget(out, block, "target", varContext);
                break;
            case "template-str":
                addTarget(out, block, "target", varContext);
                break;
            default:
                break;
        }
    }

    /**
     * 将非空的赋值目标加入集合。
     *
     * @param out 按出现顺序去重的输出名集合
     * @param target 待加入的目标字段路径
     */
    private static void addTarget(LinkedHashSet<String> out, String target) {
        if (target != null && !target.trim().isEmpty()) {
            out.add(target.trim());
        }
    }

    /**
     * 优先编译目标操作数，再兼容旧版目标字段及引用身份。
     *
     * @param out 按出现顺序去重的输出名集合
     * @param block 提供赋值目标的动作块
     * @param key 旧版目标字段名
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     */
    private static void addTarget(LinkedHashSet<String> out, JSONObject block, String key, VarContext varContext) {
        JSONObject targetOperand = block.getJSONObject("targetOperand");
        if (targetOperand != null) {
            addTarget(out, OperandCompiler.compile(targetOperand, varContext));
            return;
        }
        String target = block.getString(key);
        if (target == null || target.trim().isEmpty()) {
            return;
        }
        if (varContext == null) {
            addTarget(out, target);
            return;
        }
        Long varId = block.containsKey("_varId") ? block.getLong("_varId") : null;
        String refType = block.getString("_refType");
        addTarget(out, varContext.resolveVar(varId, refType, target));
    }
}
