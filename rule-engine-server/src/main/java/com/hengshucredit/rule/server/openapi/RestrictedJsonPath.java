package com.hengshucredit.rule.server.openapi;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 只允许确定性对象属性和非负数组下标的 JSONPath。 */
public final class RestrictedJsonPath {

    /**
     * 限制实例化，请求字段提取只允许确定的属性和下标路径。
     */
    private RestrictedJsonPath() {
    }

    /**
     * 按路径顺序访问对象或列表，不执行通配、过滤等表达式。
     *
     * @param root 请求正文根对象
     * @param path 以美元符号开始的受限 JSONPath
     * @return 字段值，类型不匹配、缺键或越界时返回 null
     */
    public static Object read(Object root, String path) {
        List<PathPart> parts = parse(path);
        Object current = root;
        for (PathPart part : parts) {
            if (part.property != null) {
                if (!(current instanceof Map)) return null;
                Map<?, ?> values = (Map<?, ?>) current;
                if (!values.containsKey(part.property)) return null;
                current = values.get(part.property);
            } else {
                if (!(current instanceof List)) return null;
                List<?> values = (List<?>) current;
                if (part.index < 0 || part.index >= values.size()) return null;
                current = values.get(part.index);
            }
        }
        return current;
    }

    /**
     * 将属性名、带引号的键及非负数组下标解析为路径片段。
     *
     * @param path 待验证的 JSONPath 文本
     * @return 有序访问步骤，根路径对应空列表
     */
    private static List<PathPart> parse(String path) {
        if (path == null || path.isEmpty() || path.charAt(0) != '$') {
            throw invalid(path);
        }
        List<PathPart> parts = new ArrayList<>();
        int cursor = 1;
        while (cursor < path.length()) {
            char marker = path.charAt(cursor);
            if (marker == '.') {
                int start = ++cursor;
                while (cursor < path.length() && path.charAt(cursor) != '.' && path.charAt(cursor) != '[') {
                    char current = path.charAt(cursor);
                    if (!isPropertyCharacter(current)) throw invalid(path);
                    cursor++;
                }
                if (start == cursor) throw invalid(path);
                parts.add(PathPart.property(path.substring(start, cursor)));
                continue;
            }
            if (marker == '[') {
                int start = ++cursor;
                if (cursor < path.length() && path.charAt(cursor) == '"') {
                    cursor++;
                    boolean escaped = false;
                    while (cursor < path.length()) {
                        char current = path.charAt(cursor);
                        if (!escaped && current == '"') break;
                        escaped = !escaped && current == '\\';
                        cursor++;
                    }
                    if (cursor + 1 >= path.length() || path.charAt(cursor + 1) != ']') throw invalid(path);
                    try {
                        parts.add(PathPart.property((String) com.alibaba.fastjson.JSON.parse(path.substring(start, cursor + 1))));
                    } catch (RuntimeException error) { throw invalid(path); }
                    cursor += 2;
                    continue;
                }
                while (cursor < path.length() && Character.isDigit(path.charAt(cursor))) cursor++;
                if (start == cursor || cursor >= path.length() || path.charAt(cursor) != ']') throw invalid(path);
                try {
                    parts.add(PathPart.index(Integer.parseInt(path.substring(start, cursor))));
                } catch (NumberFormatException e) {
                    throw invalid(path);
                }
                cursor++;
                continue;
            }
            throw invalid(path);
        }
        return parts;
    }

    /**
     * 判断点号后未引用的属性名是否允许该字符。
     *
     * @param value 当前待验证字符
     * @return 为字母、数字、下划线或连字符时为 true
     */
    private static boolean isPropertyCharacter(char value) {
        return Character.isLetterOrDigit(value) || value == '_' || value == '-';
    }

    /**
     * 将非法路径及支持的语法限制合并为配置错误。
     *
     * @param path 错误路径原文
     * @return 用于拒绝不确定路径的参数异常
     */
    private static IllegalArgumentException invalid(String path) {
        return new IllegalArgumentException("仅支持确定性属性和数组下标的受限 JSONPath: " + path);
    }

    /**
     * 受限路径中的单步访问，表示完整属性名或数组中的非负下标。
     */
    private static class PathPart {
        private final String property;
        private final int index;

        /**
         * 描述一次属性读取或数组访问。
         *
         * @param property 对象属性名，数组访问时为空
         * @param index 列表下标，读取属性时为负一
         */
        private PathPart(String property, int index) {
            this.property = property;
            this.index = index;
        }

        /**
         * 为对象字段访问生成路径步骤。
         *
         * @param value 去除引号后的属性名
         * @return 按完整名称取值的属性步骤
         */
        private static PathPart property(String value) {
            return new PathPart(value, -1);
        }

        /**
         * 为列表访问生成路径步骤。
         *
         * @param value 从零开始的下标
         * @return 按位置取值的下标步骤
         */
        private static PathPart index(int value) {
            return new PathPart(null, value);
        }
    }
}
