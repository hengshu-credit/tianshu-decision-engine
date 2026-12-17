package com.hengshucredit.rule.core.engine;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 在整体规则提前终止时，按根规则输出定义收集当前已产生的结果。
 */
public final class RuleTerminationResultCollector {

    /**
     * 限制实例化，全链提前终止时通过静态入口汇总根规则输出。
     */
    private RuleTerminationResultCollector() {
    }

    /**
     * 在整体提前终止时按根规则声明顺序收集结果，保留未赋值的空字段。
     *
     * @param values 终止时的共享业务字段
     * @param outputScriptNames 根规则声明的脚本字段名
     * @return 以完整字段路径为键的有序结果
     */
    public static Map<String, Object> collect(Map<String, Object> values,
                                              Collection<String> outputScriptNames) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (outputScriptNames == null) {
            return result;
        }
        for (String scriptName : outputScriptNames) {
            if (scriptName != null && !scriptName.trim().isEmpty()) {
                String normalized = scriptName.trim();
                result.put(normalized, readPath(values, normalized));
            }
        }
        return result;
    }

    /**
     * 逐段读取根输出路径，中间节点必须是映射。
     *
     * @param values 共享业务字段
     * @param path 点分输出路径
     * @return 末级字段值，路径缺失时为 null
     */
    private static Object readPath(Map<String, Object> values, String path) {
        Object current = values;
        for (String part : path.split("\\.")) {
            if (!(current instanceof Map)) {
                return null;
            }
            current = ((Map<?, ?>) current).get(part);
        }
        return current;
    }
}
