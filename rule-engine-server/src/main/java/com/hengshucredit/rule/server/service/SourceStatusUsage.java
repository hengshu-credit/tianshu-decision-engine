package com.hengshucredit.rule.server.service;

import com.alibaba.fastjson.JSON;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/** 从模型 JSON 中提取显式使用来源状态操作符的稳定引用。 */
final class SourceStatusUsage {

    /** 仅提供静态操作，禁止外部实例化。 */
    private SourceStatusUsage() {
    }

    /**
     * 扫描模型中显式使用来源状态的引用。调用入口见 {@code RuleRuntimeInvoker.doExecuteRule}。
     *
     * @param modelJson 设计器序列化的模型原文
     * @return 需要读取来源状态的资源键集合
     */
    static Set<String> scan(String modelJson) {
        if (modelJson == null || modelJson.trim().isEmpty()) return Collections.emptySet();
        Object root;
        try {
            root = JSON.parse(modelJson);
        } catch (RuntimeException ignored) {
            return Collections.emptySet();
        }
        Set<String> result = new LinkedHashSet<>();
        visit(root, result);
        return result;
    }

    /**
     * 递归检查表达式及子节点中的状态条件。供 {@code scan} 使用。
     *
     * @param value 待处理的原值
     * @param result 结果集合
     */
    private static void visit(Object value, Set<String> result) {
        if (value instanceof Map) {
            Map<?, ?> map = (Map<?, ?>) value;
            String operator = firstText(map.get("operator"), map.get("condOperator"));
            Object leftValue = map.get("leftOperand");
            addReference(operator, leftValue, result);
            Object segments = map.get("segments");
            Object operand = map.get("operand");
            if (segments instanceof Iterable && operand instanceof Map) {
                for (Object segment : (Iterable<?>) segments) {
                    if (segment instanceof Map) {
                        addReference(firstText(((Map<?, ?>) segment).get("operator")), operand, result);
                    }
                }
            }
            for (Object nested : map.values()) visit(nested, result);
        } else if (value instanceof Iterable) {
            for (Object nested : (Iterable<?>) value) visit(nested, result);
        }
    }

    /**
     * 按引用类型和主键登记需要读取的来源状态。供 {@code visit} 使用。
     *
     * @param operator 比较或计算使用的运算符
     * @param operand 结构化表达式节点
     * @param result 用于收集结果的集合，调用时原地追加
     */
    private static void addReference(String operator, Object operand, Set<String> result) {
        if (operator == null || !operator.startsWith("source_") || !(operand instanceof Map)) return;
        Map<?, ?> reference = (Map<?, ?>) operand;
        Object refId = reference.get("refId");
        String refType = firstText(reference.get("refType"));
        if (refId != null && refType != null) {
            result.add(refType.toUpperCase() + ":" + refId);
        }
    }

    /**
     * 按调用方传入的顺序选择首个有效文本。
     *
     * @param values 同一上下文中的值集合
     * @return 按顺序找到的首个有效文本
     */
    private static String firstText(Object... values) {
        for (Object value : values) {
            if (value != null && !String.valueOf(value).trim().isEmpty()) {
                return String.valueOf(value).trim();
            }
        }
        return null;
    }
}
