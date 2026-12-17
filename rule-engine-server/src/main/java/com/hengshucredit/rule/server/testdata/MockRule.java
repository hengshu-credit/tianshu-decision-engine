package com.hengshucredit.rule.server.testdata;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.*;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 描述一条可供字段自动匹配或显式绑定的生成规则，预览和正式生成使用同一套参数与类型校验。
 *
 * @param id 测试数据生成规则主键
 * @param name 生成规则展示名称
 * @param valueType 允许输出的值类型分组
 * @param matchNames 逗号分隔的字段匹配名称
 * @param generator 固定值、模板、随机值或Faker等生成方式
 * @param configJson 生成器专用参数JSON
 * @param builtin 是否为内置规则
 * @param projectId 所属项目主键，全局资源为空
 * @param projectName 所属项目的展示名称
 */
public record MockRule(Long id, String name, String valueType, String matchNames, String generator,
                       String configJson, boolean builtin, Long projectId, String projectName) {
    /**
     * 创建没有项目归属信息的生成规则，供全局规则和兼容调用使用。
     *
     * @param id 测试数据生成规则主键
     * @param name 生成规则展示名称
     * @param valueType 允许输出的值类型分组
     * @param matchNames 逗号分隔的字段匹配名称
     * @param generator 固定值、模板、随机值或Faker等生成方式
     * @param configJson 生成器专用参数JSON
     * @param builtin 是否为内置规则
     */
    public MockRule(Long id, String name, String valueType, String matchNames, String generator, String configJson, boolean builtin) {
        this(id,name,valueType,matchNames,generator,configJson,builtin,null,null);
    }
    static final ObjectMapper JSON = new ObjectMapper().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    /**
     * 在保存或预览前解析 JSON 参数，空文档或格式错误时提供一致提示。
     *
     * @param raw 生成参数或测试内容原文
     * @return 解析后的值节点
     */
    static JsonNode parse(String raw) {
        try {
            JsonNode node = JSON.readTree(raw);
            if (node == null || node.isMissingNode()) throw new IllegalArgumentException("请输入有效 JSON");
            return node;
        }
        catch (JsonProcessingException | IllegalArgumentException ex) { throw new IllegalArgumentException("请输入有效 JSON"); }
    }
    /**
     * 将平台细分类型归入可匹配的生成类别，兼容数字、日期和容器别名。
     *
     * @param type 目标字段声明类型
     * @return 供规则匹配的值类型分组
     */
    static String group(String type) {
        return switch (type == null ? "" : type.toUpperCase(Locale.ROOT)) {
            case "INT","INTEGER","BYTE","SHORT","LONG","FLOAT","DOUBLE","DECIMAL","BIGDECIMAL","PROBABILITY","NUMBER" -> "NUMBER";
            case "BOOL","BOOLEAN" -> "BOOLEAN";
            case "ARRAY","LIST","VECTOR","SET","COLLECTION" -> "LIST";
            case "OBJECT","MAP" -> "OBJECT";
            case "DATE","LOCALDATE" -> "DATE";
            case "DATETIME","LOCALDATETIME" -> "DATETIME";
            case "TIMESTAMP" -> "TIMESTAMP";
            default -> "STRING";
        };
    }
    /**
     * 对 Faker 生成方式查询已登记的方法签名。
     *
     * @return 匹配的方法定义，非 Faker 或未匹配时为空
     */
    private FakerMethods.Entry fakerMethod() {
        return "FAKER".equals(generator) ? FakerMethods.METHODS.get(FakerMethods.methodKey(parse(configJson))) : null;
    }
    /**
     * 为目录筛选提供所属模块的稳定编码。
     *
     * @return Faker 模块名或基础规则标识
     */
    @com.fasterxml.jackson.annotation.JsonProperty(access = com.fasterxml.jackson.annotation.JsonProperty.Access.READ_ONLY)
    public String getRuleTypeCode() {
        var method = fakerMethod();
        return method == null ? "base" : method.module();
    }
    /**
     * 为列表显示规则所属类别。
     *
     * @return 内置方法分类或基础规则名称
     */
    @com.fasterxml.jackson.annotation.JsonProperty(access = com.fasterxml.jackson.annotation.JsonProperty.Access.READ_ONLY)
    public String getRuleType() {
        var method = fakerMethod();
        return method == null ? "基础规则" : method.category();
    }
    /**
     * 自动匹配字段时按名称或展示标签进行忽略大小写的精确比较。
     *
     * @param key 字段路径或末级名称
     * @param label 字段显示名称
     * @return 是否存在命中的匹配名称
     */
    boolean matches(String key, String label) {
        if (matchNames.isBlank()) return false;
        return matchKeys(matchNames).anyMatch(s -> s.equalsIgnoreCase(key) || s.equalsIgnoreCase(label));
    }
    /**
     * 拆分中英文逗号分隔的匹配名，跳过空项并移除根路径前缀。
     *
     * @param names 保存的匹配名称文本
     * @return 依次提供候选名称的流
     */
    static java.util.stream.Stream<String> matchKeys(String names) {
        return Arrays.stream(names.split("[,，]")).map(String::trim)
                .map(s -> s.startsWith("$.") ? s.substring(2) : s)
                .filter(s -> !s.isEmpty());
    }
    /** 按生成方式校验输出类别、参数结构、数值上下限及小数精度，参数不兼容时拒绝保存或预览。 */
    void validate() {
        if (name == null || name.isBlank() || name.length() > 128 || matchNames == null || matchNames.length() > 512
                || configJson == null || configJson.length() > 65536 || generator == null || valueType == null
                || !group(valueType).equals(valueType)) throw new IllegalArgumentException("请核对规则名称、字段类型和生成配置");
        JsonNode config = parse(configJson);
        boolean valid = switch (generator) {
            case "FAKER" -> {
                var method = FakerMethods.METHODS.get(FakerMethods.methodKey(config));
                if (method == null || !method.resultTypes().contains(valueType)) yield false;
                FakerGenerator.validateArguments(method, config);
                if (config.path("args").isEmpty() && !method.type().equals(valueType)) yield false;
                yield true;
            }
            case "FIXED" -> compatible(config);
            case "CHOICE" -> config.isArray() && !config.isEmpty() && config.valueStream().allMatch(this::compatible);
            case "TEMPLATE" -> valueType.equals("STRING") && config.isTextual();
            case "DECIMAL" -> valueType.equals("NUMBER") && config.isArray() && config.size()==3
                    && config.get(0).isNumber() && config.get(1).isNumber() && config.get(2).isInt()
                    && config.get(2).intValue() >= 0 && config.get(2).intValue() <= 8
                    && config.get(0).decimalValue().scale() <= config.get(2).intValue()
                    && config.get(1).decimalValue().scale() <= config.get(2).intValue()
                    && config.get(0).decimalValue().compareTo(config.get(1).decimalValue()) <= 0;
            case "INTEGER" -> valueType.equals("NUMBER") && config.isArray() && config.size() == 2
                    && config.get(0).isIntegralNumber() && config.get(1).isIntegralNumber()
                    && config.get(0).canConvertToInt() && config.get(1).canConvertToInt()
                    && config.get(0).intValue() <= config.get(1).intValue();
            case "TEXT","PHONE","EMAIL","UUID" -> valueType.equals("STRING");
            case "DATE","BOOLEAN","DATETIME","TIMESTAMP" -> valueType.equals(generator);
            default -> false;
        };
        if (!valid) throw new IllegalArgumentException("生成方式或 JSON 参数与字段类型不匹配");
    }
    /**
     * 判断候选值能否由当前规则直接返回。
     *
     * @param node 待验证的示例值节点
     * @return 是否符合当前规则的声明类型
     */
    private boolean compatible(JsonNode node) {
        return compatible(valueType,node);
    }
    /**
     * 按 JSON 节点种类核对字段类型，缺失节点不视为有效示例。
     *
     * @param valueType 允许输出的值类型分组
     * @param node 待验证的示例值节点
     * @return 声明的值类别与节点类型是否相符
     */
    static boolean compatible(String valueType, JsonNode node) {
        if (node == null || node.isMissingNode()) return false;
        return switch (valueType) {
            case "OBJECT" -> node.isObject();
            case "LIST" -> node.isArray();
            case "BOOLEAN" -> node.isBoolean();
            case "NUMBER","TIMESTAMP" -> node.isNumber();
            default -> node.isTextual();
        };
    }
    /**
     * 按当前规则生成一个值，数值范围、模板与 Faker 参数均来自已保存配置。
     *
     * @return 可用于预览或写入字段的 JSON 值
     */
    JsonNode sample() {
        ThreadLocalRandom rng = ThreadLocalRandom.current();
        JsonNode config = parse(configJson);
        return switch (generator) {
            case "FAKER" -> {
                var value = FakerGenerator.sample(FakerMethods.methodKey(config), config.path("args"));
                if (!compatible(value)) throw new IllegalArgumentException("所选参数生成结果与字段类型 " + valueType + " 不符");
                yield value;
            }
            case "FIXED" -> config;
            case "CHOICE" -> config.get(rng.nextInt(config.size()));
            case "INTEGER" -> LongNode.valueOf(rng.nextLong(config.get(0).longValue(), config.get(1).longValue()+1));
            case "TEMPLATE" -> TextNode.valueOf(config.asText().replace("{uuid}",UUID.randomUUID().toString())
                    .replace("{date}",LocalDate.now().toString()).replace("{digits}",String.valueOf(rng.nextInt(100000,1000000)))
                    .replace("{phone}","13"+rng.nextLong(100000000L,1000000000L)));
            case "DECIMAL" -> {
                var min = config.get(0).decimalValue();
                var range = config.get(1).decimalValue().subtract(min);
                yield DecimalNode.valueOf(min.add(range.multiply(java.math.BigDecimal.valueOf(rng.nextDouble())))
                        .setScale(config.get(2).intValue(),java.math.RoundingMode.HALF_UP));
            }
            case "PHONE" -> TextNode.valueOf("13" + rng.nextLong(100000000L, 1000000000L));
            case "EMAIL" -> TextNode.valueOf("test" + rng.nextInt(1000000) + "@example.com");
            case "UUID" -> TextNode.valueOf(UUID.randomUUID().toString());
            case "DATETIME","TIMESTAMP" -> fallback(generator);
            case "DATE" -> TextNode.valueOf(LocalDate.now().minusDays(rng.nextInt(365)).toString());
            case "BOOLEAN" -> BooleanNode.valueOf(rng.nextBoolean());
            case "TEXT" -> TextNode.valueOf("示例" + rng.nextInt(1000000));
            default -> throw new IllegalArgumentException("未知的生成方式");
        };
    }
    /**
     * 无枚举、显式规则或默认值可用时按字段类型生成基础示例。
     *
     * @param type 目标字段声明类型
     * @return 符合对应值类别的 JSON 节点
     */
    static JsonNode fallback(String type) {
        var rng = ThreadLocalRandom.current();
        return switch (group(type)) {
            case "NUMBER" -> "PROBABILITY".equals(type) ? DoubleNode.valueOf(rng.nextDouble()) : IntNode.valueOf(rng.nextInt(101));
            case "BOOLEAN" -> BooleanNode.valueOf(rng.nextBoolean());
            case "DATE" -> TextNode.valueOf(LocalDate.now().toString());
            case "DATETIME" -> TextNode.valueOf(LocalDateTime.now().withNano(0).toString());
            case "TIMESTAMP" -> LongNode.valueOf(System.currentTimeMillis());
            case "LIST" -> JSON.createArrayNode();
            case "OBJECT" -> JSON.createObjectNode();
            default -> TextNode.valueOf("示例" + rng.nextInt(1000000));
        };
    }
    /**
     * 对目标字段进一步限制概率区间和整数精度，不做隐式数值截断。
     *
     * @param type 目标字段声明类型
     * @param value 待写入的生成值
     * @return 通过细分类型校验的原值
     */
    static JsonNode checked(String type, JsonNode value) {
        if ("PROBABILITY".equals(type) && (!value.isNumber() || value.decimalValue().signum() < 0 || value.decimalValue().compareTo(java.math.BigDecimal.ONE) > 0))
            throw new IllegalArgumentException("概率的生成范围应在 0 到 1 之间");
        if (Set.of("INT","INTEGER","LONG","BYTE","SHORT").contains(type == null ? "" : type) && !value.isIntegralNumber())
            throw new IllegalArgumentException("整数字段需要整数生成规则");
        return value;
    }
}
