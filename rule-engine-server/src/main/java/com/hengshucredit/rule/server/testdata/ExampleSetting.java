package com.hengshucredit.rule.server.testdata;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.MissingNode;
import com.hengshucredit.rule.server.service.RuleTestSchemaService;
import java.util.List;

/**
 * 描述单个字段如何生成示例，支持自动、固定、指定方法、固定用例及显式省略。
 *
 * @param mode 字段选择的示例来源模式
 * @param fixed 配置的固定值文本
 * @param method 绑定的生成规则主键
 * @param caseValue 按需读取当前可见固定用例值的回调
 */
record ExampleSetting(String mode, String fixed, Long method, java.util.function.Supplier<JsonNode> caseValue) {
    /**
     * 创建不依赖固定用例的示例配置。
     *
     * @param mode 字段选择的示例来源模式
     * @param fixed 配置的固定值文本
     * @param method 绑定的生成规则主键
     */
    ExampleSetting(String mode, String fixed, Long method) { this(mode, fixed, method, null); }
    static final ExampleSetting AUTO = new ExampleSetting("AUTO",null,null);

    /**
     * 兼容旧字段未声明模式的情况，自动模式下优先采用已有方法绑定。
     *
     * @param mode 字段选择的示例来源模式
     * @param fixed 配置的固定值文本
     * @param method 绑定的生成规则主键
     * @param matched 通过字段绑定表取得的生成规则主键
     * @return 按优先级确定的实际示例配置
     */
    static ExampleSetting resolve(String mode,String fixed,Long method,Long matched) {
        if (mode == null || mode.isBlank()) mode = method != null ? "RULE" : fixed != null && !fixed.isEmpty() ? "FIXED" : "AUTO";
        return "AUTO".equals(mode) && matched != null ? new ExampleSetting("RULE",null,matched) : new ExampleSetting(mode,fixed,method);
    }
    /**
     * 合并父对象与子字段示例时检查是否有明确选择。
     *
     * @return 是否已指定自动以外的示例方式
     */
    boolean configured() { return !"AUTO".equals(mode); }
    /**
     * 无字段默认值时按已选方式生成测试参数。
     *
     * @param type 目标字段声明类型
     * @param path 目标字段在测试输入中的路径
     * @param label 字段显示名称
     * @param options 可选枚举项的JSON文本
     * @param rules 当前范围内可用的生成规则
     * @return 目标字段的 JSON 值或省略标记
     */
    JsonNode value(String type,String path,String label,String options,List<MockRule> rules) {
        return value(type,path,label,options,rules,null);
    }
    /**
     * 根据配置读取实时用例、固定值或规则结果，显式省略时返回缺失节点。
     *
     * @param type 目标字段声明类型
     * @param path 目标字段在测试输入中的路径
     * @param label 字段显示名称
     * @param options 可选枚举项的JSON文本
     * @param rules 当前范围内可用的生成规则
     * @param defaultValue 字段未命中规则时采用的默认值
     * @return 适合写入测试输入的独立 JSON 节点
     */
    JsonNode value(String type,String path,String label,String options,List<MockRule> rules,String defaultValue) {
        return switch (mode) {
            case "CASE" -> caseValue.get().deepCopy();
            case "NONE" -> MissingNode.getInstance();
            case "FIXED" -> fixed(type);
            case "RULE" -> {
                if (method == null) throw new IllegalArgumentException(path+" 尚未选择 Mock 方法");
                yield TestMockService.sample(type,path,label,method,options,rules);
            }
            case "AUTO" -> TestMockService.sample(type,path,label,null,options,rules,defaultValue);
            default -> throw new IllegalArgumentException("未知示例方式："+mode);
        };
    }
    /**
     * 按字段类型解析固定值，兼容集合、整数和小数别名及旧版带引号文本。
     *
     * @param type 目标字段声明类型
     * @return 解析后的固定值，未填时为缺失节点
     */
    private JsonNode fixed(String type) {
        if (fixed == null || fixed.isEmpty()) return MissingNode.getInstance();
        if (fixed.startsWith("\"") && fixed.endsWith("\"") && "STRING".equals(MockRule.group(type))) {
            try { return MockRule.parse(fixed); }
            catch (IllegalArgumentException ignored) { /* 兼容旧配置中的带引号文本 */ }
        }
        String inputType = switch (type == null ? "STRING" : type) {
            case "SET", "COLLECTION" -> "LIST";
            case "BYTE", "SHORT" -> "INTEGER";
            case "BIGDECIMAL" -> "DECIMAL";
            case "TIMESTAMP" -> "LONG";
            default -> type == null ? "STRING" : type;
        };
        Object configured = RuleTestSchemaService.parseConfiguredValue(fixed, inputType);
        return MockRule.JSON.valueToTree(configured);
    }
}
