package com.hengshucredit.rule.core.function;

import com.hengshucredit.rule.core.engine.RuntimeContextBridge;

import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;

/** QLExpress 请求级运行时上下文函数。 */
public class RuntimeContextBuiltinFunctions {

    /**
     * 将脚本赋值同步给请求监听器与活动上下文。
     *
     * @param path 点分目标路径
     * @param value 需要写入的值
     * @return 原写入值，供后续表达式使用
     */
    public Object setRuntimeValue(String path, Object value) {
        return RuntimeContextBridge.setValue(path, value);
    }

    /**
     * 为内置脚本函数读取当前调用层的规则信息。
     *
     * @return 当前规则元数据，未设置时为空映射
     */
    public Map<String, Object> currentRule() {
        return RuntimeContextBridge.currentRule();
    }

    /**
     * 提取当前规则显示名称，缺失时使用规则编码。
     *
     * @return 名称或编码，两者均无时为空串
     */
    public String currentRuleName() {
        Map<String, Object> rule = currentRule();
        Object name = rule.get("name");
        if (name == null || String.valueOf(name).trim().isEmpty()) {
            name = rule.get("code");
        }
        return name == null ? "" : String.valueOf(name);
    }

    /**
     * 获取当前规则帧已命中的条件描述。
     *
     * @return 保持记录顺序的条件列表
     */
    public List<String> currentMatchedConditions() {
        return RuntimeContextBridge.currentMatchedConditions();
    }

    /**
     * 按资源身份读取来源状态并忽略大小写比较。
     *
     * @param refType 资源类型
     * @param refId 资源主键文本
     * @param dimension 状态维度
     * @param expected 预期状态
     * @return 实际值匹配时为 true
     */
    public boolean sourceStatus(String refType, String refId, String dimension, String expected) {
        return RuntimeContextBridge.sourceStatusMatches(refType, refId, dimension, expected);
    }

    /**
     * 直接读取指定维度的来源状态。
     *
     * @param refType 资源类型
     * @param refId 资源主键文本
     * @param dimension 状态维度
     * @return 原始维度值，未记录时为 null
     */
    public Object sourceStatusValue(String refType, String refId, String dimension) {
        return RuntimeContextBridge.currentContext().sourceStatusValue(refType, refId, dimension);
    }

    /**
     * 解析外数接口主键后调用当前请求绑定的读取器。
     *
     * @param apiId 数字或数字文本形式的接口 ID
     * @param path 响应字段路径
     * @return 指定路径的值，ID 缺失时为 null
     * @throws IllegalArgumentException 无法取得正数接口 ID
     */
    public Object externalApiValue(Object apiId, String path) {
        if (apiId == null) return null;
        final long id;
        try {
            id = apiId instanceof Number number
                    ? number.longValue() : Long.parseLong(String.valueOf(apiId));
        } catch (NumberFormatException error) {
            throw new IllegalArgumentException("外数 API ID 必须是正整数", error);
        }
        if (id <= 0) throw new IllegalArgumentException("外数 API ID 必须是正整数");
        return RuntimeContextBridge.externalApiValue(id, path);
    }

    /**
     * 将名单动作交给当前服务端执行上下文处理。
     *
     * @param config 动作配置 JSON
     * @param values 与配置中各项类型对应的取值
     * @return 名单写入器的处理结果
     */
    public Object writeRuleList(String config, Object values) {
        return RuntimeContextBridge.currentContext().writeRuleList(config, values);
    }

    /**
     * 在规则集单项求值后记录追踪事件，保留原始判断结果。
     *
     * @param ruleCode 规则项编码
     * @param ruleName 规则项名称
     * @param hit 实际判断结果
     * @return 原命中值
     */
    public Object recordRuleSetItem(String ruleCode, String ruleName, Object hit) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("type", "RULE_SET_ITEM");
        event.put("ruleCode", ruleCode);
        event.put("ruleName", ruleName);
        event.put("evaluated", true);
        event.put("hit", booleanValue(hit));
        RuntimeContextBridge.addTraceEvent(event);
        return hit;
    }

    /**
     * 在规则集完成时记录是否存在命中项。
     *
     * @param hit 整个规则集的命中结果
     * @return 原命中值
     */
    public Object recordRuleSetSummary(Object hit) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("type", "RULE_SET_SUMMARY");
        event.put("evaluated", true);
        event.put("hit", booleanValue(hit));
        RuntimeContextBridge.addTraceEvent(event);
        return hit;
    }

    /**
     * 将规则集追踪事件的命中标记统一成布尔值。
     *
     * @param value 脚本求值得到的命中标记
     * @return 布尔真或忽略大小写等于 true 的文本表示返回 true
     */
    private boolean booleanValue(Object value) {
        return value instanceof Boolean ? (Boolean) value
                : value != null && "true".equalsIgnoreCase(String.valueOf(value));
    }
}
