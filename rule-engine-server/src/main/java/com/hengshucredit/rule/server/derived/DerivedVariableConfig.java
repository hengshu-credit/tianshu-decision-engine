package com.hengshucredit.rule.server.derived;

import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** 衍生配置中只有 currentInputs 属于本次请求，历史侧引用不能成为对外入参。 */
public final class DerivedVariableConfig {
    public static final Set<String> NUMERIC_AGGREGATES = Set.of(
            "SUM", "AVG", "STDDEV", "VARIANCE", "SAMPLE_STDDEV", "SAMPLE_VARIANCE");
    public static final Set<String> AGGREGATES = Set.of(
            "COUNT", "DISTINCT_COUNT", "SUM", "MAX", "MIN", "AVG", "STDDEV", "VARIANCE",
            "SAMPLE_STDDEV", "SAMPLE_VARIANCE", "STRING_LENGTH", "CUSTOM");

    /** 仅通过静态方法解析与检查结构化衍生配置。 */
    private DerivedVariableConfig() { }

    /**
     * 收集表达式、首层关联、筛选及地理条件使用的当前输入。包含本次进件时补入统计所需字段。
     *
     * @param config 衍生表达式或历史统计的配置对象
     * @return 本次请求应能求值的操作数列表
     */
    public static List<JSONObject> currentInputs(JSONObject config) {
        List<JSONObject> inputs = new ArrayList<>();
        if ("EXPRESSION".equals(config.getString("mode"))) {
            add(inputs, config.getJSONObject("expression"));
        } else if ("HISTORY".equals(config.getString("mode"))) {
            add(inputs, windowField(config));
            List<JSONObject> steps = objects(config, "steps");
            if (!steps.isEmpty()) inputs.addAll(objects(steps.get(0), "inputs"));
            collectFilterInputs(config, inputs);
            for (JSONObject step : steps) collectFilterInputs(step, inputs);
            JSONObject geo = config.getJSONObject("geo");
            if (geo != null) {
                for (String key : List.of("longitude", "latitude", "radiusMeters")) add(inputs, geo.getJSONObject(key));
            }
            if (config.getBooleanValue("includeCurrent")) {
                for (JSONObject field : historicalFields(config)) if (!inputs.contains(field)) inputs.add(field);
            }
        }
        return inputs;
    }

    /**
     * 汇总时间、聚合值、主体、各层关联和地理条件涉及的历史字段。
     *
     * @param config 衍生表达式或历史统计的配置对象
     * @return 需要从历史快照读取的引用列表
     */
    public static List<JSONObject> historicalFields(JSONObject config) {
        List<JSONObject> fields = new ArrayList<>();
        if (!"HISTORY".equals(config.getString("mode"))) return fields;
        add(fields, windowField(config));
        add(fields, config.getJSONObject("valueField"));
        fields.addAll(objects(config, "subjectFields"));
        for (JSONObject filter : objects(config, "filters")) add(fields, filter.getJSONObject("field"));
        List<JSONObject> steps = objects(config, "steps");
        for (int index = 0; index < steps.size(); index++) {
            JSONObject step = steps.get(index);
            fields.addAll(objects(step, "fields"));
            if (index > 0) fields.addAll(objects(step, "fromFields"));
            for (JSONObject filter : objects(step, "filters")) add(fields, filter.getJSONObject("field"));
        }
        JSONObject geo = config.getJSONObject("geo");
        if (geo != null) {
            add(fields, geo.getJSONObject("longitudeField"));
            add(fields, geo.getJSONObject("latitudeField"));
        }
        return fields;
    }

    /**
     * 校验指定规则范围中每个主键为正数，并按数值去重排序。
     *
     * @param config 衍生表达式或历史统计的配置对象
     * @return 可稳定用于查询和缓存键的规则主键列表
     */
    static List<Long> selectedRuleIds(JSONObject config) {
        Object raw = config.get("ruleIds");
        require(raw instanceof List<?> ids && !ids.isEmpty(), "请至少选择一条统计规则");
        var ids = new java.util.TreeSet<Long>();
        for (Object entry : (List<?>) raw) {
            try {
                long id = Long.parseLong(String.valueOf(entry));
                require(id > 0, "统计规则 ID 必须为正整数");
                ids.add(id);
            } catch (NumberFormatException invalid) {
                throw new IllegalArgumentException("统计规则 ID 必须为正整数", invalid);
            }
        }
        return List.copyOf(ids);
    }

    /**
     * 按衍生模式检查统计范围、时间窗、聚合方式和最多八层关联，并递归校验本次输入。
     *
     * @param config 衍生表达式或历史统计的配置对象
     */
    public static void validate(JSONObject config) {
        require(config != null, "请配置衍生逻辑");
        if ("EXPRESSION".equals(config.getString("mode"))) {
            require(config.getJSONObject("expression") != null, "请配置衍生表达式");
        } else {
            require("HISTORY".equals(config.getString("mode")), "衍生方式必须是表达式或历史进件统计");
            require(config.getString("scope") != null && Set.of("RULE", "SELECTED_RULES", "PROJECT", "GLOBAL").contains(config.getString("scope")), "请选择历史统计范围");
            if ("SELECTED_RULES".equals(config.getString("scope"))) selectedRuleIds(config);
            String unit = config.getString("windowUnit");
            require(unit != null && Set.of("MINUTE", "HOUR", "DAY", "CALENDAR_DAY", "ALL").contains(unit), "时间窗口单位无效");
            if (!"ALL".equals(unit)) validateWindow(config);
            require(config.getString("aggregate") != null && AGGREGATES.contains(config.getString("aggregate")), "请选择支持的统计方法");
            String mode = config.getString("recordMode");
            require(mode == null || Set.of("ALL", "LATEST_PER_SUBJECT").contains(mode), "进件取值方式无效");
            List<JSONObject> subjects = objects(config, "subjectFields");
            if ("DISTINCT_COUNT".equals(config.getString("aggregate")) || "LATEST_PER_SUBJECT".equals(mode)) {
                require(!subjects.isEmpty(), "请选择单字段或联合主体 key");
            }
            subjects.forEach(DerivedVariableConfig::fieldKey);
            if (!Set.of("COUNT", "DISTINCT_COUNT").contains(config.getString("aggregate"))) {
                fieldKey(config.getJSONObject("valueField"));
            }
            if ("CUSTOM".equals(config.getString("aggregate"))) {
                require(config.getLong("functionId") != null && config.getLong("functionId") > 0, "请选择自定义聚合函数");
            }
            List<JSONObject> steps = objects(config, "steps");
            require(steps.size() <= 8, "关联步骤不能超过 8 层");
            for (int i = 0; i < steps.size(); i++) {
                JSONObject step = steps.get(i);
                List<JSONObject> fields = objects(step, "fields");
                List<JSONObject> sources = objects(step, i == 0 ? "inputs" : "fromFields");
                require(!fields.isEmpty() && fields.size() == sources.size(), "每层关联的来源与历史匹配字段数量必须一致");
                fields.forEach(DerivedVariableConfig::fieldKey);
                if (i > 0) sources.forEach(DerivedVariableConfig::fieldKey);
                validateFilters(step);
            }
            validateFilters(config);
            JSONObject geo = config.getJSONObject("geo");
            if (geo != null) {
                fieldKey(geo.getJSONObject("longitudeField"));
                fieldKey(geo.getJSONObject("latitudeField"));
                for (String key : List.of("longitude", "latitude", "radiusMeters")) {
                    require(geo.getJSONObject(key) != null, "请完整配置地理范围的中心点和半径");
                }
            }
        }
        for (JSONObject input : currentInputs(config)) validateOperand(input);
    }

    /**
     * 判断是否以业务字段为统计时钟，全量窗口不需要时间字段。
     *
     * @param config 衍生表达式或历史统计的配置对象
     * @return 所选时间字段，按进件时间统计时为空
     */
    static JSONObject windowField(JSONObject config) {
        return !"ALL".equals(config.getString("windowUnit")) && "FIELD".equals(config.getString("timeSource"))
                ? config.getJSONObject("timeField") : null;
    }

    /**
     * 校验窗口长度是 1 至 36500 的整数，使用业务时钟时检查时间引用及空值策略。
     *
     * @param config 衍生表达式或历史统计的配置对象
     */
    private static void validateWindow(JSONObject config) {
        Long window = config.getLong("window");
        require(window != null && window > 0 && window <= 36500, "时间窗口必须是 1 至 36500 的整数");
        require(new java.math.BigDecimal(String.valueOf(config.get("window"))).compareTo(java.math.BigDecimal.valueOf(window)) == 0,
                "时间窗口必须是整数，不能截断小数");
        String source = config.getString("timeSource");
        require(source == null || Set.of("ENTRY", "FIELD").contains(source), "时间依据无效");
        if ("FIELD".equals(source)) {
            fieldKey(windowField(config));
            String policy = config.getString("nullTimePolicy");
            require(policy == null || Set.of("EXCLUDE", "INCLUDE", "ENTRY").contains(policy), "空时间处理方式无效");
        }
    }

    /**
     * 校验全局或单步筛选中的历史字段、比较符及所需比较值。
     *
     * @param config 衍生表达式或历史统计的配置对象
     */
    private static void validateFilters(JSONObject config) {
        for (JSONObject filter : objects(config, "filters")) {
            fieldKey(filter.getJSONObject("field"));
            require(filter.getString("operator") != null && Set.of("EQ", "NE", "GT", "GE", "LT", "LE", "IS_NULL", "NOT_NULL").contains(filter.getString("operator")), "历史筛选操作符无效");
            if (!Set.of("IS_NULL", "NOT_NULL").contains(filter.getString("operator"))) {
                require(filter.getJSONObject("value") != null, "请配置历史筛选比较值");
            }
        }
    }

    /**
     * 递归检查字段、函数参数、运算项和访问路径的结构，仅接受约定的操作数节点。
     *
     * @param operand 待检查的结构化操作数
     */
    private static void validateOperand(JSONObject operand) {
        require(operand != null, "表达式参数不能为空");
        String kind = operand.getString("kind");
        require(kind != null && Set.of("REFERENCE", "LITERAL", "FUNCTION", "OPERATION", "ACCESS", "CAST", "ARRAY").contains(kind),
                "衍生表达式必须通过字段 ID 引用，不支持自由路径或脚本");
        switch (kind) {
            case "REFERENCE" -> fieldKey(operand);
            case "FUNCTION" -> {
                require(operand.getString("functionCode") != null && !operand.getString("functionCode").isBlank(),
                        "方法编码不能为空");
                Object args = operand.get("args");
                require(args == null || args instanceof JSONArray, "方法参数必须是数组");
                if (args instanceof JSONArray array) {
                    for (Object item : array) validateOperand(arrayItem(item));
                }
            }
            case "OPERATION" -> {
                JSONArray terms = operand.getJSONArray("terms");
                require(terms != null && terms.size() >= 2, "运算表达式至少需要 2 个运算项");
                for (int index = 0; index < terms.size(); index++) {
                    JSONObject term = terms.getJSONObject(index);
                    require(term != null, "第 " + (index + 1) + " 个运算项不能为空");
                    if (index == 0) {
                        require(term.getString("operator") == null || term.getString("operator").isBlank(),
                                "第 1 个运算项不能设置前置运算符");
                    } else {
                        require(Set.of("+", "-", "*", "/", "%", "==", "!=", ">", ">=", "<", "<=", "&&", "||")
                                        .contains(term.getString("operator")),
                                "第 " + (index + 1) + " 个运算项缺少有效运算符");
                    }
                    validateOperand(term.getJSONObject("operand"));
                }
            }
            case "ACCESS" -> {
                require(Set.of("KEY", "INDEX").contains(operand.getString("accessType")), "访问方式无效");
                validateOperand(operand.getJSONObject("target"));
                validateOperand(operand.getJSONObject("accessor"));
            }
            case "CAST" -> {
                require(operand.getString("targetType") != null && !operand.getString("targetType").isBlank(),
                        "转换目标类型不能为空");
                validateOperand(operand.getJSONObject("operand"));
            }
            case "ARRAY" -> {
                JSONArray items = operand.getJSONArray("items");
                require(items != null, "数组项必须是数组");
                for (Object item : items) validateOperand(arrayItem(item));
            }
            case "LITERAL" -> {
                // 字面量允许省略 valueType，执行器会按字符串兼容处理。
            }
            default -> throw new IllegalArgumentException("不支持的表达式节点类型: " + kind);
        }
    }

    /**
     * 遍历数组表达式或函数参数时要求每项为对象。
     *
     * @param item 待核对的数组元素
     * @return 非空操作数对象
     */
    private static JSONObject arrayItem(Object item) {
        require(item instanceof JSONObject, "表达式数组项不能为空");
        return (JSONObject) item;
    }

    /**
     * 核验字段类型和正整数主键，生成跨进件使用的稳定引用标识。
     *
     * @param field 由资源类型和主键确定的字段引用
     * @return 以冒号分隔的资源类型和主键
     */
    public static String fieldKey(JSONObject field) {
        require(field != null && "REFERENCE".equals(field.getString("kind")), "请选择按 ID 关联的字段");
        String type = field.getString("refType");
        Long id = field.getLong("refId");
        require(type != null && Set.of("VARIABLE", "CONSTANT", "DATA_OBJECT", "MODEL_OUTPUT").contains(type)
                && id != null && id > 0, "字段引用类型或 ID 无效");
        return type + ":" + id;
    }

    /**
     * 读取指定配置数组并逐项检查空元素。
     *
     * @param config 衍生表达式或历史统计的配置对象
     * @param key 需要读取的数组属性
     * @return 按声明顺序排列的对象列表，未配置时为空列表
     */
    public static List<JSONObject> objects(JSONObject config, String key) {
        JSONArray array = config.getJSONArray(key);
        List<JSONObject> result = new ArrayList<>();
        if (array != null) {
            for (int i = 0; i < array.size(); i++) {
                JSONObject item = array.getJSONObject(i);
                require(item != null, "配置项 " + key + " 不能为空");
                result.add(item);
            }
        }
        return result;
    }

    /**
     * 将历史筛选条件右侧的比较值加入当前输入集合。
     *
     * @param config 衍生表达式或历史统计的配置对象
     * @param inputs 用于累积本次请求操作数的列表
     */
    private static void collectFilterInputs(JSONObject config, List<JSONObject> inputs) {
        for (JSONObject filter : objects(config, "filters")) add(inputs, filter.getJSONObject("value"));
    }

    /**
     * 为可选条件收集操作数，仅追加已提供的节点。
     *
     * @param inputs 用于累积本次请求操作数的列表
     * @param operand 待检查的结构化操作数
     */
    private static void add(List<JSONObject> inputs, JSONObject operand) {
        if (operand != null) inputs.add(operand);
    }

    /**
     * 校验条件不成立时抛出带业务原因的参数异常。
     *
     * @param condition 必须成立的校验结果
     * @param message 失败时显示的配置问题
     */
    public static void require(boolean condition, String message) {
        if (!condition) throw new IllegalArgumentException(message);
    }
}
