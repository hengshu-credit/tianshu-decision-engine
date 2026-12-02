package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.server.artifact.CanonicalJson;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Presentation labels from the approved source contract, keyed by the remapped field identity. */
public final class ImportedRuleFieldLabels {
    private ImportedRuleFieldLabels() {}

    public static String capture(Map<String, Object> configuration) {
        var hints = new LinkedHashMap<String, Object>();
        for (String group : List.of("inputFieldsJson", "outputFieldsJson")) {
            Object fields = configuration.get(group);
            if (!(fields instanceof List<?> rows)) continue;
            var labels = new LinkedHashMap<String, String>();
            for (Object raw : rows) {
                if (!(raw instanceof Map<?, ?> row)
                        || !(row.get("fieldLabel") instanceof String text)) continue;
                String key = key(row.get("refType"), row.get("varId"), row.get("fieldName"));
                if (key != null) labels.put(key, text);
            }
            if (!labels.isEmpty()) hints.put(group, labels);
        }
        return hints.isEmpty() ? null : CanonicalJson.write(hints);
    }

    public static RuleFieldAnalyzer.ResolvedFields apply(
            String data, RuleFieldAnalyzer.ResolvedFields fields) {
        if (data == null || data.isBlank()) return fields;
        var hints = CanonicalJson.readMap(data);
        if (hints.get("inputFieldsJson") instanceof Map<?, ?> labels)
            for (var field : fields.getInputFields()) {
                String key = key(field.getRefType(), field.getVarId(), field.getFieldName());
                if (labels.get(key) instanceof String text) field.setFieldLabel(text);
            }
        if (hints.get("outputFieldsJson") instanceof Map<?, ?> labels)
            for (var field : fields.getOutputFields()) {
                String key = key(field.getRefType(), field.getVarId(), field.getFieldName());
                if (labels.get(key) instanceof String text) field.setFieldLabel(text);
            }
        return fields;
    }

    private static String key(Object type, Object id, Object fieldName) {
        if (fieldName == null) return null;
        return CanonicalJson.write(
                List.of(
                        type == null ? "" : type.toString(),
                        id == null ? "" : id.toString(),
                        fieldName.toString()));
    }
}
