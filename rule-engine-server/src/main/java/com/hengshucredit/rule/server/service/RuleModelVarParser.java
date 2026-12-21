package com.hengshucredit.rule.server.service;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.hengshucredit.rule.core.compiler.ScorecardLevelCompiler;
import lombok.Data;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;

/** 按设计器结构扫描输入与输出变量编码，供测试页与旧格式内容提取展示候选。脚本中的标识符只是静态线索，不代替稳定主键绑定。 */
@Component
public class RuleModelVarParser {

    private static final Pattern IDENTIFIER_PATTERN = Pattern.compile("\\b([a-zA-Z_][a-zA-Z0-9_]*)\\b");

    private static final Set<String> KEYWORDS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "true", "false", "null", "undefined", "NaN", "Infinity",
            "and", "or", "not",
            "lt", "le", "gt", "ge", "eq", "ne",
            "div", "mod", "in", "between",
            "if", "else", "for", "while", "return", "function"
    )));

    /** 分别汇集规则读取与写入的变量编码，重复出现的编码只保留一次。 */
    @Data
    public static class ParseResult {
        /** 输入变量代码集合 */
        private Set<String> inputCodes = new HashSet<>();
        /** 输出变量代码集合 */
        private Set<String> outputCodes = new HashSet<>();
    }

    /**
     * 按规则类型选择解析策略，未知类型采用递归扫描。空模型返回空集合，解析异常时保留已收集的候选。
     *
     * @param modelJson 规则设计内容JSON
     * @param modelType 规则设计器类型码
     * @return 输入与输出变量编码集合
     */
    public ParseResult parse(String modelJson, String modelType) {
        ParseResult result = new ParseResult();
        if (modelJson == null || modelJson.isEmpty()) {
            return result;
        }
        try {
            JSONObject model = JSON.parseObject(modelJson);
            if (model == null) {
                return result;
            }
            switch (modelType) {
                case "TABLE":
                    parseTableModel(model, result);
                    break;
                case "TREE":
                    parseTreeModel(model, result);
                    break;
                case "FLOW":
                    parseFlowModel(model, result);
                    break;
                case "RULE_SET":
                    parseRuleSetModel(model, result);
                    break;
                case "CROSS":
                    parseCrossModel(model, result);
                    break;
                case "CROSS_ADV":
                    parseCrossAdvModel(model, result);
                    break;
                case "SCORE":
                    parseScoreModel(model, result);
                    break;
                case "SCORE_ADV":
                    parseScoreAdvModel(model, result);
                    break;
                case "SCRIPT":
                    parseScriptModel(model, result);
                    break;
                default:
                    parseFallback(model, result);
                    break;
            }
        } catch (Exception e) {
            // 解析失败返回空结果
        }
        return result;
    }

    // ==================== 决策表 ====================

    /**
     * 从决策表各行的条件引用和动作赋值中区分读取字段与写入目标。
     *
     * @param model 当前设计器保存的模型对象
     * @param result 累积输入与输出编码的解析结果
     */
    private void parseTableModel(JSONObject model, ParseResult result) {
        // 从 rules 中提取
        JSONArray rules = model.getJSONArray("rules");
        if (rules != null) {
            for (int i = 0; i < rules.size(); i++) {
                JSONObject rule = rules.getJSONObject(i);
                // 条件树
                extractFromConditionRoot(rule.getJSONObject("conditionRoot"), result.getInputCodes());
                // 条件数组（兼容旧格式）
                extractFromConditions(rule.getJSONArray("conditions"), result.getInputCodes());
                // 动作：输出变量
                JSONArray actions = rule.getJSONArray("actions");
                if (actions != null) {
                    for (int j = 0; j < actions.size(); j++) {
                        JSONObject a = actions.getJSONObject(j);
                        if (a.containsKey("varCode") && !a.getString("varCode").isEmpty()) {
                            result.getOutputCodes().add(a.getString("varCode"));
                        }
                        if (a.containsKey("target") && !a.getString("target").isEmpty()) {
                            result.getOutputCodes().add(a.getString("target"));
                        }
                    }
                }
            }
        }
        // 顶层 conditions 和 actions（兼容旧格式）
        extractFromConditions(model.getJSONArray("conditions"), result.getInputCodes());
        JSONArray topActions = model.getJSONArray("actions");
        if (topActions != null) {
            for (int j = 0; j < topActions.size(); j++) {
                JSONObject a = topActions.getJSONObject(j);
                if (a.containsKey("varCode") && !a.getString("varCode").isEmpty()) {
                    result.getOutputCodes().add(a.getString("varCode"));
                }
                if (a.containsKey("target") && !a.getString("target").isEmpty()) {
                    result.getOutputCodes().add(a.getString("target"));
                }
            }
        }
    }

    // ==================== 决策树 ====================

    /**
     * 遍历树节点与连线条件，汇集决策路径中使用的字段。
     *
     * @param model 当前设计器保存的模型对象
     * @param result 累积输入与输出编码的解析结果
     */
    private void parseTreeModel(JSONObject model, ParseResult result) {
        // 从 nodes 提取
        JSONArray nodes = model.getJSONArray("nodes");
        if (nodes != null) {
            for (int i = 0; i < nodes.size(); i++) {
                extractFromTreeNode(nodes.getJSONObject(i), result);
            }
        }
        // 从 edges 提取
        JSONArray edges = model.getJSONArray("edges");
        if (edges != null) {
            for (int i = 0; i < edges.size(); i++) {
                extractFromExpr(edges.getJSONObject(i).getString("conditionExpression"), result.getInputCodes());
            }
        }
        // 顶层 conditionRoot
        extractFromConditionRoot(model.getJSONObject("conditionRoot"), result.getInputCodes());
    }

    /**
     * 递归分析子节点的判定表达式、结构化条件和动作目标。
     *
     * @param node 待遍历的节点及其嵌套配置
     * @param result 累积输入与输出编码的解析结果
     */
    private void extractFromTreeNode(JSONObject node, ParseResult result) {
        // varCode
        if (node.containsKey("varCode") && !node.getString("varCode").isEmpty()) {
            result.getInputCodes().add(node.getString("varCode"));
        }
        // conditionExpression
        extractFromExpr(node.getString("conditionExpression"), result.getInputCodes());
        // condition
        extractConditionObj(node.get("condition"), result.getInputCodes());
        // actionData
        extractFromActionData(node.getJSONArray("actionData"), result);
        // children
        JSONArray children = node.getJSONArray("children");
        if (children != null) {
            for (int i = 0; i < children.size(); i++) {
                extractFromTreeNode(children.getJSONObject(i), result);
            }
        }
    }

    // ==================== 决策流 ====================

    /**
     * 扫描决策流节点及路由连线，合并路径条件中的输入引用。
     *
     * @param model 当前设计器保存的模型对象
     * @param result 累积输入与输出编码的解析结果
     */
    private void parseFlowModel(JSONObject model, ParseResult result) {
        // 从 nodes 提取
        JSONArray nodes = model.getJSONArray("nodes");
        if (nodes != null) {
            for (int i = 0; i < nodes.size(); i++) {
                extractFromFlowNode(nodes.getJSONObject(i), result);
            }
        }
        // 从 edges 提取
        JSONArray edges = model.getJSONArray("edges");
        if (edges != null) {
            for (int i = 0; i < edges.size(); i++) {
                extractFromExpr(edges.getJSONObject(i).getString("conditionExpression"), result.getInputCodes());
            }
        }
        // 顶层 conditionRoot
        extractFromConditionRoot(model.getJSONObject("conditionRoot"), result.getInputCodes());
    }

    /**
     * 从单个流程节点的变量配置、条件与嵌套动作收集引用。
     *
     * @param node 待遍历的节点及其嵌套配置
     * @param result 累积输入与输出编码的解析结果
     */
    private void extractFromFlowNode(JSONObject node, ParseResult result) {
        if (node.containsKey("varCode") && !node.getString("varCode").isEmpty()) {
            result.getInputCodes().add(node.getString("varCode"));
        }
        extractFromExpr(node.getString("conditionExpression"), result.getInputCodes());
        extractConditionObj(node.get("condition"), result.getInputCodes());

        // inputVars
        JSONObject props = node.getJSONObject("properties");
        if (props != null) {
            JSONArray inputVars = props.getJSONArray("inputVars");
            if (inputVars != null) {
                for (int i = 0; i < inputVars.size(); i++) {
                    JSONObject v = inputVars.getJSONObject(i);
                    if (v.containsKey("varCode") && !v.getString("varCode").isEmpty()) {
                        result.getInputCodes().add(v.getString("varCode"));
                    }
                }
            }
        }
        // actionData
        extractFromActionData(node.getJSONArray("actionData"), result);
        // properties.actionData
        if (props != null) {
            extractFromActionData(props.getJSONArray("actionData"), result);
        }
        // children
        JSONArray children = node.getJSONArray("children");
        if (children != null) {
            for (int i = 0; i < children.size(); i++) {
                extractFromFlowNode(children.getJSONObject(i), result);
            }
        }
    }

    // ==================== 规则集 ====================

    /**
     * 分析规则集中各条规则的前置条件和执行动作。
     *
     * @param model 当前设计器保存的模型对象
     * @param result 累积输入与输出编码的解析结果
     */
    private void parseRuleSetModel(JSONObject model, ParseResult result) {
        JSONArray rules = model.getJSONArray("rules");
        if (rules == null) {
            return;
        }
        for (int i = 0; i < rules.size(); i++) {
            JSONObject rule = rules.getJSONObject(i);
            if (rule == null) {
                continue;
            }
            extractFromConditionRoot(rule.getJSONObject("conditionRoot"), result.getInputCodes());
            extractFromConditions(rule.getJSONArray("conditions"), result.getInputCodes());
            extractFromActionData(rule.getJSONArray("actionData"), result);
        }
    }

    // ==================== 交叉表 ====================

    /**
     * 从交叉表行列维度与单元格操作数收集输入，并登记结果变量。
     *
     * @param model 当前设计器保存的模型对象
     * @param result 累积输入与输出编码的解析结果
     */
    private void parseCrossModel(JSONObject model, ParseResult result) {
        JSONObject rowVar = model.getJSONObject("rowVar");
        OperandDependencyCollector.collect(rowVar == null ? null : rowVar.getJSONObject("operand"), result.getInputCodes());
        if (rowVar != null && rowVar.containsKey("varCode") && !rowVar.getString("varCode").isEmpty()) {
            result.getInputCodes().add(rowVar.getString("varCode"));
        }
        JSONObject colVar = model.getJSONObject("colVar");
        OperandDependencyCollector.collect(colVar == null ? null : colVar.getJSONObject("operand"), result.getInputCodes());
        if (colVar != null && colVar.containsKey("varCode") && !colVar.getString("varCode").isEmpty()) {
            result.getInputCodes().add(colVar.getString("varCode"));
        }
        JSONObject resultVar = model.getJSONObject("resultVar");
        OperandDependencyCollector.collect(resultVar == null ? null : resultVar.getJSONObject("operand"), result.getOutputCodes());
        if (resultVar != null && resultVar.containsKey("varCode") && !resultVar.getString("varCode").isEmpty()) {
            result.getOutputCodes().add(resultVar.getString("varCode"));
        }
        collectOperandValues(model.get("rowHeaderOperands"), result.getInputCodes());
        collectOperandValues(model.get("colHeaderOperands"), result.getInputCodes());
        collectOperandValues(model.get("cellOperands"), result.getInputCodes());
    }

    // ==================== 复杂交叉表 ====================

    /**
     * 解析复杂交叉表的分段条件、维度表达式与结果引用。
     *
     * @param model 当前设计器保存的模型对象
     * @param result 累积输入与输出编码的解析结果
     */
    private void parseCrossAdvModel(JSONObject model, ParseResult result) {
        // rowDimensions
        JSONArray rowDims = model.getJSONArray("rowDimensions");
        if (rowDims != null) {
            for (int i = 0; i < rowDims.size(); i++) {
                JSONObject dim = rowDims.getJSONObject(i);
                collectAdvancedCrossDimensionOperands(dim, result.getInputCodes());
                if (dim.containsKey("varCode") && !dim.getString("varCode").isEmpty()) {
                    result.getInputCodes().add(dim.getString("varCode"));
                }
                extractFromConditionRoot(dim.getJSONObject("conditionRoot"), result.getInputCodes());
            }
        }
        // colDimensions
        JSONArray colDims = model.getJSONArray("colDimensions");
        if (colDims != null) {
            for (int i = 0; i < colDims.size(); i++) {
                JSONObject dim = colDims.getJSONObject(i);
                collectAdvancedCrossDimensionOperands(dim, result.getInputCodes());
                if (dim.containsKey("varCode") && !dim.getString("varCode").isEmpty()) {
                    result.getInputCodes().add(dim.getString("varCode"));
                }
                extractFromConditionRoot(dim.getJSONObject("conditionRoot"), result.getInputCodes());
            }
        }
        // resultVar
        JSONObject resultVar = model.getJSONObject("resultVar");
        OperandDependencyCollector.collect(resultVar == null ? null : resultVar.getJSONObject("operand"), result.getOutputCodes());
        if (resultVar != null && resultVar.containsKey("varCode") && !resultVar.getString("varCode").isEmpty()) {
            result.getOutputCodes().add(resultVar.getString("varCode"));
        }
        collectOperandValues(model.get("cells"), result.getInputCodes());
    }

    // ==================== 评分卡 ====================

    /**
     * 收集评分项条件、积分表达式、总分及可选等级结果字段。
     *
     * @param model 当前设计器保存的模型对象
     * @param result 累积输入与输出编码的解析结果
     */
    private void parseScoreModel(JSONObject model, ParseResult result) {
        JSONArray items = model.getJSONArray("scoreItems");
        if (items != null) {
            for (int i = 0; i < items.size(); i++) {
                JSONObject item = items.getJSONObject(i);
                OperandDependencyCollector.collect(item.getJSONObject("leftOperand"), result.getInputCodes());
                OperandDependencyCollector.collect(item.getJSONObject("rightOperand"), result.getInputCodes());
                // conditionRoot（树形条件）
                extractFromConditionRoot(item.getJSONObject("conditionRoot"), result.getInputCodes());
                // condition（字符串表达式）
                extractFromExpr(item.getString("condition"), result.getInputCodes());
                // condVar
                if (item.containsKey("condVar") && !item.getString("condVar").isEmpty()) {
                    result.getInputCodes().add(item.getString("condVar"));
                }
            }
        }
        // resultVar
        JSONObject resultVar = model.getJSONObject("resultVar");
        OperandDependencyCollector.collect(resultVar == null ? null : resultVar.getJSONObject("operand"), result.getOutputCodes());
        if (resultVar != null && resultVar.containsKey("varCode") && !resultVar.getString("varCode").isEmpty()) {
            result.getOutputCodes().add(resultVar.getString("varCode"));
        }
        collectScorecardLevel(model, result);
    }

    // ==================== 复杂评分卡 ====================

    /**
     * 从复杂评分卡各维度与评分规则分别收集输入和结果目标。
     *
     * @param model 当前设计器保存的模型对象
     * @param result 累积输入与输出编码的解析结果
     */
    private void parseScoreAdvModel(JSONObject model, ParseResult result) {
        JSONArray groups = model.getJSONArray("dimensionGroups");
        if (groups != null) {
            for (int i = 0; i < groups.size(); i++) {
                JSONObject group = groups.getJSONObject(i);
                JSONArray dims = group.getJSONArray("dimensions");
                if (dims != null) {
                    for (int j = 0; j < dims.size(); j++) {
                        JSONObject dim = dims.getJSONObject(j);
                        OperandDependencyCollector.collect(dim.getJSONObject("operand"), result.getInputCodes());
                        OperandDependencyCollector.collect(dim.getJSONObject("subScoreOperand"), result.getOutputCodes());
                        if (dim.containsKey("varCode") && !dim.getString("varCode").isEmpty()) {
                            result.getInputCodes().add(dim.getString("varCode"));
                        }
                        JSONArray rules = dim.getJSONArray("rules");
                        if (rules != null) {
                            for (int k = 0; k < rules.size(); k++) {
                                JSONObject rule = rules.getJSONObject(k);
                                if (rule.containsKey("conditionRoot")) {
                                    extractFromConditionRoot(rule.getJSONObject("conditionRoot"), result.getInputCodes());
                                    continue;
                                }
                                JSONArray conditions = rule.getJSONArray("conditions");
                                if (conditions != null) for (int n = 0; n < conditions.size(); n++) {
                                    JSONObject condition = conditions.getJSONObject(n);
                                    OperandDependencyCollector.collect(condition.getJSONObject("leftOperand"), result.getInputCodes());
                                    OperandDependencyCollector.collect(condition.getJSONObject("rightOperand"), result.getInputCodes());
                                }
                                if (rule.containsKey("condVar") && !rule.getString("condVar").isEmpty()) {
                                    result.getInputCodes().add(rule.getString("condVar"));
                                }
                                extractFromExpr(rule.getString("condition"), result.getInputCodes());
                            }
                        }
                    }
                }
            }
        }
        // resultVar
        JSONObject resultVar = model.getJSONObject("resultVar");
        OperandDependencyCollector.collect(resultVar == null ? null : resultVar.getJSONObject("operand"), result.getOutputCodes());
        if (resultVar != null && resultVar.containsKey("varCode") && !resultVar.getString("varCode").isEmpty()) {
            result.getOutputCodes().add(resultVar.getString("varCode"));
        }
        collectScorecardLevel(model, result);
    }

    /**
     * 收集主维度及各分段取值、上下界操作数依赖。
     *
     * @param dim 复杂交叉表维度配置
     * @param inputs 累计读取侧字段编码的集合
     */
    private void collectAdvancedCrossDimensionOperands(JSONObject dim, Set<String> inputs) {
        OperandDependencyCollector.collect(dim.getJSONObject("operand"), inputs);
        JSONArray segments = dim.getJSONArray("segments");
        if (segments == null) return;
        for (int i = 0; i < segments.size(); i++) {
            JSONObject segment = segments.getJSONObject(i);
            OperandDependencyCollector.collect(segment.getJSONObject("valueOperand"), inputs);
            OperandDependencyCollector.collect(segment.getJSONObject("minOperand"), inputs);
            OperandDependencyCollector.collect(segment.getJSONObject("maxOperand"), inputs);
        }
    }

    /**
     * 仅在分级开启时将等级目标归入输出，将阈值结果操作数归入输入。
     *
     * @param model 当前设计器保存的模型对象
     * @param result 累积输入与输出编码的解析结果
     */
    private void collectScorecardLevel(JSONObject model, ParseResult result) {
        if (!ScorecardLevelCompiler.isEnabled(model)) return;
        JSONObject target = ScorecardLevelCompiler.getTarget(model);
        JSONObject operand = target.getJSONObject("operand");
        if (operand != null) OperandDependencyCollector.collect(operand, result.getOutputCodes());
        else if (target.getString("varCode") != null) result.getOutputCodes().add(target.getString("varCode"));
        JSONArray thresholds = model.getJSONArray("thresholds");
        for (int i = 0; i < thresholds.size(); i++) {
            OperandDependencyCollector.collectThreshold(thresholds.getJSONObject(i), result.getInputCodes());
        }
    }

    /**
     * 递归访问容器中的操作数，补充单元格实际读取的字段。
     *
     * @param value 当前单元格配置或嵌套值
     * @param inputs 累计读取侧字段编码的集合
     */
    private void collectOperandValues(Object value, Set<String> inputs) {
        if (value instanceof JSONObject) {
            JSONObject object = (JSONObject) value;
            if (object.getString("kind") != null) OperandDependencyCollector.collect(object, inputs);
            else for (Object nested : object.values()) collectOperandValues(nested, inputs);
        } else if (value instanceof JSONArray) {
            JSONArray array = (JSONArray) value;
            for (int i = 0; i < array.size(); i++) collectOperandValues(array.get(i), inputs);
        }
    }

    // ==================== QL脚本 ====================

    /**
     * 合并脚本声明的输入字段和正文中的候选标识符，结果用于静态提示。
     *
     * @param model 当前设计器保存的模型对象
     * @param result 累积输入与输出编码的解析结果
     */
    private void parseScriptModel(JSONObject model, ParseResult result) {
        // inputVars
        JSONArray inputVars = model.getJSONArray("inputVars");
        if (inputVars != null) {
            for (int i = 0; i < inputVars.size(); i++) {
                JSONObject v = inputVars.getJSONObject(i);
                if (v.containsKey("varCode") && !v.getString("varCode").isEmpty()) {
                    result.getInputCodes().add(v.getString("varCode"));
                }
            }
        }
        // 从 script 内容中提取变量引用（简单标识符提取）
        String script = model.getString("script");
        extractIdentifiers(script, result.getInputCodes());
    }

    // ==================== 兜底解析 ====================

    /**
     * 未识别的模型类型从根对象递归查找通用条件和动作。
     *
     * @param model 当前设计器保存的模型对象
     * @param result 累积输入与输出编码的解析结果
     */
    private void parseFallback(JSONObject model, ParseResult result) {
        recursiveExtract(model, result);
    }

    /**
     * 沿嵌套对象和数组兼容提取旧版表达式与动作字段。
     *
     * @param obj 当前递归位置的JSON值
     * @param result 累积输入与输出编码的解析结果
     */
    private void recursiveExtract(JSONObject obj, ParseResult result) {
        if (obj == null) return;
        for (String key : obj.keySet()) {
            Object val = obj.get(key);
            if (val == null) continue;

            if ("varCode".equals(key)) {
                String code = obj.getString("varCode");
                if (code != null && !code.isEmpty()) {
                    result.getInputCodes().add(code);
                }
            } else if ("conditionExpression".equals(key)) {
                if (val instanceof String) {
                    extractFromExpr((String) val, result.getInputCodes());
                } else if (val instanceof JSONObject) {
                    recursiveExtract((JSONObject) val, result);
                }
            } else if ("condition".equals(key)) {
                extractConditionObj(val, result.getInputCodes());
            } else if ("actions".equals(key) && val instanceof JSONArray) {
                JSONArray actions = (JSONArray) val;
                for (int i = 0; i < actions.size(); i++) {
                    JSONObject a = actions.getJSONObject(i);
                    if (a.containsKey("varCode") && !a.getString("varCode").isEmpty()) {
                        result.getOutputCodes().add(a.getString("varCode"));
                    }
                    if (a.containsKey("target") && !a.getString("target").isEmpty()) {
                        result.getOutputCodes().add(a.getString("target"));
                    }
                }
            } else if (val instanceof JSONObject) {
                recursiveExtract((JSONObject) val, result);
            } else if (val instanceof JSONArray) {
                JSONArray arr = (JSONArray) val;
                for (int i = 0; i < arr.size(); i++) {
                    Object item = arr.get(i);
                    if (item instanceof JSONObject) {
                        recursiveExtract((JSONObject) item, result);
                    }
                }
            }
        }
    }

    // ==================== 辅助方法 ====================

    /**
     * 识别旧版条件数组中的变量字段，并兼容从比较表达式左侧读取标识符。
     *
     * @param conditions 按顺序保存的条件条目
     * @param codes 接收去重变量编码的集合
     */
    private void extractFromConditions(JSONArray conditions, Set<String> codes) {
        if (conditions == null) return;
        for (int i = 0; i < conditions.size(); i++) {
            JSONObject c = conditions.getJSONObject(i);
            if (c.containsKey("varCode") && !c.getString("varCode").isEmpty()) {
                codes.add(c.getString("varCode"));
            }
            String expr = c.getString("conditionExpression");
            if (expr != null && !expr.isEmpty()) {
                // 从 "varCode > 5" 格式中提取变量名
                int opIdx = findOperatorIndex(expr);
                if (opIdx > 0) {
                    String var = expr.substring(0, opIdx).trim();
                    if (isIdentifier(var)) codes.add(var);
                }
            }
        }
    }

    /**
     * 从条件树递归收集叶子变量及表达式中出现的字段。
     *
     * @param root 当前条件组或叶子
     * @param codes 接收去重变量编码的集合
     */
    private void extractFromConditionRoot(JSONObject root, Set<String> codes) {
        if (root == null) return;
        OperandDependencyCollector.collect(root.getJSONObject("leftOperand"), codes);
        OperandDependencyCollector.collect(root.getJSONObject("rightOperand"), codes);
        // 叶子节点
        if ("leaf".equals(root.getString("type")) && root.containsKey("varCode") && !root.getString("varCode").isEmpty()) {
            codes.add(root.getString("varCode"));
        }
        if (root.containsKey("varCode") && !root.getString("varCode").isEmpty()) {
            codes.add(root.getString("varCode"));
        }
        // conditionExpression
        String expr = root.getString("conditionExpression");
        extractFromExpr(expr, codes);
        // condition
        extractConditionObj(root.get("condition"), codes);
        // children
        JSONArray children = root.getJSONArray("children");
        if (children != null) {
            for (int i = 0; i < children.size(); i++) {
                extractFromConditionRoot(children.getJSONObject(i), codes);
            }
        }
    }

    /**
     * 区分动作的赋值目标与值来源，递归检查分支和循环，旧式函数参数须有明确变量引用。
     *
     * @param actionData 动作配置数组
     * @param result 累积输入与输出编码的解析结果
     */
    private void extractFromActionData(JSONArray actionData, ParseResult result) {
        if (actionData == null) return;
        for (int i = 0; i < actionData.size(); i++) {
            JSONObject a = actionData.getJSONObject(i);
            String type = a.getString("type");
            OperandDependencyCollector.collect(a.getJSONObject("targetOperand"), result.getOutputCodes());
            OperandDependencyCollector.collect(a.getJSONObject("valueOperand"), result.getInputCodes());
            OperandDependencyCollector.collect(a.getJSONObject("leftOperand"), result.getInputCodes());
            OperandDependencyCollector.collect(a.getJSONObject("rightOperand"), result.getInputCodes());
            OperandDependencyCollector.collect(a.getJSONObject("matchOperand"), result.getInputCodes());
            OperandDependencyCollector.collect(a.getJSONObject("listOperand"), result.getInputCodes());
            OperandDependencyCollector.collect(a.getJSONObject("checkOperand"), result.getInputCodes());
            OperandDependencyCollector.collect(a.getJSONObject("trueOperand"), result.getInputCodes());
            OperandDependencyCollector.collect(a.getJSONObject("falseOperand"), result.getInputCodes());
            JSONArray operandArgs = a.getJSONArray("args");
            if (operandArgs != null) {
                for (int j = 0; j < operandArgs.size(); j++) {
                    Object arg = operandArgs.get(j);
                    if (arg instanceof JSONObject) OperandDependencyCollector.collect((JSONObject) arg, result.getInputCodes());
                }
            }
            if ("assign".equals(type)) {
                // target 是输出变量
                if (a.containsKey("target") && !a.getString("target").isEmpty()) {
                    result.getOutputCodes().add(a.getString("target"));
                }
                // value 中可能包含输入变量
                String val = a.getString("value");
                if (val != null && !val.isEmpty() && !isStringLiteral(val)) {
                    extractIdentifiers(val, result.getInputCodes());
                }
            } else if ("func-call".equals(type)) {
                if (a.containsKey("target") && !a.getString("target").isEmpty()) {
                    result.getOutputCodes().add(a.getString("target"));
                }
                // args 是输入参数
                JSONArray args = a.getJSONArray("args");
                JSONArray argRefs = a.getJSONArray("_argRefs");
                if (args != null && argRefs != null) {
                    for (int j = 0; j < args.size(); j++) {
                        JSONObject ref = j < argRefs.size() ? argRefs.getJSONObject(j) : null;
                        String arg = args.getString(j);
                        if (hasExplicitArgRef(ref) && arg != null && !arg.isEmpty()) {
                            result.getInputCodes().add(arg);
                        }
                    }
                }
            } else if ("if-block".equals(type)) {
                JSONArray branches = a.getJSONArray("branches");
                if (branches != null) {
                    for (int j = 0; j < branches.size(); j++) {
                        JSONObject branch = branches.getJSONObject(j);
                        OperandDependencyCollector.collect(branch.getJSONObject("leftOperand"), result.getInputCodes());
                        OperandDependencyCollector.collect(branch.getJSONObject("rightOperand"), result.getInputCodes());
                        addCode(branch.getString("condVar"), result.getInputCodes());
                        extractFromActionData(branch.getJSONArray("actions"), result);
                    }
                }
            } else if ("switch-block".equals(type)) {
                addCode(a.getString("matchVar"), result.getInputCodes());
                JSONArray cases = a.getJSONArray("cases");
                if (cases != null) {
                    for (int j = 0; j < cases.size(); j++) {
                        OperandDependencyCollector.collect(cases.getJSONObject(j).getJSONObject("valueOperand"), result.getInputCodes());
                        extractFromActionData(cases.getJSONObject(j).getJSONArray("actions"), result);
                    }
                }
                extractFromActionData(a.getJSONArray("defaultActions"), result);
            } else if ("foreach".equals(type)) {
                extractIdentifiers(a.getString("listExpr"), result.getInputCodes());
                extractFromActionData(a.getJSONArray("actions"), result);
            } else if ("ternary".equals(type)) {
                addCode(a.getString("condVar"), result.getInputCodes());
                addCode(a.getString("target"), result.getOutputCodes());
            } else if ("in-check".equals(type)) {
                addCode(a.getString("checkVar"), result.getInputCodes());
                addCode(a.getString("target"), result.getOutputCodes());
                JSONArray inOperands = a.getJSONArray("inOperands");
                if (inOperands != null) for (int j = 0; j < inOperands.size(); j++) OperandDependencyCollector.collect(inOperands.getJSONObject(j), result.getInputCodes());
            } else if ("template-str".equals(type)) {
                addCode(a.getString("target"), result.getOutputCodes());
                JSONArray parts = a.getJSONArray("parts");
                if (parts != null) {
                    for (int j = 0; j < parts.size(); j++) {
                        JSONObject part = parts.getJSONObject(j);
                        OperandDependencyCollector.collect(part.getJSONObject("operand"), result.getInputCodes());
                        if ("expr".equals(part.getString("type"))) {
                            extractIdentifiers(part.getString("content"), result.getInputCodes());
                        }
                    }
                }
            } else if ("rule-call".equals(type)) {
                addCode(a.getString("target"), result.getOutputCodes());
            }
        }
    }

    /**
     * 将非空编码加入结果集合，重复编码由集合去重。
     *
     * @param code 识别出的变量编码
     * @param codes 接收去重变量编码的集合
     */
    private void addCode(String code, Set<String> codes) {
        if (code != null && !code.isEmpty()) {
            codes.add(code);
        }
    }

    /**
     * 在兼容函数实参数组时区分显式变量引用与普通文本。
     *
     * @param ref 同一实参位置的引用描述
     * @return 是否保存了变量主键
     */
    private boolean hasExplicitArgRef(JSONObject ref) {
        return ref != null && (ref.getLong("_varId") != null || ref.getLong("varId") != null);
    }

    /**
     * 从条件表达式中提取非关键字标识符，追加到候选集合。
     *
     * @param expr 待扫描的条件表达式
     * @param codes 接收去重变量编码的集合
     */
    private void extractFromExpr(String expr, Set<String> codes) {
        if (expr == null || expr.isEmpty()) return;
        if (expr instanceof String) {
            String str = (String) expr;
            java.util.regex.Matcher m = IDENTIFIER_PATTERN.matcher(str);
            while (m.find()) {
                String token = m.group(1);
                if (!KEYWORDS.contains(token)) {
                    codes.add(token);
                }
            }
        }
    }

    /**
     * 对字符串条件和结构化条件树分别执行相应的变量扫描。
     *
     * @param cond 待检查的条件文本或条件对象
     * @param codes 接收去重变量编码的集合
     */
    private void extractConditionObj(Object cond, Set<String> codes) {
        if (cond == null) return;
        if (cond instanceof String) {
            extractFromExpr((String) cond, codes);
        } else if (cond instanceof JSONObject) {
            extractFromConditionRoot((JSONObject) cond, codes);
        }
    }

    /**
     * 扫描脚本中的标识符并过滤语言关键字，作为后续字段分析的候选。
     *
     * @param script 待扫描的脚本正文
     * @param codes 接收去重变量编码的集合
     */
    private void extractIdentifiers(String script, Set<String> codes) {
        if (script == null || script.isEmpty()) return;
        java.util.regex.Matcher m = IDENTIFIER_PATTERN.matcher(script);
        while (m.find()) {
            String token = m.group(1);
            if (!KEYWORDS.contains(token)) {
                codes.add(token);
            }
        }
    }

    /**
     * 在分析赋值右侧前识别首尾为同类引号的文本，避免把字面量当作变量。
     *
     * @param s 候选表达式文本
     * @return 是否符合单引号或双引号字面量的外形
     */
    private boolean isStringLiteral(String s) {
        if (s == null || s.length() < 2) return false;
        String trimmed = s.trim();
        return (trimmed.startsWith("\"") && trimmed.endsWith("\""))
                || (trimmed.startsWith("'") && trimmed.endsWith("'"));
    }

    /**
     * 校验旧条件左侧是否为简单标识符，排除数字开头和复合表达式。
     *
     * @param s 待检查的候选编码
     * @return 是否符合简单变量名格式
     */
    private boolean isIdentifier(String s) {
        if (s == null || s.isEmpty()) return false;
        return s.matches("[a-zA-Z_][a-zA-Z0-9_]*");
    }

    /**
     * 兼容旧版比较表达式，查找可用于截取左值的运算符。
     *
     * @param expr 待扫描的条件表达式
     * @return 运算符起始下标，未找到时为负一
     */
    private int findOperatorIndex(String expr) {
        if (expr == null) return -1;
        // 找到操作符的位置：==, !=, >=, <=, >, <, =, !=
        int idx = expr.indexOf("==");
        if (idx >= 0) return idx;
        idx = expr.indexOf("!=");
        if (idx >= 0) return idx;
        idx = expr.indexOf(">=");
        if (idx >= 0) return idx;
        idx = expr.indexOf("<=");
        if (idx >= 0) return idx;
        idx = expr.indexOf("=");
        if (idx >= 0) return idx;
        idx = expr.indexOf(">");
        if (idx >= 0) return idx;
        idx = expr.indexOf("<");
        if (idx >= 0) return idx;
        return -1;
    }
}

