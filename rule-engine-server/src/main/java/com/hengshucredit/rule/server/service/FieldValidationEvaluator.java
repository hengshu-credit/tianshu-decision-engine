package com.hengshucredit.rule.server.service;

import com.alibaba.fastjson.JSON;
import com.hengshucredit.rule.model.entity.RuleDefinitionInputField;
import com.hengshucredit.rule.model.entity.RuleFieldValidation;
import org.springframework.stereotype.Component;

import java.lang.reflect.Array;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/** 对单个输入执行配置的校验条件，供字段校验服务汇总结果。 */
@Component
public class FieldValidationEvaluator {

    /**
     * 使用绑定的校验规则检查输入值。调用入口见 {@code RuleFieldValidationService.validateInputFields}。
     *
     * @param fields 规则输入字段集合
     * @param validations 校验
     * @param params 本次调用的业务参数，键为字段原名
     * @return 当前违规项
     */
    public List<FieldValidationViolation> validate(List<RuleDefinitionInputField> fields,
                                                    List<RuleFieldValidation> validations,
                                                    Map<String, Object> params) {
        Map<Long, RuleFieldValidation> validationMap = new HashMap<>();
        for (RuleFieldValidation validation : validations == null
                ? Collections.<RuleFieldValidation>emptyList() : validations) {
            if (validation != null && validation.getId() != null
                    && !Integer.valueOf(0).equals(validation.getStatus())) {
                validationMap.put(validation.getId(), validation);
            }
        }
        List<FieldValidationViolation> violations = new ArrayList<>();
        for (RuleDefinitionInputField field : fields == null
                ? Collections.<RuleDefinitionInputField>emptyList() : fields) {
            if (field == null || Integer.valueOf(0).equals(field.getStatus())) continue;
            String path = firstText(field.getScriptName(), field.getFieldName());
            if (path == null) continue;
            PathValue pathValue = readPath(params, path);
            for (Long validationId : parseIds(field.getValidationRuleIds())) {
                RuleFieldValidation validation = validationMap.get(validationId);
                if (validation == null || passes(validation, pathValue)) continue;
                violations.add(new FieldValidationViolation(path, validation.getId(),
                        validation.getValidationCode(), validation.getValidationName(),
                        firstText(validation.getErrorMessage(), field.getFieldLabel() + "校验失败", path + "校验失败")));
            }
        }
        return violations;
    }

    /**
     * 判断输入是否满足当前校验条件。供 {@code validate} 使用。
     *
     * @param validation 校验
     * @param pathValue 路径值
     * @return 输入是否满足当前校验条件
     */
    private boolean passes(RuleFieldValidation validation, PathValue pathValue) {
        String type = text(validation.getValidationType()).toUpperCase(Locale.ROOT);
        boolean missing = !pathValue.present || isBlank(pathValue.value);
        if ("REQUIRED".equals(type)) return !missing;
        if (missing) return true;
        Object value = pathValue.value;
        String expected = validation.getValidationValue();
        try {
            switch (type) {
                case "REGEX":
                    return Pattern.compile(expected).matcher(String.valueOf(value)).matches();
                case "MIN_VALUE":
                    return decimal(value).compareTo(decimal(expected)) >= 0;
                case "MAX_VALUE":
                    return decimal(value).compareTo(decimal(expected)) <= 0;
                case "MIN_LENGTH":
                    return length(value) >= Integer.parseInt(text(expected));
                case "MAX_LENGTH":
                    return length(value) <= Integer.parseInt(text(expected));
                case "IN":
                    return setValues(expected).contains(String.valueOf(value));
                case "NOT_IN":
                    return !setValues(expected).contains(String.valueOf(value));
                default:
                    return false;
            }
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    /**
     * 解析字段绑定的校验规则主键。供 {@code validate} 使用。
     *
     * @param json JSON原文
     * @return 字段绑定的校验规则主键列表
     */
    private List<Long> parseIds(String json) {
        if (json == null || json.trim().isEmpty()) return Collections.emptyList();
        try {
            List<Long> ids = JSON.parseArray(json, Long.class);
            return ids == null ? Collections.<Long>emptyList() : ids;
        } catch (RuntimeException ignored) {
            return Collections.emptyList();
        }
    }

    /**
     * 解析枚举验证允许的取值集合。供 {@code passes} 使用。
     *
     * @param value 待写入的字段值
     * @return 允许的取值集合
     */
    private List<String> setValues(String value) {
        if (value == null || value.trim().isEmpty()) return Collections.emptyList();
        String trimmed = value.trim();
        if (trimmed.startsWith("[")) {
            List<Object> parsed = JSON.parseArray(trimmed, Object.class);
            List<String> result = new ArrayList<>();
            for (Object item : parsed) result.add(String.valueOf(item));
            return result;
        }
        List<String> result = new ArrayList<>();
        for (String item : trimmed.split(",")) result.add(item.trim());
        return result;
    }

    /**
     * 将输入转换为十进制数。供 {@code passes} 使用。
     *
     * @param value 转换前的原始值
     * @return 小数
     */
    private BigDecimal decimal(Object value) {
        return value instanceof BigDecimal ? (BigDecimal) value
                : new BigDecimal(String.valueOf(value).trim());
    }

    /**
     * 计算当前值参与长度校验的大小。供 {@code passes} 使用。
     *
     * @param value 待处理的原值
     * @return 当前值参与长度校验的大小
     */
    private int length(Object value) {
        if (value instanceof CharSequence) return ((CharSequence) value).length();
        if (value instanceof Collection) return ((Collection<?>) value).size();
        if (value instanceof Map) return ((Map<?, ?>) value).size();
        if (value != null && value.getClass().isArray()) return Array.getLength(value);
        return String.valueOf(value).length();
    }

    /**
     * 判断当前字段是否为未填写的值。
     *
     * @param value 待检查的文本，可为 null
     * @return 输入是否为空或只包含空白字符
     */
    private boolean isBlank(Object value) {
        if (value == null) return true;
        if (value instanceof CharSequence) return value.toString().trim().isEmpty();
        if (value instanceof Collection) return ((Collection<?>) value).isEmpty();
        if (value instanceof Map) return ((Map<?, ?>) value).isEmpty();
        return value.getClass().isArray() && Array.getLength(value) == 0;
    }

    /**
     * 按路径从对象、数组或字段映射中读取目标值。供 {@code validate} 使用。
     *
     * @param params 本次调用的业务参数，键为字段原名
     * @param path 需要定位的路径
     * @return 路径取值
     */
    private PathValue readPath(Map<String, Object> params, String path) {
        Map<String, Object> source = params == null ? Collections.<String, Object>emptyMap() : params;
        if (source.containsKey(path)) return new PathValue(true, source.get(path));
        Object current = source;
        for (String part : path.split("\\.")) {
            if (!(current instanceof Map) || !((Map<?, ?>) current).containsKey(part)) {
                return new PathValue(false, null);
            }
            current = ((Map<?, ?>) current).get(part);
        }
        return new PathValue(true, current);
    }

    /**
     * 按调用方传入的顺序选择首个有效文本。
     *
     * @param values 同一上下文中的值集合
     * @return 按顺序找到的首个有效文本
     */
    private String firstText(String... values) {
        for (String value : values) {
            if (value != null && !value.trim().isEmpty()) return value.trim();
        }
        return null;
    }

    /**
     * 取得输入的文本表示。供 {@code passes} 使用。
     *
     * @param value 待检查或整理的文本，可为空
     * @return 输入的文本表示
     */
    private String text(String value) {
        return value == null ? "" : value.trim();
    }

    /** 同时表示字段是否存在及其值，区分路径缺失与显式空值。 */
    private static class PathValue {
        private final boolean present;
        private final Object value;

        /**
         * 构造路径值，供字段校验求值器使用。
         *
         * @param present 是否存在
         * @param value 待处理的原值
         */
        private PathValue(boolean present, Object value) {
            this.present = present;
            this.value = value;
        }
    }
}
