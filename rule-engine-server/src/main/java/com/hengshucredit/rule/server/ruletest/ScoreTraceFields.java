package com.hengshucredit.rule.server.ruletest;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 只投影执行快照中的评分配置，不传递订单值、任意脚本、函数参数或整份模型。 */
final class ScoreTraceFields {
    private ScoreTraceFields() {}

    static void number(Map<String,Object> out, String key, Map<?,?> spec, String source, int fallback) {
        if (spec.isEmpty()) return;
        Object value = spec.containsKey(source) ? spec.get(source) : fallback;
        if (value instanceof Number || value instanceof String) {
            try {
                double parsed = Double.parseDouble(value.toString());
                if (Double.isFinite(parsed)) out.put(key, parsed);
            } catch (NumberFormatException ignored) {
                // 旧配置中的无效权重不能用默认值展示。
            }
        }
    }

    /** 只展示配置里的字段名、常量与边界，动态值和函数入参不进入批量统计。 */
    static String levelCondition(Map<?,?> row) {
        Object op = row.get("operator");
        if ("is_null".equals(op) || "not_null".equals(op)) {
            String target = row.get("nullOperand") instanceof Map<?,?> ? bound(row, "null") : "分数";
            return target + ("is_null".equals(op) ? "为空" : "不为空");
        }
        String boundary = row.get("rangeBoundary") instanceof String value ? value : "[)";
        boolean noMin = Boolean.TRUE.equals(row.get("minInfinite"));
        boolean noMax = Boolean.TRUE.equals(row.get("maxInfinite"));
        return (noMin ? "(-∞" : (boundary.startsWith("[") ? "[" : "(") + bound(row, "min"))
                + ", " + (noMax ? "+∞)" : bound(row, "max") + (boundary.endsWith("]") ? "]" : ")"));
    }

    private static String bound(Map<?,?> row, String side) {
        Object value = row.get(side);
        if (row.get(side + "Operand") instanceof Map<?,?> operand) {
            if (!"LITERAL".equals(operand.get("kind"))) {
                if (("REFERENCE".equals(operand.get("kind")) || "PATH".equals(operand.get("kind")))
                        && operand.get("code") instanceof String code && code.length() <= 256) return code;
                return "数值表达式";
            }
            value = operand.get("value");
        }
        if (value instanceof Number) return value.toString();
        if (value instanceof String s && s.length() <= 96 && s.matches("[-+0-9.eE]+")) return s;
        return "未配置";
    }

    static void describe(Map<String,Object> out, Map<?,?> spec, boolean advanced) {
        if (spec.isEmpty()) return;
        number(out,"points",spec,"score",0);
        if (!advanced) number(out,"weight",spec,"weight",1);
        if (advanced && spec.containsKey("conditionRoot")) {
            TraceNodeFields.describe(out, spec, List.of());
            return;
        }
        List<?> clauses = advanced ? (spec.get("conditions") instanceof List<?> c ? c : List.of()) : List.of(spec);
        if (clauses.size() > 64) return;
        List<Map<String,Object>> conditions = new ArrayList<>();
        for (Object clause : clauses) {
            if (!(clause instanceof Map<?,?> source)) return;
            var field = reference(source, advanced);
            if (field.isEmpty()) return;
            var predicate = new LinkedHashMap<String,Object>();
            predicate.put("field", field);
            Object op = source.get(advanced ? "operator" : "condOperator");
            if (op == null && !advanced) op = "==";
            if (!(op instanceof String operator) || operator.length() > 32) return;
            predicate.put("operator",operator);
            Object value = source.get(advanced ? "value" : "condValue");
            if (source.get("rightOperand") instanceof Map<?,?> operand) {
                value = "LITERAL".equals(operand.get("kind")) ? operand.get("value") : null;
            }
            if (value instanceof Boolean || value instanceof Number ||
                    value instanceof String text && text.length() <= 96 && text.matches("[-+0-9.,\\s\\[\\]]+")) {
                predicate.put("threshold",value);
            }
            conditions.add(predicate);
        }
        out.put("conditions",conditions);
    }

    static Map<String,Object> reference(Map<?,?> source, boolean advanced) {
        var field = new LinkedHashMap<String,Object>();
        if (source.get("leftOperand") instanceof Map<?,?> operand) {
            if (!"REFERENCE".equals(operand.get("kind")) && !"PATH".equals(operand.get("kind"))) return Map.of();
            for (String key : List.of("kind","refId","refType","code","label","valueType","version","versionMode","resolvedVersion")) {
                copy(field,key,operand.get(key));
            }
            if (!field.containsKey("code") && !field.containsKey("label")) return Map.of();
        } else {
            copy(field,"varCode",source.get(advanced ? "varCode" : "condVar"));
            if (field.isEmpty()) return Map.of();
            copy(field,"varLabel",source.get(advanced ? "varLabel" : "conditionLabel"));
            copy(field,"varType",source.get(advanced ? "varType" : "condVarType"));
            for (String key : List.of("_varId","_refType","version","versionMode","resolvedVersion")) {
                copy(field,key,source.get(key));
            }
        }
        return field;
    }

    private static void copy(Map<String,Object> out, String key, Object value) {
        if (value instanceof String s && !s.isBlank() && s.length() <= 256 || value instanceof Number) {
            out.put(key, key.equals("refId") || key.equals("_varId") ? value.toString() : value);
        }
    }
}
