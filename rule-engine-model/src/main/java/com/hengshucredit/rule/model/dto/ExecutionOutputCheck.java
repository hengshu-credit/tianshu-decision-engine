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
    /** 校验状态仅在单次遍历中使用，入口为静态方法 {@link #apply}。 */
    private ExecutionOutputCheck() {}
    /**
     * 检查准备对外输出的成功结果。发现非有限浮点数或循环引用时，原地清空业务结果，改为可重试失败并写入原因。
     *
     * @param result 即将记录或序列化的运行结果，null 或已有失败状态时直接跳过
     */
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

    /**
     * 深度优先检查的当前层。遍历完本层后标记容器已完成，允许其他分支共享该容器。
     *
     * @param container 当前检查的容器实例，以对象身份识别引用
     * @param values 尚待检查的子值迭代器
     */
    private record Frame(Object container, Iterator<?> values) {}
    /**
     * 用显式栈遍历映射值、集合和数组。只有重复进入仍在遍历的容器才算循环引用。
     *
     * @param value 待检查的业务结果根对象，可为空
     * @return 首个非有限数值或循环引用的错误说明，未发现问题时返回 null
     */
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

    /**
     * 按容器类型获取待校验子值，跳过不可能包含引用或非有限浮点数的基本类型数组。
     *
     * @param value 已确认是映射、集合或数组的容器
     * @return 仅遍历值的迭代器，映射键不参与检查
     */
    private static Iterator<?> children(Object value) {
        if (value instanceof Map<?,?> map) return map.values().iterator();
        if (value instanceof Collection<?> items) return items.iterator();
        // Integral primitive arrays (notably image bytes) cannot contain invalid numbers or references.
        Class<?> type = value.getClass().getComponentType();
        if (type.isPrimitive() && type != double.class && type != float.class) return java.util.Collections.emptyIterator();
        return new Iterator<Object>() {
            /** 当前数组的元素总数，用于限制反射读取范围。 */
            final int length = Array.getLength(value);
            /** 下一次读取的零起始数组下标。 */
            int index;
            /**
             * 检查当前数组是否还有待校验元素。
             *
             * @return 下标仍在数组范围内时为 true
             */
            public boolean hasNext() { return index < length; }
            /**
             * 在确认存在下一项后读取数组元素，并将下标前移一位。
             *
             * @return 当前下标的元素，基本类型值由反射装箱
             */
            public Object next() { return Array.get(value,index++); }
        };
    }
}
