package com.hengshucredit.rule.server.service;

import com.alibaba.fastjson.JSON;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 数据库变量和数据对象共享稳定引用与类型转换。 */
final class SqlParameterValues {
    /** 仅提供静态操作，禁止外部实例化。 */
    private SqlParameterValues() { }
    /**
     * 提取查询参数绑定的字段路径。调用入口见 {@code resolve}。
     *
     * @param operand 结构化表达式节点
     * @param paths 待处理的路径集合
     * @return 查询参数绑定的字段路径
     * @throws IllegalArgumentException SQL 参数引用字段不存在或已停用
     */
    static String referencePath(Map<?, ?> operand, Map<String, String> paths) {
        String type = String.valueOf(operand.get("refType"));
        String key = type + ":" + operand.get("refId");
        if (!Set.of("VARIABLE", "CONSTANT", "DATA_OBJECT", "MODEL_OUTPUT").contains(type)
                || operand.get("refId") == null || paths == null || !paths.containsKey(key)) {
            throw new IllegalArgumentException("SQL 参数引用字段不存在或已停用：" + key);
        }
        return paths.get(key);
    }
    /**
     * 按引用身份解析并转换SQL参数。调用入口见 {@code DataObjectSourceResolver.queryParams}。
     *
     * @param configured 已配置
     * @param values 按字段名或资源键组织的取值
     * @param paths 待处理的路径集合
     * @param constants 常量
     * @return SQL参数取值列表
     */
    static List<Object> resolve(Object configured, Map<String, Object> values, Map<String, String> paths, Map<String, Object> constants) {
        if (configured == null) return List.of();
        if (!(configured instanceof List<?> items)) throw new IllegalArgumentException("SQL 参数必须是操作数数组");
        List<Object> result = new ArrayList<>();
        for (Object item : items) {
            if (!(item instanceof Map<?, ?> operand)) throw new IllegalArgumentException("SQL 参数必须通过内容选择器配置字段或固定值");
            if ("REFERENCE".equals(operand.get("kind"))) {
                String path = referencePath(operand, paths);
                String key = operand.get("refType") + ":" + operand.get("refId");
                result.add(constants.containsKey(key) ? constants.get(key) : ExternalApiRequestPlan.read(values, path));
            } else if ("LITERAL".equals(operand.get("kind"))) {
                result.add("NULL".equals(operand.get("valueType")) ? null : OperandValueResolver.resolve(JSON.toJSONString(operand), values));
            } else throw new IllegalArgumentException("SQL 参数仅支持稳定字段引用和固定值");
        }
        return result;
    }
}
