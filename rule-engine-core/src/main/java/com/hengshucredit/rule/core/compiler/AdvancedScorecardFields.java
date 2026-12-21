package com.hengshucredit.rule.core.compiler;

import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** 子分在评分过程中写入，不能覆盖本次计算读取的字段、其他输出或编译器临时变量。 */
final class AdvancedScorecardFields {
    private final VarContext context;
    private record Target(String path, String type) {}
    private final Map<String, Target> targets = new LinkedHashMap<>();
    private final Set<String> inputs = new LinkedHashSet<>();

    AdvancedScorecardFields(VarContext context) {
        this.context = context;
    }

    /** 先按稳定引用解析实际写入路径，再判断脚本中的别名冲突。 */
    String register(JSONObject operand, String total, String path) {
        String kind = operand.getString("kind");
        String refType = operand.getString("refType");
        if (!("REFERENCE".equals(kind) || "PATH".equals(kind))
                || "FIXED".equalsIgnoreCase(operand.getString("versionMode"))
                || "ENGINE".equalsIgnoreCase(operand.getString("varSource"))
                || (refType != null && !refType.isBlank()
                    && !"VARIABLE".equalsIgnoreCase(refType) && !"DATA_OBJECT".equalsIgnoreCase(refType)
                    && !"DATA_OBJECT_ROOT".equalsIgnoreCase(refType))) {
            throw new IllegalArgumentException("子分赋值字段必须是可写字段或路径");
        }
        String code = OperandCompiler.compile(operand, context).trim();
        if (code.isEmpty() || code.equals("_result") || code.startsWith("_result.") || code.matches("_dim_[0-9]+_[0-9]+(\\..*)?")) {
            throw new IllegalArgumentException("子分赋值字段为空或使用了评分卡内部变量");
        }
        if (overlaps(code, total)) throw new IllegalArgumentException("子分赋值字段不能与总分字段冲突：" + code);
        for (String previous : targets.keySet()) {
            if (overlaps(code, previous)) throw new IllegalArgumentException("子分赋值字段重复或路径冲突：" + code);
        }
        targets.put(code, new Target(path, operand.getString("valueType")));
        return code;
    }

    /** 在读取全部维度后统一检查，防止前一个维度清空后续维度的输入。 */
    CompileResult validate(JSONObject model, String level) {
        if (targets.isEmpty()) return null;
        JSONArray groups = model.getJSONArray("dimensionGroups");
        for (int g = 0; g < groups.size(); g++) {
            JSONArray dimensions = groups.getJSONObject(g).getJSONArray("dimensions");
            if (dimensions == null) continue;
            for (int d = 0; d < dimensions.size(); d++) {
                JSONObject dim = dimensions.getJSONObject(d);
                readField(dim, "operand");
                JSONArray rules = dim.getJSONArray("rules");
                if (rules == null) continue;
                for (int r = 0; r < rules.size(); r++) {
                    JSONObject rule = rules.getJSONObject(r);
                    if (rule.containsKey("conditionRoot")) readCondition(rule.getJSONObject("conditionRoot"));
                    else readConditions(rule.getJSONArray("conditions"));
                }
            }
        }
        if (level != null) {
            JSONArray rows = model.getJSONArray("thresholds");
            for (int i = 0; i < rows.size(); i++) {
                JSONObject row = rows.getJSONObject(i);
                String op = row.getString("operator");
                if ("is_null".equals(op) || "not_null".equals(op)) read(row.getJSONObject("nullOperand"));
                else {
                    read(row.getJSONObject("minOperand"));
                    read(row.getJSONObject("maxOperand"));
                }
                read(row.getJSONObject("resultOperand"));
            }
        }
        for (var target : targets.entrySet()) {
            String code = target.getKey();
            if (level != null && overlaps(code, level)) {
                return error(target.getValue().path(), "子分赋值字段不能与等级字段冲突：" + code);
            }
            String type = target.getValue().type();
            if (type != null && !type.isBlank() && !OperandCompiler.isNumberType(type.trim().toUpperCase(Locale.ROOT))) {
                return error(target.getValue().path(), "子分赋值字段必须为数值类型：" + code);
            }
            if (inputs.stream().anyMatch(input -> overlaps(input, code))) {
                return error(target.getValue().path(), "子分赋值字段不能覆盖评分卡输入字段：" + code);
            }
        }
        return null;
    }

    static CompileResult error(String path, String message) {
        return CompileResult.fail("复杂评分卡编译失败: " + message, path);
    }

    private void readConditions(JSONArray nodes) {
        if (nodes == null) return;
        for (int i = 0; i < nodes.size(); i++) readCondition(nodes.getJSONObject(i));
    }

    private void readCondition(JSONObject node) {
        if ("group".equals(node.getString("type"))) {
            readConditions(node.getJSONArray("children"));
            return;
        }
        readField(node, "leftOperand");
        if (!ConditionOperandCompiler.isNoValueOperator(node.getString("operator"))) {
            read(node.getJSONObject("rightOperand"));
            if (node.getJSONObject("rightOperand") == null && "VAR".equals(node.getString("valueKind"))) {
                String code = context == null ? node.getString("value")
                        : context.resolveVar(node.getLong("_rightVarId"), node.getString("_rightRefType"), node.getString("value"));
                if (code != null) inputs.add(code);
            }
        }
    }

    private void readField(JSONObject field, String key) {
        JSONObject operand = field.getJSONObject(key);
        if (operand != null) {
            read(operand);
            return;
        }
        String code = field.getString("varCode");
        if (code == null || code.isBlank()) return;
        String resolved = context == null ? null : context.getScriptName(field.getString("_refType"), field.getLong("_varId"));
        inputs.add(resolved == null ? code : resolved);
    }

    /** 只遍历表达式节点。字面量对象中的 code 等属性是业务数据。 */
    private void read(Object node) {
        if (node instanceof JSONArray children) {
            children.forEach(this::read);
        } else if (node instanceof JSONObject operand) {
            String kind = operand.getString("kind");
            if ("LITERAL".equals(kind)) return;
            if ("REFERENCE".equals(kind) || "PATH".equals(kind)) {
                if (!"CONSTANT".equalsIgnoreCase(operand.getString("refType"))
                        && !"EXTERNAL_API".equalsIgnoreCase(operand.getString("refType"))
                        && !"FIXED".equalsIgnoreCase(operand.getString("versionMode"))) {
                    inputs.add(OperandCompiler.compile(operand, context));
                }
                return;
            }
            read(operand.get("operand"));
            read(operand.get("terms"));
            read(operand.get("args"));
            read(operand.get("items"));
            read(operand.get("target"));
            read(operand.get("accessor"));
        }
    }

    /** 与服务端出参去重规则保持一致，父路径与子路径互斥，同一对象的不同字段可并存。 */
    private static boolean overlaps(String first, String second) {
        String a = first.toLowerCase(Locale.ROOT);
        String b = second.toLowerCase(Locale.ROOT);
        return a.equals(b) || a.startsWith(b + ".") || b.startsWith(a + ".")
                || a.startsWith(b + "[") || b.startsWith(a + "[");
    }
}
