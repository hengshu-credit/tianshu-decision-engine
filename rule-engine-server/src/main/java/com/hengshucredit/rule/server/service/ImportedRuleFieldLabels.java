package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.server.artifact.CanonicalJson;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 按资源引用保存审批时的字段标签，在导入后展示原有业务名称。 */
public final class ImportedRuleFieldLabels {
    /** 仅提供静态操作，禁止外部实例化。 */
    private ImportedRuleFieldLabels() {}

    /**
     * 保存导入规则自带的字段显示信息，供后续按主键回填。调用入口见 {@code RuleDraftService.compareImport}。
     *
     * @param configuration 当前生效的配置
     * @return 导入规则自带的字段显示信息
     */
    public static String capture(Map<String, Object> configuration) {
        var hints = new LinkedHashMap<String, Object>();
        var validations = new LinkedHashMap<String,Object>();
        for (String group : List.of("inputFieldsJson", "outputFieldsJson")) {
            Object fields = configuration.get(group);
            if (!(fields instanceof List<?> rows)) continue;
            var labels = new LinkedHashMap<String, String>();
            for (Object raw : rows) {
                if (!(raw instanceof Map<?, ?> row)) continue;
                String key = key(row.get("refType"), row.get("varId"), row.get("fieldName"));
                if (key == null) continue;
                if (row.get("fieldLabel") instanceof String text) labels.put(key, text);
                if ("inputFieldsJson".equals(group) && row.get("varId")!=null && row.get("refType")!=null
                        && ("1".equals(String.valueOf(row.get("validationOverride"))) || row.get("validationRuleIds")!=null)) {
                    var rules = ValidationBindings.read(row.get("validationRuleIds"));
                    validations.put(key,Map.of("override","1".equals(String.valueOf(row.get("validationOverride"))),"rules",rules));
                }
            }
            if (!labels.isEmpty()) hints.put(group, labels);
        }
        if (!validations.isEmpty()) hints.put("validations",validations);
        return hints.isEmpty() ? null : CanonicalJson.write(hints);
    }

    /**
     * 按稳定主键将历史字段标签应用到解析结果。调用入口见 {@code RuleTestTargetResolver.draftTarget}。
     *
     * @param data 业务数据
     * @param fields 本次操作涉及的字段集合
     * @return 已解析字段
     */
    public static RuleFieldAnalyzer.ResolvedFields apply(
            String data, RuleFieldAnalyzer.ResolvedFields fields) {
        if (data == null || data.isBlank()) return fields;
        var hints = CanonicalJson.readMap(data);
        if (hints.get("inputFieldsJson") instanceof Map<?, ?> labels)
            for (var field : fields.getInputFields()) {
                String key = key(field.getRefType(), field.getVarId(), field.getFieldName());
                if (labels.get(key) instanceof String text) field.setFieldLabel(text);
            }
        if (hints.get("validations") instanceof Map<?,?> validations) {
            for (var field : fields.getInputFields()) {
                String key = key(field.getRefType(),field.getVarId(),field.getFieldName());
                if (validations.get(key) instanceof Map<?,?> value) {
                    field.setValidationOverride(Boolean.TRUE.equals(value.get("override")) ? 1 : 0);
                    field.setValidationRuleIds(CanonicalJson.write(ValidationBindings.read(value.get("rules"))));
                }
            }
        }
        if (hints.get("outputFieldsJson") instanceof Map<?, ?> labels)
            for (var field : fields.getOutputFields()) {
                String key = key(field.getRefType(), field.getVarId(), field.getFieldName());
                if (labels.get(key) instanceof String text) field.setFieldLabel(text);
            }
        return fields;
    }

    /**
     * 构造导入的规则字段标签的查找键。供 {@code apply} 使用。
     *
     * @param type 用于选择处理分支的类型
     * @param id 目标记录主键
     * @param fieldName 字段原名
     * @return 用于区分导入的规则字段标签的键，无可用值时返回 null
     */
    private static String key(Object type, Object id, Object fieldName) {
        if (fieldName == null) return null;
        return CanonicalJson.write(
                List.of(
                        type == null ? "" : type.toString(),
                        id == null ? "" : id.toString(),
                        fieldName.toString()));
    }
}
