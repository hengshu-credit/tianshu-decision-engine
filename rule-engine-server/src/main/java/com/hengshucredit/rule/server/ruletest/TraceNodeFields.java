package com.hengshucredit.rule.server.ruletest;

import com.alibaba.fastjson.JSONArray;
import com.hengshucredit.rule.core.compiler.RuleSetCompiler;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 只取执行版本中可展示的条件和矩阵坐标。禁止从请求、表达式实际值或当前版本反推。 */
final class TraceNodeFields {
    private TraceNodeFields() {}

    private static List<?> list(Object value) { return value instanceof List<?> items ? items : List.of(); }
    private static Map<?,?> map(Object value) { return value instanceof Map<?,?> fields ? fields : Map.of(); }

    static List<Map<String,Object>> ruleItems(Map<?,?> model) {
        List<?> rules = list(model.get("rules"));
        if (rules.isEmpty() || rules.size() > 10000) return List.of();
        var order = new RuleSetCompiler().executionOrder((JSONArray)com.alibaba.fastjson.JSON.toJSON(rules));
        var rows = new ArrayList<Map<String,Object>>();
        for (int i : order) {
            var rule = map(rules.get(i));
            var row = new LinkedHashMap<String,Object>();
            if (rule.get("ruleName") instanceof String name) row.put("snapshotName",name);
            row.put("priority",rule.get("priority") instanceof Number n ? n : 1);
            row.put("order",i+1);
            describe(row,rule,List.of());
            rows.add(row);
        }
        return rows;
    }

    static void describe(Map<String,Object> target, Map<?,?> row, List<?> columns) {
        var root = map(row.get("conditionRoot"));
        if (!root.isEmpty()) {
            var tree = predicate(root,0,new int[]{128});
            if (!tree.isEmpty()) target.put("predicate",tree);
            return;
        }
        var conditions = list(row.get("conditions"));
        if (conditions.isEmpty() || conditions.size() > 128) return;
        List<Map<String,Object>> leaves = new ArrayList<>();
        for (int i = 0; i < conditions.size(); i++) {
            var condition = map(conditions.get(i));
            var field = i < columns.size() ? map(columns.get(i)) : condition;
            leaves.add(leaf(field,condition));
        }
        target.put("predicate", Map.of("op","AND","children",leaves));
    }

    private static Map<String,Object> predicate(Map<?,?> source, int depth, int[] remaining) {
        if (depth > 16 || --remaining[0] < 0) return Map.of();
        if ("leaf".equals(source.get("type"))) return leaf(source,source);
        if (!"group".equals(source.get("type"))) return Map.of();
        var items = list(source.get("children"));
        if (items.size() > remaining[0]) return Map.of();
        List<Map<String,Object>> children = new ArrayList<>();
        for (var item : items) children.add(predicate(map(item),depth+1,remaining));
        return Map.of("op","OR".equals(source.get("op")) ? "OR" : "AND","children",children);
    }

    private static Map<String,Object> leaf(Map<?,?> source, Map<?,?> condition) {
        var field = ScoreTraceFields.reference(source,true);
        if (field.isEmpty()) return Map.of();
        var out = new LinkedHashMap<String,Object>();
        out.put("field",field);
        out.put("operator",operator(condition));
        var right = map(condition.get("rightOperand"));
        if ("REFERENCE".equals(right.get("kind")) || "PATH".equals(right.get("kind"))) {
            var other = ScoreTraceFields.reference(Map.of("leftOperand",right),true);
            if (!other.isEmpty()) out.put("rightField",other);
        } else if (!"VAR".equalsIgnoreCase(String.valueOf(condition.get("valueKind")))) {
            var threshold = literal(right.isEmpty() ? condition.get("value") : right);
            if (threshold != null) out.put("threshold",threshold);
        }
        return out;
    }

    private static String operator(Map<?,?> condition) {
        return condition.get("operator") instanceof String op && op.length() <= 32 ? op : "==";
    }

    /** 仅白名单中的配置常量，绝不展开引用、函数和报文。 */
    private static Object literal(Object raw) {
        Object value = raw;
        if (raw instanceof Map<?,?> operand) {
            if (!"LITERAL".equals(operand.get("kind"))) return null;
            value = operand.get("value");
        }
        if (value instanceof Number || value instanceof Boolean) return value;
        if (value instanceof String s && s.length() <= 48 && s.matches("[-+\\p{L}0-9_., \\[\\]]+")) return s;
        return null;
    }

    static void matrixAxes(Map<String,Object> target, Map<?,?> model) {
        for (String axis : List.of("row","col")) {
            var dimensions = list(model.get(axis + "Dimensions"));
            List<List<Map<String,Object>>> levels = new ArrayList<>();
            if (dimensions.isEmpty()) {
                var headers = list(model.get(axis + "Headers"));
                var operands = list(model.get(axis + "HeaderOperands"));
                if (headers.isEmpty() || headers.size() > 10000) continue;
                List<Map<String,Object>> values = new ArrayList<>();
                for (int i = 0; i < headers.size(); i++) {
                    Object value = literal(i < operands.size() && operands.get(i) != null ? operands.get(i) : headers.get(i));
                    values.add(value == null ? Map.of() : Map.of("value",value));
                }
                levels.add(values);
            } else {
                if (dimensions.size() > 16) continue;
                for (var dimension : dimensions) {
                    var segments = list(map(dimension).get("segments"));
                    if (segments.isEmpty() || segments.size() > 10000) return;
                    List<Map<String,Object>> values = new ArrayList<>();
                    for (var item : segments) {
                        var segment = map(item);
                        var entry = new LinkedHashMap<String,Object>();
                        entry.put("operator",operator(segment));
                        if (segment.get("rangeBoundary") instanceof String bounds && List.of("[)","(]","[]","()").contains(bounds)) {
                            entry.put("rangeBoundary",bounds);
                        }
                        for (String key : List.of("value","min","max")) {
                            var operand = segment.get(key+"Operand");
                            Object v = literal(operand != null ? operand : segment.get(key));
                            if (v != null) entry.put(key,v);
                        }
                        values.add(entry);
                    }
                    levels.add(values);
                }
            }
            target.put(axis + "Levels",levels);
        }
    }

    static void cell(Map<String,Object> target, Object config) {
        Object value = literal(config);
        if (value != null) target.put("configured",value);
    }
}
