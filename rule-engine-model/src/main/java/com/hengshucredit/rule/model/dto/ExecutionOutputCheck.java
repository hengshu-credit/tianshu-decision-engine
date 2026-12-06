package com.hengshucredit.rule.model.dto;

import com.hengshucredit.rule.model.PlatformCode;
import java.lang.reflect.Array;
import java.util.ArrayDeque;
import java.util.Collection;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.Map;

/** 在成功结果进入日志、持久回执和 HTTP 序列化之前检查业务 JSON 树。 */
public final class ExecutionOutputCheck {
    private ExecutionOutputCheck() {}
    public static void apply(RuleResult result) {
        if (result == null || !result.isSuccess()) return;
        String error = invalid(result.getResult());
        if (error == null) return;
        result.setSuccess(false);
        result.setResult(null);
        result.setExecutionStatus("FAILED_RETRYABLE");
        result.setPlatformCode(PlatformCode.RESULT_ERROR.code());
        result.setErrorMessage(error);
    }

    private record Frame(Object container, Iterator<?> values) {}
    private static String invalid(Object value) {
        var stack = new ArrayDeque<Frame>();
        var seen = new IdentityHashMap<Object,Boolean>();
        while (true) {
            if (value instanceof Double d && !Double.isFinite(d) || value instanceof Float f && !Float.isFinite(f))
                return "执行结果包含非有限数值";
            if (value instanceof Map<?,?> || value instanceof Collection<?> || value != null && value.getClass().isArray()) {
                Boolean done = seen.get(value);
                if (Boolean.FALSE.equals(done)) return "执行结果存在循环引用";
                if (done == null) {
                    seen.put(value,false);
                    stack.push(new Frame(value, children(value)));
                }
            }
            while (!stack.isEmpty() && !stack.peek().values().hasNext()) seen.put(stack.pop().container(),true);
            if (stack.isEmpty()) return null;
            value = stack.peek().values().next();
        }
    }

    private static Iterator<?> children(Object value) {
        if (value instanceof Map<?,?> map) return map.values().iterator();
        if (value instanceof Collection<?> items) return items.iterator();
        // Integral primitive arrays (notably image bytes) cannot contain invalid numbers or references.
        Class<?> type = value.getClass().getComponentType();
        if (type.isPrimitive() && type != double.class && type != float.class) return java.util.Collections.emptyIterator();
        return new Iterator<Object>() {
            final int length = Array.getLength(value);
            int index;
            public boolean hasNext() { return index < length; }
            public Object next() { return Array.get(value,index++); }
        };
    }
}
