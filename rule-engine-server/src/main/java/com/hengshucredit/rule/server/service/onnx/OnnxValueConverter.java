package com.hengshucredit.rule.server.service.onnx;

import java.lang.reflect.Array;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 将原生张量形状及预测值转换为平台可序列化的 Java 数据，保留嵌套层次与标量类型。 */
public final class OnnxValueConverter {

    /** 限定为无状态静态转换工具。 */
    private OnnxValueConverter() {
    }

    /**
     * 递归转换数组、可迭代对象和映射，映射键统一为字符串，数字和其他标量保留原类型。
     *
     * @param value 从运行时节点读取的原始结果
     * @return 可序列化的嵌套列表、映射、原值或空值
     */
    public static Object toJava(Object value) {
        if (value == null) return null;
        Class<?> type = value.getClass();
        if (type.isArray()) {
            int length = Array.getLength(value);
            List<Object> result = new ArrayList<>(length);
            for (int i = 0; i < length; i++) {
                result.add(toJava(Array.get(value, i)));
            }
            return result;
        }
        if (value instanceof Iterable) {
            List<Object> result = new ArrayList<>();
            for (Object item : (Iterable<?>) value) result.add(toJava(item));
            return result;
        }
        if (value instanceof Map) {
            Map<String, Object> result = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
                result.put(String.valueOf(entry.getKey()), toJava(entry.getValue()));
            }
            return result;
        }
        return value;
    }

    /**
     * 按原维度顺序导出张量形状用于元数据展示。
     *
     * @param shape 原生张量的维度数组
     * @return 各维长度列表，缺少形状时返回空列表
     */
    public static List<Long> shape(long[] shape) {
        List<Long> result = new ArrayList<>();
        if (shape == null) return result;
        for (long dimension : shape) result.add(dimension);
        return result;
    }
}
