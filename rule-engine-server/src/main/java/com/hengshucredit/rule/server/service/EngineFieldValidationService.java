package com.hengshucredit.rule.server.service;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.hengshucredit.rule.model.entity.RuleDefinitionInputField;
import com.hengshucredit.rule.model.entity.RuleExternalApiConfig;
import org.springframework.stereotype.Service;

import jakarta.annotation.Resource;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 统一校验规则字段、分流实验和外数请求中的字段约束，配置检查与执行前检查共用同一套绑定。 */
@Service
public class EngineFieldValidationService {

    @Resource
    private RuleFieldValidationService validationService;

    /**
     * 核对外数接口各层的字段校验配置。调用入口见 {@code RuleExternalApiConfigService.prepareTrial}。
     *
     * @param projectId 业务所属项目的主键
     * @param api 当前接口配置
     */
    public void validateApiConfiguration(Long projectId,
                                         RuleExternalApiConfig api) {
        JSONObject specification = ExternalApiRequestPlan.specification(api);
        if (specification == null) return;
        validateFieldList(projectId, specification.get("requestFields"),
                "$.executionConfig.requestFields");
        validateBranchFields(projectId, specification.get("requestBranches"),
                "$.executionConfig.requestBranches");
        validateStepFields(projectId, specification.get("steps"),
                "$.executionConfig.steps");
    }

    /**
     * 检查已选请求路径上的字段校验规则。调用入口见 {@code ExternalApiConsumerService.resolveCall}。
     *
     * @param projectId 业务所属项目的主键
     * @param plan 本次采用的处理方案
     */
    public void validateApiPlan(Long projectId,
                                ExternalApiRequestPlan plan) {
        if (plan == null) return;
        JSONObject specification = ExternalApiRequestPlan.specification(
                plan.config());
        if (specification == null) return;
        List<RuleDefinitionInputField> fields = new ArrayList<>();
        for (JSONObject field : ExternalApiRequestPlan.fields(specification)) {
            List<Long> ids = ruleIds(field.get("validationRuleIds"));
            if (ids.isEmpty()) continue;
            RuleDefinitionInputField input = new RuleDefinitionInputField();
            String id = field.getString("id");
            input.setFieldName(id);
            input.setFieldLabel(field.getString("path"));
            input.setScriptName(id);
            input.setFieldType("OBJECT");
            input.setStatus(1);
            input.setValidationRuleIds(validationService.validateRuleIds(
                    projectId, JSON.toJSONString(ids)));
            fields.add(input);
        }
        if (fields.isEmpty()) return;
        Object rawValues = plan.params().get("__apiFields");
        Map<String, Object> apiValues = rawValues instanceof Map<?, ?> map
                ? copyMap(map) : Collections.emptyMap();
        Map<String, Object> values = new LinkedHashMap<>();
        for (RuleDefinitionInputField field : fields) {
            String id = field.getFieldName();
            String path = field.getFieldLabel();
            values.put(path, apiValues.get(id));
            field.setFieldName(path);
            field.setScriptName(path);
        }
        validationService.validateInputFields(fields, values);
    }

    /**
     * 核对分流实验的校验规则绑定。
     *
     * @param projectId 业务所属项目的主键
     * @param configuration 当前生效的配置
     * @throws IllegalArgumentException 实验输入字段校验绑定键不能为空
     */
    public void validateExperimentConfiguration(Long projectId,
                                                String configuration) {
        Map<String, Object> bindings = parseBindings(configuration);
        for (Map.Entry<String, Object> entry : bindings.entrySet()) {
            if (entry.getKey() == null || entry.getKey().isBlank()) {
                throw new IllegalArgumentException("实验输入字段校验绑定键不能为空");
            }
            validationService.validateRuleIds(projectId,
                    JSON.toJSONString(ruleIds(entry.getValue())));
        }
    }

    /**
     * 在实验分组执行前检查业务输入。调用入口见 {@code RuleExperimentService.execute}。
     *
     * @param projectId 业务所属项目的主键
     * @param configuration 当前生效的配置
     * @param fields 规则输入字段集合
     * @param params 本次调用的业务参数，键为字段原名
     */
    public void validateExperimentInputs(Long projectId,
                                         String configuration,
                                         List<RuleDefinitionInputField> fields,
                                         Map<String, Object> params) {
        Map<String, Object> bindings = parseBindings(configuration);
        if (bindings.isEmpty() || fields == null || fields.isEmpty()) return;
        List<RuleDefinitionInputField> effective = new ArrayList<>();
        for (RuleDefinitionInputField field : fields) {
            if (field == null) continue;
            RuleDefinitionInputField copy = JSON.parseObject(
                    JSON.toJSONString(field), RuleDefinitionInputField.class);
            LinkedHashSet<Long> ids = new LinkedHashSet<>(
                    ruleIds(field.getValidationRuleIds()));
            Object configured = bindings.get(fieldKey(field));
            if (configured != null) ids.addAll(ruleIds(configured));
            copy.setValidationRuleIds(JSON.toJSONString(ids));
            effective.add(copy);
        }
        validationService.validateInputFields(effective, params);
    }

    /**
     * 整理实验入参关联的校验配置。调用入口见 {@code RuleExperimentService.saveExperiment}。
     *
     * @param projectId 业务所属项目的主键
     * @param configuration 当前生效的配置
     * @return 实验入参关联的校验配置
     * @throws IllegalArgumentException 实验输入字段校验绑定键不能为空
     */
    public String normalizeExperimentConfiguration(Long projectId,
                                                    String configuration) {
        Map<String, Object> bindings = parseBindings(configuration);
        if (bindings.isEmpty()) return "{}";
        Map<String, Object> normalized = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : bindings.entrySet()) {
            if (entry.getKey() == null || entry.getKey().isBlank()) {
                throw new IllegalArgumentException("实验输入字段校验绑定键不能为空");
            }
            String ids = validationService.validateRuleIds(projectId,
                    JSON.toJSONString(ruleIds(entry.getValue())));
            normalized.put(entry.getKey(), JSON.parseArray(ids, Long.class));
        }
        return JSON.toJSONString(normalized);
    }

    /**
     * 根据稳定引用或路径生成字段校验键。调用入口见 {@code validateExperimentInputs}。
     *
     * @param field 规则输入字段契约
     * @return 字段标识
     */
    public static String fieldKey(RuleDefinitionInputField field) {
        if (field != null && field.getVarId() != null
                && field.getRefType() != null
                && !field.getRefType().isBlank()) {
            return field.getRefType().trim().toUpperCase() + ":"
                    + field.getVarId();
        }
        String path = field == null ? null : firstText(field.getScriptName(),
                field.getFieldName());
        return path == null ? "PATH:" : "PATH:" + path;
    }

    /**
     * 检查外数请求分支中的校验关联。供 {@code validateApiConfiguration} 使用。
     *
     * @param projectId 业务所属项目的主键
     * @param raw 尚未转换的原始值
     * @param path 需要定位的路径
     */
    private void validateBranchFields(Long projectId, Object raw,
                                      String path) {
        if (!(raw instanceof Iterable<?> branches)) return;
        int index = 0;
        for (Object branch : branches) {
            JSONObject value = object(branch);
            validateFieldList(projectId, value.get("requestFields"),
                    path + "[" + index + "].requestFields");
            index++;
        }
    }

    /**
     * 检查顺序调用各步骤的输入字段。供 {@code validateApiConfiguration} 使用。
     *
     * @param projectId 业务所属项目的主键
     * @param raw 尚未转换的原始值
     * @param path 需要定位的路径
     */
    private void validateStepFields(Long projectId, Object raw, String path) {
        if (!(raw instanceof Iterable<?> steps)) return;
        int index = 0;
        for (Object step : steps) {
            JSONObject value = object(step);
            validateFieldList(projectId, value.get("requestFields"),
                    path + "[" + index + "].requestFields");
            index++;
        }
    }

    /**
     * 遍历字段清单并核对其绑定的校验规则。供 {@code validateStepFields} 使用。
     *
     * @param projectId 业务所属项目的主键
     * @param raw 尚未转换的原始值
     * @param path 需要定位的路径
     */
    private void validateFieldList(Long projectId, Object raw, String path) {
        if (!(raw instanceof Iterable<?> fields)) return;
        int index = 0;
        for (Object field : fields) {
            JSONObject value = object(field);
            Object ids = value.get("validationRuleIds");
            if (ids != null) {
                try {
                    validationService.validateRuleIds(projectId,
                            JSON.toJSONString(ruleIds(ids)));
                } catch (IllegalArgumentException error) {
                    throw new IllegalArgumentException(error.getMessage()
                            + "（" + path + "[" + index + "]）", error);
                }
            }
            index++;
        }
    }

    /**
     * 解析已保存的字段与校验规则对应关系。供 {@code validateExperimentInputs} 使用。
     *
     * @param configuration 当前生效的配置
     * @return 已保存的字段与校验规则对应关系
     * @throws IllegalArgumentException 实验输入字段校验配置必须是 JSON 对象
     */
    private Map<String, Object> parseBindings(String configuration) {
        if (configuration == null || configuration.isBlank()) {
            return Collections.emptyMap();
        }
        Object parsed = JSON.parse(configuration);
        if (!(parsed instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException("实验输入字段校验配置必须是 JSON 对象");
        }
        return copyMap(map);
    }

    /**
     * 将输入解析为对象结构。供 {@code validateFieldList} 使用。
     *
     * @param value 转换前的原始值
     * @return 引擎字段校验的对象映射
     * @throws IllegalArgumentException 外数请求字段配置必须是 JSON 对象
     */
    private JSONObject object(Object value) {
        if (!(value instanceof Map<?, ?>)) {
            throw new IllegalArgumentException("外数请求字段配置必须是 JSON 对象");
        }
        return JSON.parseObject(JSON.toJSONString(value));
    }

    /**
     * 提取需要查询的校验规则主键。供 {@code validateApiPlan} 使用。
     *
     * @param raw 尚未转换的原始值
     * @return 规则主键集合
     * @throws IllegalArgumentException 字段校验规则 ID 必须是 JSON 数组
     */
    private List<Long> ruleIds(Object raw) {
        if (raw == null) return List.of();
        try {
            List<Long> parsed = raw instanceof String text
                    ? JSON.parseArray(text, Long.class)
                    : JSON.parseArray(JSON.toJSONString(raw), Long.class);
            return parsed == null ? List.of() : parsed;
        } catch (RuntimeException error) {
            throw new IllegalArgumentException("字段校验规则 ID 必须是 JSON 数组", error);
        }
    }

    /**
     * 复制键值数据，供本次调用独立修改。供 {@code parseBindings} 使用。
     *
     * @param source 供读取或转换的源数据
     * @return 配置字段的独立副本
     */
    private Map<String, Object> copyMap(Map<?, ?> source) {
        Map<String, Object> copy = new LinkedHashMap<>();
        source.forEach((key, value) -> copy.put(String.valueOf(key), value));
        return copy;
    }

    /**
     * 按调用方传入的顺序选择首个有效文本。
     *
     * @param values 同一上下文中的值集合
     * @return 按顺序找到的首个有效文本
     */
    private static String firstText(String... values) {
        for (String value : values) {
            if (value != null && !value.trim().isEmpty()) return value.trim();
        }
        return null;
    }
}
