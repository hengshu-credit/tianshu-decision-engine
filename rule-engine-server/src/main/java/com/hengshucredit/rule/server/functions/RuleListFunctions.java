package com.hengshucredit.rule.server.functions;

import com.alibaba.fastjson.JSON;
import com.hengshucredit.rule.server.service.ListMatchMatrix;
import org.springframework.stereotype.Service;

import java.lang.reflect.Array;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;

/** 仅在服务端注册的名单查询函数。 */
@Service("ruleListFunctions")
public class RuleListFunctions {

    private final ListMatchMatrix listMatchMatrix;

    /**
     * 将脚本名单判断委托给统一的字段与名单组合匹配器。
     *
     * @param listMatchMatrix 名单匹配矩阵服务
     */
    public RuleListFunctions(ListMatchMatrix listMatchMatrix) {
        this.listMatchMatrix = listMatchMatrix;
    }

    /**
     * 按任一字段命中任一名单的模式检查单值。
     *
     * @param value 待匹配内容
     * @param listIds 名单库主键序列
     * @return 存在命中时为 true
     */
    @com.hengshucredit.rule.core.function.ScriptCallable
    public boolean isInLists(Object value, Object listIds) {
        return listMatch(Collections.singletonList(value), listIds,
                ListMatchMatrix.ANY_FIELD_ANY_LIST, "IN_LIST", Collections.emptyList());
    }

    /**
     * 将单值名单检查转换为数值，供脚本继续计算。
     *
     * @param value 待匹配内容
     * @param listIds 名单库主键序列
     * @return 命中返回 1，未命中返回 0
     */
    @com.hengshucredit.rule.core.function.ScriptCallable
    public int isInListsNumber(Object value, Object listIds) {
        return isInLists(value, listIds) ? 1 : 0;
    }

    /**
     * 将脚本实参转换为列表并按配置执行多字段、多名单判断。
     *
     * @param values 待查字段值序列
     * @param listIds 名单库主键序列
     * @param combinationMode 字段与名单间的组合方式
     * @param matchMode 命中或反向匹配策略
     * @param itemTypes 按字段顺序提供的名单内容类型
     * @return 应用组合及匹配规则后的布尔结论
     */
    @com.hengshucredit.rule.core.function.ScriptCallable
    public boolean listMatch(Object values, Object listIds, String combinationMode,
                             String matchMode, Object itemTypes) {
        return listMatchMatrix.match(toLongList(listIds), toObjectList(values), combinationMode,
                matchMode, toStringList(itemTypes), null);
    }

    /**
     * 将组合名单判断转为数字供评分等运算使用。
     *
     * @param values 待查字段值序列
     * @param listIds 名单库主键序列
     * @param combinationMode 字段与名单间的组合方式
     * @param matchMode 命中或反向匹配策略
     * @param itemTypes 名单内容类型列表
     * @return 满足条件返回 1，否则返回 0
     */
    @com.hengshucredit.rule.core.function.ScriptCallable
    public int listMatchNumber(Object values, Object listIds, String combinationMode,
                               String matchMode, Object itemTypes) {
        return listMatch(values, listIds, combinationMode, matchMode, itemTypes) ? 1 : 0;
    }

    /**
     * 读取名单主键并跳过空白项，非法数字文本触发参数异常。
     *
     * @param source 原始名单 ID 参数
     * @return 长整型主键列表
     */
    private static List<Long> toLongList(Object source) {
        List<Long> result = new ArrayList<>();
        for (Object value : toObjectList(source)) {
            if (value == null || String.valueOf(value).trim().isEmpty()) continue;
            try {
                result.add(value instanceof Number
                        ? ((Number) value).longValue()
                        : Long.valueOf(String.valueOf(value).trim()));
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("名单ID必须是整数: " + value, e);
            }
        }
        return result;
    }

    /**
     * 整理名单内容类型，跳过空项并去除首尾空白。
     *
     * @param source 脚本传入的内容类型
     * @return 按原有顺序保留的类型列表
     */
    private static List<String> toStringList(Object source) {
        List<String> result = new ArrayList<>();
        for (Object value : toObjectList(source)) {
            if (value != null && !String.valueOf(value).trim().isEmpty()) {
                result.add(String.valueOf(value).trim());
            }
        }
        return result;
    }

    /**
     * 统一处理集合、数组、JSON 数组文本和单个值。
     *
     * @param source 脚本提供的实参
     * @return 独立列表，空引用对应空列表
     */
    private static List<Object> toObjectList(Object source) {
        Object value = parseJsonArray(source);
        List<Object> result = new ArrayList<>();
        if (value == null) return result;
        if (value instanceof Collection) {
            result.addAll((Collection<?>) value);
        } else if (value.getClass().isArray()) {
            for (int i = 0; i < Array.getLength(value); i++) result.add(Array.get(value, i));
        } else {
            result.add(value);
        }
        return result;
    }

    /**
     * 仅将两端为方括号的文本按 JSON 数组解析，其他输入保持原值。
     *
     * @param source 待识别的名单函数参数
     * @return 解析后的数组或原值
     */
    private static Object parseJsonArray(Object source) {
        if (!(source instanceof String)) return source;
        String text = ((String) source).trim();
        if (!text.startsWith("[") || !text.endsWith("]")) return source;
        try {
            return JSON.parseArray(text);
        } catch (Exception e) {
            throw new IllegalArgumentException("数组参数不是有效JSON: " + source, e);
        }
    }
}
