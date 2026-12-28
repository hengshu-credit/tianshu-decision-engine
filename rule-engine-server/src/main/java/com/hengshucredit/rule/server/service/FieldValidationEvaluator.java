package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.core.engine.InputFieldValidator;
import com.hengshucredit.rule.model.entity.RuleDefinitionInputField;
import com.hengshucredit.rule.model.entity.RuleFieldValidation;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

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
            var selected = parseIds(field.getValidationRuleIds()).stream().map(validationMap::get).toList();
            InputFieldValidator.validate(field, selected, params,
                    (path, validation, message) -> violations.add(new FieldValidationViolation(
                            path, validation.getId(), validation.getValidationCode(), validation.getValidationName(), message)));
        }
        return violations;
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
            List<Long> ids = ValidationBindings.ids(json);
            return ids == null ? Collections.<Long>emptyList() : ids;
        } catch (RuntimeException ignored) {
            return Collections.emptyList();
        }
    }
}
