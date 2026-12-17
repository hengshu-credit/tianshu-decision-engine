package com.hengshucredit.rule.server.transfer;

import com.alibaba.fastjson.JSON;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/** 严格 JSON Pointer，保留 JSON 字符串存储形式；不支持模糊匹配或按名称查找。 */
final class TransferJsonPath {
    /**
     * 限制实例化，归档配置的路径读取和替换共用同一遍历规则。
     */
    private TransferJsonPath() { }

    /**
     * 将原始子属性名按 JSON 指针规则转义并追加到父路径。
     *
     * @param path 父指针
     * @param key 未转义的属性名
     * @return 子字段完整路径
     */
    static String child(String path, String key) { return path + "/" + key.replace("~", "~0").replace("/", "~1"); }

    /**
     * 按迁移指针读取嵌套对象、数组或内嵌 JSON 中的值。
     *
     * @param root 配置根节点
     * @param pointer 指向配置属性或数组元素的转义路径
     * @return 指针命中的原始内容
     */
    static Object read(Object root, String pointer) {
        return visit(root, tokens(pointer), 0, null, false, null);
    }

    /**
     * 按已验证的路径原地替换引用值，保留其他配置。
     *
     * @param root 待改写的根配置
     * @param pointer 指向配置属性或数组元素的转义路径
     * @param value 替换后的目标引用
     */
    static void replace(Map<String, Object> root, String pointer, Object value) {
        replace(root, pointer, value, null);
    }

    /**
     * 改写配置中的引用并允许在末级映射上补充字段类型等元数据。
     *
     * @param root 待改写的根配置
     * @param pointer 指向配置属性或数组元素的转义路径
     * @param value 替换后的值
     * @param updateOwner 更新末级属性所在对象的可选回调
     */
    static void replace(Map<String, Object> root, String pointer, Object value, Consumer<Map<String, Object>> updateOwner) {
        visit(root, tokens(pointer), 0, value, true, updateOwner);
    }

    /**
     * 校验路径以斜杠开始，并保留空的末级键。
     *
     * @param pointer 指向配置属性或数组元素的转义路径
     * @return 尚未反转义的有序路径片段
     */
    private static String[] tokens(String pointer) {
        if (pointer == null || !pointer.startsWith("/")) throw new IllegalArgumentException("迁移引用路径无效");
        return pointer.substring(1).split("/", -1);
    }

    /**
     * 递归处理属性、数组下标和内嵌 JSON。写入时逐层重组字符串化的配置。
     *
     * @param node 当前配置节点
     * @param tokens 已拆分的路径
     * @param offset 当前路径片段下标
     * @param replacement 待替换的值
     * @param write 是否执行写入
     * @param updateOwner 末级对象更新回调
     * @return 读取模式返回目标值，写入模式返回更新后的当前节点
     */
    @SuppressWarnings("unchecked")
    private static Object visit(Object node, String[] tokens, int offset, Object replacement, boolean write,
                                Consumer<Map<String, Object>> updateOwner) {
        if (offset == tokens.length) return write ? replacement : node;
        String token = tokens[offset].replace("~1", "/").replace("~0", "~");
        if (node instanceof String text && "@json".equals(token)) {
            Object nested;
            try { nested = JSON.parse(text); }
            catch (RuntimeException error) { throw new IllegalArgumentException("迁移引用指向非法 JSON", error); }
            Object result = visit(nested, tokens, offset + 1, replacement, write, updateOwner);
            return write ? CanonicalJson.write(result) : result;
        }
        if (node instanceof Map<?, ?> raw && raw.containsKey(token)) {
            Map<String, Object> map = (Map<String, Object>) raw;
            Object result = visit(map.get(token), tokens, offset + 1, replacement, write, updateOwner);
            if (updateOwner != null && offset == tokens.length - 1) updateOwner.accept(map);
            if (write) { map.put(token, result); return map; }
            return result;
        }
        if (node instanceof List<?> raw && token.matches("0|[1-9][0-9]*")) {
            int index;
            try { index = Integer.parseInt(token); }
            catch (NumberFormatException error) { throw new IllegalArgumentException("迁移引用数组索引无效", error); }
            if (index < raw.size()) {
                List<Object> list = (List<Object>) raw;
                Object result = visit(list.get(index), tokens, offset + 1, replacement, write, updateOwner);
                if (write) { list.set(index, result); return list; }
                return result;
            }
        }
        throw new IllegalArgumentException("迁移引用路径不存在: /" + String.join("/", tokens));
    }
}
