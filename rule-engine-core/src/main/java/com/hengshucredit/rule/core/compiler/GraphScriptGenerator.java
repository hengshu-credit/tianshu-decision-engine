package com.hengshucredit.rule.core.compiler;

import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 图结构 → QLExpress 脚本生成器（共享工具类）
 *
 * 将 nodes/edges 图递归展开为单一 QLExpress 脚本。
 * 支持节点类型：start、end、task（含 actionData）、decision（if/else）、join（汇合透传）。
 * 被 DecisionTreeCompiler 和 DecisionFlowCompiler 共用。
 */
public class GraphScriptGenerator {

    /**
     * 根据图结构生成 QLExpress 脚本。
     *
     * @param nodeMap    节点 id → 节点 JSON
     * @param outEdgeMap 节点 id → 出边列表
     * @param startId    开始节点 id
     * @param varContext 变量上下文（用于解析 varCode → scriptName），可为 null
     * @return 生成的 QLExpress 脚本
     */
    public static String generate(Map<String, JSONObject> nodeMap,
                                  Map<String, List<JSONObject>> outEdgeMap,
                                  String startId, VarContext varContext) {
        return generate(nodeMap, outEdgeMap, startId, varContext, Collections.emptyList());
    }

    /**
     * 从已校验的图入口展开任务和条件，结束节点按终止范围返回输出或终止整条调用链。
     *
     * @param nodeMap 节点 ID 到节点定义的索引
     * @param outEdgeMap 按源节点 ID 分组的出边
     * @param startId 唯一开始节点 ID
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     * @param outputVars 当前规则可返回的脚本字段名
     * @return 已展开的脚本主体
     */
    public static String generate(Map<String, JSONObject> nodeMap,
                                  Map<String, List<JSONObject>> outEdgeMap,
                                  String startId, VarContext varContext,
                                  Collection<String> outputVars) {
        StringBuilder script = new StringBuilder();
        Set<String> visited = new HashSet<>();
        GenerationContext generationContext = new GenerationContext(nodeMap, outEdgeMap, outputVars, varContext);
        generateScript(startId, null, nodeMap, outEdgeMap, script, visited, 0,
                varContext, outputVars, generationContext, null);
        return script.toString().trim();
    }

    /**
     * 从入口生成决策图脚本，兼容无需解析受管引用的旧模型。
     *
     * @param nodeMap 节点 ID 到节点定义的索引
     * @param outEdgeMap 按源节点 ID 分组的出边
     * @param startId 唯一开始节点 ID
     * @return 不带指定输出字段的图脚本
     */
    public static String generate(Map<String, JSONObject> nodeMap,
                                  Map<String, List<JSONObject>> outEdgeMap,
                                  String startId) {
        return generate(nodeMap, outEdgeMap, startId, null);
    }

    /**
     * 逐节点展开当前路径。各分支独立遍历，到达公共节点时设置标记，由上层统一生成汇合后的代码。
     *
     * @param nodeId 当前节点 ID
     * @param stopAt 本层遇到即停的汇合节点 ID
     * @param nodeMap 节点索引
     * @param outEdgeMap 出边索引
     * @param script 接收生成代码的脚本缓冲区
     * @param visited 当前路径已处理的节点集合
     * @param indent 当前缩进层级
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     * @param outputVars 结束节点应返回的字段
     * @param generationContext 本次图编译共享的临时名称分配器
     * @param reachedFlag 记录分支实际到达汇合点的脚本变量，无汇合时为空
     */
    private static void generateScript(String nodeId, String stopAt,
                                       Map<String, JSONObject> nodeMap,
                                       Map<String, List<JSONObject>> outEdgeMap,
                                       StringBuilder script, Set<String> visited, int indent,
                                       VarContext varContext, Collection<String> outputVars,
                                       GenerationContext generationContext, String reachedFlag) {
        if (nodeId == null) return;
        if (nodeId.equals(stopAt)) {
            markReached(script, indent, reachedFlag);
            return;
        }
        if (visited.contains(nodeId)) return;
        visited.add(nodeId);

        JSONObject node = nodeMap.get(nodeId);
        if (node == null) return;
        String type = node.getString("type");
        String name = node.getString("name");

        if ("start".equals(type) || "join".equals(type)) {
            List<JSONObject> out = orderedEdges(
                    outEdgeMap.getOrDefault(nodeId, Collections.emptyList()));
            if (!out.isEmpty()) {
                generateScript(out.get(0).getString("target"), stopAt, nodeMap, outEdgeMap,
                        script, visited, indent, varContext, outputVars, generationContext, reachedFlag);
            }
        } else if ("task".equals(type)) {
            JSONArray actionData = node.getJSONArray("actionData");
            String qlScript;
            if (actionData != null && !actionData.isEmpty()) {
                qlScript = ActionDataCompiler.compile(actionData, varContext);
            } else {
                qlScript = node.getString("qlExpressScript");
            }
            if (qlScript != null && !qlScript.trim().isEmpty()) {
                appendIndent(script, indent);
                script.append("// ").append(name != null ? name : "脚本任务").append("\n");
                for (String line : qlScript.trim().split("\n")) {
                    appendIndent(script, indent);
                    script.append(line).append("\n");
                }
                script.append("\n");
            }
            List<JSONObject> out = outEdgeMap.getOrDefault(nodeId, Collections.emptyList());
            if (!out.isEmpty()) {
                generateScript(out.get(0).getString("target"), stopAt, nodeMap, outEdgeMap,
                        script, visited, indent, varContext, outputVars, generationContext, reachedFlag);
            }
        } else if ("end".equals(type)) {
            if ("ALL_RULES".equals(node.getString("terminationScope"))) {
                appendIndent(script, indent);
                script.append("terminateAllRules()\n");
            } else if (!hasOutputVars(outputVars)) {
                appendIndent(script, indent);
                script.append("return null\n");
            } else {
                appendIndent(script, indent);
                RuleScriptResultCollector.appendResultMapAssignment(script, outputVars);
                appendIndent(script, indent);
                script.append("return _result\n");
            }
        } else if ("decision".equals(type)) {
            List<JSONObject> out = orderedEdges(
                    outEdgeMap.getOrDefault(nodeId, Collections.emptyList()));
            if (out.isEmpty()) return;

            String mergeNode = findMergeNode(nodeId, outEdgeMap, nodeMap);

            JSONObject defaultEdge = null;
            List<JSONObject> condEdges = new ArrayList<>();
            for (JSONObject edge : out) {
                if (isConditionalEdge(edge)) {
                    condEdges.add(edge);
                } else {
                    defaultEdge = edge;
                }
            }

            if (condEdges.isEmpty() && defaultEdge != null) {
                generateScript(defaultEdge.getString("target"), stopAt, nodeMap, outEdgeMap,
                        script, visited, indent, varContext, outputVars, generationContext, reachedFlag);
            } else {
                String decisionMatchedFlag = null;
                if (mergeNode != null) {
                    decisionMatchedFlag = generationContext.nextDecisionMatchedFlag();
                    appendIndent(script, indent);
                    script.append(decisionMatchedFlag).append(" = false\n");
                }
                for (int i = 0; i < condEdges.size(); i++) {
                    JSONObject edge = condEdges.get(i);
                    String condExpr = resolveConditionExpression(edge, varContext);
                    appendIndent(script, indent);
                    if (i == 0) {
                        script.append("if (").append(condExpr).append(") {\n");
                    } else {
                        script.append("} else if (").append(condExpr).append(") {\n");
                    }
                    Set<String> branchVisited = new HashSet<>(visited);
                    generateScript(edge.getString("target"), mergeNode, nodeMap, outEdgeMap,
                            script, branchVisited, indent + 1, varContext, outputVars,
                            generationContext, decisionMatchedFlag != null ? decisionMatchedFlag : reachedFlag);
                }
                if (defaultEdge != null) {
                    appendIndent(script, indent);
                    script.append("} else {\n");
                    Set<String> branchVisited = new HashSet<>(visited);
                    generateScript(defaultEdge.getString("target"), mergeNode, nodeMap, outEdgeMap,
                            script, branchVisited, indent + 1, varContext, outputVars,
                            generationContext, decisionMatchedFlag != null ? decisionMatchedFlag : reachedFlag);
                }
                appendIndent(script, indent);
                script.append("}\n\n");
                if (mergeNode != null) {
                    appendIndent(script, indent);
                    script.append("if (").append(decisionMatchedFlag).append(") {\n");
                    generateScript(mergeNode, stopAt, nodeMap, outEdgeMap, script, visited,
                            indent + 1, varContext, outputVars, generationContext, reachedFlag);
                    appendIndent(script, indent);
                    script.append("}\n");
                }
            }
        }
    }

    /**
     * 生成标记赋值，仅在分支实际到达汇合点时允许执行公共后续逻辑。
     *
     * @param script 接收生成代码的脚本缓冲区
     * @param indent 当前缩进层级
     * @param reachedFlag 汇合标记变量名，null 时跳过
     */
    private static void markReached(StringBuilder script, int indent, String reachedFlag) {
        if (reachedFlag == null) return;
        appendIndent(script, indent);
        script.append(reachedFlag).append(" = true\n");
    }

    /**
     * 单次图脚本生成所用的名称分配状态，防止分支汇合标记与业务字段或已分配名称冲突。
     */
    private static final class GenerationContext {
        private final String reservedText;
        private final Set<String> allocatedNames = new HashSet<>();
        private int nextDecisionIndex;

        /**
         * 汇总节点、连线和业务字段中的保留文本，供临时变量避让。
         *
         * @param nodeMap 节点索引
         * @param outEdgeMap 出边索引
         * @param outputVars 输出字段名
         * @param varContext 含保留脚本表达式的编译上下文
         */
        private GenerationContext(Map<String, JSONObject> nodeMap,
                                  Map<String, List<JSONObject>> outEdgeMap,
                                  Collection<String> outputVars,
                                  VarContext varContext) {
            StringBuilder reserved = new StringBuilder();
            reserved.append(nodeMap).append(outEdgeMap).append(outputVars);
            if (varContext != null) {
                reserved.append(varContext.getReservedScriptExpressions());
            }
            this.reservedText = reserved.toString();
        }

        /**
         * 为当前决策节点分配独立的分支到达标记。
         *
         * @return 未与业务表达式或已分配名称冲突的脚本名
         */
        private String nextDecisionMatchedFlag() {
            String candidate;
            do {
                candidate = "_tsDecisionMatched" + nextDecisionIndex++;
            } while (reservedText.contains(candidate) || allocatedNames.contains(candidate));
            allocatedNames.add(candidate);
            return candidate;
        }
    }

    /**
     * 确定结束节点能否生成输出映射。
     *
     * @param outputVars 声明的输出字段名
     * @return 至少有一个非空字段时为 true
     */
    private static boolean hasOutputVars(Collection<String> outputVars) {
        if (outputVars == null) return false;
        for (String outputVar : outputVars) {
            if (outputVar != null && !outputVar.trim().isEmpty()) return true;
        }
        return false;
    }

    /**
     * 找到决策节点的汇合点（后续所有分支的第一个公共节点，优先选择 join 类型）
     *
     * @param decisionNodeId 待分析的决策节点 ID
     * @param outEdgeMap 按源节点分组的出边
     * @param nodeMap 节点 ID 到定义的映射
     * @return 公共节点 ID，分支不足或无共同后续节点时为 null
     */
    public static String findMergeNode(String decisionNodeId,
                                Map<String, List<JSONObject>> outEdgeMap,
                                Map<String, JSONObject> nodeMap) {
        List<JSONObject> edges = outEdgeMap.getOrDefault(decisionNodeId, Collections.emptyList());
        if (edges.size() < 2) return null;

        List<Set<String>> branchReachable = new ArrayList<>();
        for (JSONObject edge : edges) {
            Set<String> reachable = new LinkedHashSet<>();
            Queue<String> queue = new LinkedList<>();
            queue.add(edge.getString("target"));
            while (!queue.isEmpty()) {
                String nid = queue.poll();
                if (reachable.contains(nid)) continue;
                reachable.add(nid);
                for (JSONObject e : outEdgeMap.getOrDefault(nid, Collections.emptyList())) {
                    queue.add(e.getString("target"));
                }
            }
            branchReachable.add(reachable);
        }

        if (branchReachable.isEmpty()) return null;

        Set<String> common = new LinkedHashSet<>(branchReachable.get(0));
        for (int i = 1; i < branchReachable.size(); i++) {
            common.retainAll(branchReachable.get(i));
        }
        if (common.isEmpty()) return null;

        for (String nid : common) {
            JSONObject n = nodeMap.get(nid);
            if (n != null && "join".equals(n.getString("type"))) {
                return nid;
            }
        }
        return common.iterator().next();
    }

    /**
     * 在生成下一行任务或判断脚本前写入缩进。
     *
     * @param sb 接收生成代码的脚本缓冲区
     * @param indent 缩进层级，每级四个空格
     */
    private static void appendIndent(StringBuilder sb, int indent) {
        for (int i = 0; i < indent; i++) sb.append("    ");
    }

    /**
     * 优先编译连线条件树，旧版文本可识别为简单比较时按左右引用身份更新字段。
     *
     * @param edge 判断节点的一条出边
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     * @return 生成的判断脚本或保留的旧表达式
     */
    private static String resolveConditionExpression(JSONObject edge, VarContext varContext) {
        JSONObject conditionConfig = getConditionConfig(edge);
        if (hasUsableCondition(conditionConfig)) {
            return compileConditionNode(conditionConfig, varContext);
        }
        String expr = edge.getString("conditionExpression");
        if (expr == null || expr.trim().isEmpty()) {
            return expr;
        }
        Matcher matcher = Pattern.compile("^(\\S+)\\s*(==|!=|>=|<=|>|<|in)\\s*(.+)$").matcher(expr.trim());
        if (!matcher.matches()) {
            return expr;
        }
        Long leftId = edge.containsKey("leftVarId") ? edge.getLong("leftVarId") : null;
        String leftRefType = edge.getString("leftRefType");
        String left = resolveVar(leftId, leftRefType, matcher.group(1), varContext);
        String right = matcher.group(3);
        Long rightId = edge.containsKey("rightVarId") ? edge.getLong("rightVarId") : null;
        String rightRefType = edge.getString("rightRefType");
        if (rightId != null) {
            right = resolveVar(rightId, rightRefType, right, varContext);
        }
        return left + " " + matcher.group(2) + " " + right;
    }

    /**
     * 在校验默认分支数量和生成分支顺序时区分条件边与默认边。
     *
     * @param edge 决策节点出边
     * @return 存在可用的条件树或非空条件文本时为 true
     */
    public static boolean isConditionalEdge(JSONObject edge) {
        JSONObject conditionConfig = getConditionConfig(edge);
        if (hasUsableCondition(conditionConfig)) return true;
        String condExpr = edge.getString("conditionExpression");
        return condExpr != null && !condExpr.trim().isEmpty();
    }

    /**
     * 按优先级升序排列分支，缺省时按原次序间隔十取值，相同优先级保持原顺序。
     *
     * @param edges 同一节点的出边
     * @return 供生成判断链使用的有序连线
     */
    public static List<JSONObject> orderedEdges(List<JSONObject> edges) {
        if (edges == null || edges.size() < 2) return edges;
        List<JSONObject> ordered = new ArrayList<>(edges);
        Map<JSONObject, Integer> sourceOrder = new IdentityHashMap<>();
        for (int i = 0; i < edges.size(); i++) sourceOrder.put(edges.get(i), i);
        ordered.sort(Comparator
                .comparingInt((JSONObject edge) -> edge.containsKey("priority")
                        && edge.getInteger("priority") != null
                        ? edge.getInteger("priority")
                        : (sourceOrder.get(edge) + 1) * 10)
                .thenComparingInt(sourceOrder::get));
        return ordered;
    }

    /**
     * 同时读取对象和 JSON 文本两种格式的连线条件配置。
     *
     * @param edge 图连线定义
     * @return 解析后的条件对象，未提供可识别配置时为 null
     */
    private static JSONObject getConditionConfig(JSONObject edge) {
        if (edge == null) return null;
        Object raw = edge.get("conditionConfig");
        if (raw instanceof JSONObject) {
            return (JSONObject) raw;
        }
        if (raw instanceof String) {
            String text = ((String) raw).trim();
            if (text.startsWith("{") && text.endsWith("}")) {
                return JSONObject.parseObject(text);
            }
        }
        return null;
    }

    /**
     * 区分有效条件与回退或通配分支，条件组中任一子项可用即可。
     *
     * @param node 连线条件树节点
     * @return 是否含有实际判断条件
     * @throws IllegalArgumentException 必要的比较字段、区间或集合配置不完整
     */
    private static boolean hasUsableCondition(JSONObject node) {
        if (node == null) return false;
        if (Boolean.TRUE.equals(node.getBoolean("fallback"))) return false;
        String type = node.getString("type");
        if ("leaf".equals(type)) {
            if (node.getJSONObject("leftOperand") == null
                    && (node.getString("varCode") == null || node.getString("varCode").isBlank())
                    && !"*".equals(node.getString("operator"))) {
                throw new IllegalArgumentException("条件未配置完整：请选择左侧参数");
            }
            if (ConditionOperandCompiler.supports(node)) return ConditionOperandCompiler.hasUsableCondition(node);
            String op = node.getString("operator");
            if (ConditionExpressionBuilder.isRangeOperator(op)) {
                ConditionExpressionBuilder.rangeBounds(node.getString("varType"), node.getString("value"), "VAR".equals(node.getString("valueKind")));
            }
            if (op == null || op.trim().isEmpty()) op = "==";
            if ("*".equals(op)) return false;
            String left = node.getString("varCode");
            if (left == null || left.trim().isEmpty()) return false;
            String valueKind = node.getString("valueKind");
            Object value = node.get("value");
            return value != null;
        }
        if ("group".equals(type)) {
            JSONArray children = node.getJSONArray("children");
            if (children == null) return false;
            for (int i = 0; i < children.size(); i++) {
                JSONObject child = children.getJSONObject(i);
                if (hasUsableCondition(child)) return true;
            }
        }
        return false;
    }

    /**
     * 递归展开连线条件组，以括号保留分组，未指定 OR 时按逻辑与连接。
     *
     * @param node 条件树节点
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     * @return 判断表达式，空组为 true
     */
    private static String compileConditionNode(JSONObject node, VarContext varContext) {
        if (node == null) return "true";
        String type = node.getString("type");
        if ("leaf".equals(type)) {
            return compileConditionLeaf(node, varContext);
        }
        if ("group".equals(type)) {
            JSONArray children = node.getJSONArray("children");
            List<String> expressions = new ArrayList<>();
            if (children != null) {
                for (int i = 0; i < children.size(); i++) {
                    String expr = compileConditionNode(children.getJSONObject(i), varContext);
                    if (expr != null && !expr.trim().isEmpty()) {
                        expressions.add(expr);
                    }
                }
            }
            if (expressions.isEmpty()) return "true";
            String joiner = "OR".equals(node.getString("op")) ? " || " : " && ";
            return "(" + String.join(joiner, expressions) + ")";
        }
        return "true";
    }

    /**
     * 编译单条连线条件，兼容结构化操作数、旧版左右引用和常量比较。
     *
     * @param leaf 条件叶节点
     * @param varContext 按引用类型和 ID 解析脚本名的编译上下文
     * @return 条件判断脚本，通配条件为 true
     */
    private static String compileConditionLeaf(JSONObject leaf, VarContext varContext) {
        if (leaf.getJSONObject("leftOperand") == null
                && (leaf.getString("varCode") == null || leaf.getString("varCode").isBlank())
                && !"*".equals(leaf.getString("operator")) && !Boolean.TRUE.equals(leaf.getBoolean("fallback"))) {
            throw new IllegalArgumentException("条件未配置完整：请选择左侧参数");
        }
        if (ConditionOperandCompiler.supports(leaf)) return ConditionOperandCompiler.compile(leaf, varContext);
        String leftCode = leaf.getString("varCode");
        if (leftCode == null || leftCode.trim().isEmpty()) return "true";
        String op = leaf.getString("operator");
        if (op == null || op.trim().isEmpty()) op = "==";
        if ("*".equals(op)) return "true";

        Long leftId = getLongAny(leaf, "_varId", "varId", "leftVarId");
        String leftRefType = firstNotEmpty(leaf.getString("_refType"), leaf.getString("refType"), leaf.getString("leftRefType"));
        String left = resolveVar(leftId, leftRefType, leftCode, varContext);

        if (ConditionExpressionBuilder.isRangeOperator(op)) {
            return ConditionExpressionBuilder.build(left, leaf.getString("varType"), op, leaf.getString("value"), "VAR".equals(leaf.getString("valueKind")));
        }

        String right;
        if ("VAR".equals(leaf.getString("valueKind"))) {
            String rightCode = leaf.getString("value");
            if (rightCode == null || rightCode.trim().isEmpty()) return "true";
            Long rightId = getLongAny(leaf, "_rightVarId", "rightVarId");
            String rightRefType = firstNotEmpty(leaf.getString("_rightRefType"), leaf.getString("rightRefType"));
            right = resolveVar(rightId, rightRefType, rightCode, varContext);
        } else {
            Object value = leaf.get("value");
            if (value == null) return "false";
            right = formatConditionConstant(leaf.getString("varType"), value);
        }
        return left + " " + op + " " + right;
    }

    /**
     * 按兼容顺序读取不同历史格式中保存的资源主键。
     *
     * @param obj 条件叶节点
     * @param keys 按优先级排列的 ID 属性名
     * @return 首个非空主键，缺失时为 null
     */
    private static Long getLongAny(JSONObject obj, String... keys) {
        for (String key : keys) {
            if (obj.containsKey(key) && obj.get(key) != null) {
                return obj.getLong(key);
            }
        }
        return null;
    }

    /**
     * 解析图条件字段，携带资源身份时要求提供编译上下文。
     *
     * @param refId 字段或资源主键
     * @param refType 引用类型
     * @param code 原始编码或局部标识符
     * @param varContext 本次编译的变量上下文
     * @return 解析后的脚本名或局部标识符
     */
    private static String resolveVar(Long refId, String refType, String code, VarContext varContext) {
        boolean managedReference = refId != null || (refType != null && !refType.trim().isEmpty());
        if (managedReference && varContext == null) {
            throw new IllegalArgumentException("受管字段引用缺少变量上下文");
        }
        return varContext == null ? code : varContext.resolveVar(refId, refType, code);
    }

    /**
     * 按优先级选择新旧属性中首个已填写的引用类型。
     *
     * @param values 候选属性值
     * @return 首个非空白原值，没有时为 null
     */
    private static String firstNotEmpty(String... values) {
        if (values == null) return null;
        for (String value : values) {
            if (value != null && !value.trim().isEmpty()) return value;
        }
        return null;
    }

    /**
     * 按旧版连线条件的字段类型构造比较常量。
     *
     * @param varType 左侧字段类型
     * @param value 右侧常量
     * @return 字符串、枚举及日期带引号的脚本文本
     */
    private static String formatConditionConstant(String varType, Object value) {
        String text = String.valueOf(value);
        if ("STRING".equals(varType) || "ENUM".equals(varType) || "DATE".equals(varType)) {
            return "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
        }
        return text;
    }
}
