package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.core.engine.RuntimeWriteTarget;
import com.hengshucredit.rule.core.util.MissingValueSemantics;
import com.hengshucredit.rule.model.dto.RuleValidationIssue;
import com.hengshucredit.rule.model.entity.RuleModel;
import com.hengshucredit.rule.model.entity.RuleModelInputField;
import com.hengshucredit.rule.model.entity.RuleModelOutputField;
import com.hengshucredit.rule.server.derived.HistoryFieldValues;

import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.hengshucredit.rule.server.service.OfflineRuleRuntime.first;

/** 仅模型输出允许按需补算。其他字段只读本行已绑定的值，遍历、追踪与序列化不能触发推理。 */
final class OfflineModelInputs extends AbstractMap<String, Object> implements RuntimeWriteTarget, AutoCloseable {
    private final Map<String, Object> values;
    private final Map<String, String> bindings;
    private final Map<String, String> supplied;
    private final Map<String, Map<String, Object>> computed;
    private final List<RuleValidationIssue> issues;
    private final ExecutionParameterBinder binder;
    private final RuleModelService modelService;
    private final OfflineModelExecutor executor;
    private final OperandValueResolver.FunctionInvoker functions;
    private final Map<String, Outputs> views = new HashMap<>();
    private final Set<Long> resolving = new HashSet<>();
    private boolean active = true;

    OfflineModelInputs(Map<String, Object> values, List<RuleModel> models, Map<String, String> bindings,
                       Map<String, String> supplied, Map<String, Map<String, Object>> computed,
                       List<RuleValidationIssue> issues, ExecutionParameterBinder binder,
                       RuleModelService modelService, OfflineModelExecutor executor,
                       OperandValueResolver.FunctionInvoker functions) {
        this.values = values;
        this.bindings = bindings;
        this.supplied = supplied;
        this.computed = computed;
        this.issues = issues;
        this.binder = binder;
        this.modelService = modelService;
        this.executor = executor;
        this.functions = functions;
        for (RuleModel model : models) {
            if (model.getId() == null || model.getOutputFields() == null) continue;
            views.put(model.getModelCode(), new Outputs(model));
        }
    }

    @Override public Object get(Object key) {
        if (active && views.containsKey(key)) return views.get(key);
        return values.get(key);
    }
    @Override public Object runtimeValue(String key) { return values.get(key); }
    @Override public Object put(String key, Object value) {
        views.remove(key);
        return values.put(key, value);
    }
    @Override public boolean containsKey(Object key) { return views.containsKey(key) || values.containsKey(key); }
    @Override public Set<Entry<String, Object>> entrySet() { return values.entrySet(); }
    @Override public void close() { active = false; }

    Object versionOutput(RuleModel model, Long fieldId) {
        if (fieldId == null) return infer(model);
        var field = model.getOutputFields().stream().filter(f -> fieldId.equals(f.getId())).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("指定模型版本缺少目标输出字段"));
        return infer(model).get(first(field.getFieldName(), field.getFeatureName(), field.getScriptName()));
    }

    private final class Outputs extends AbstractMap<String, Object> {
        private final RuleModel model;
        private final Map<String, RuleModelOutputField> fields = new LinkedHashMap<>();
        private final Map<String, Object> results = new LinkedHashMap<>();

        Outputs(RuleModel model) {
            this.model = model;
            for (RuleModelOutputField field : model.getOutputFields()) {
                String name = first(field.getFieldName(), field.getFeatureName(), field.getScriptName());
                if (name == null || field.getId() == null) continue;
                fields.put(name, field);
                String key = "MODEL_OUTPUT:" + field.getId();
                bindings.put(key, model.getModelCode() + "." + name);
                String path = supplied.get(key);
                if (HistoryFieldValues.present(values, path)) results.put(name, HistoryFieldValues.read(values, path));
            }
        }

        @Override public Object get(Object key) {
            if (!active || !fields.containsKey(key)) return results.get(key);
            if (!results.containsKey(key)) {
                var inferred = infer(model);
                for (var entry : fields.entrySet()) {
                    String name = entry.getKey();
                    if (!results.containsKey(name)) results.put(name, inferred.get(name));
                }
            }
            values.put(model.getModelCode(), results);
            Object value = results.get(key);
            OperandValueResolver.write(fields.get(key).getTargetOperand(), values, value, bindings);
            return value;
        }

        @Override public Object put(String key, Object value) { return results.put(key, value); }
        @Override public boolean containsKey(Object key) { return fields.containsKey(key) || results.containsKey(key); }
        @Override public Set<Entry<String, Object>> entrySet() { return results.entrySet(); }
    }

    private Map<String, Object> infer(RuleModel model) {
        String key = model.getId() + ":" + model.getCurrentVersion() + ":" + model.getModelDigest();
        if (computed.containsKey(key)) return computed.get(key);
        if (!resolving.add(model.getId())) throw new Cycle("模型依赖存在循环：" + model.getModelCode());
        Map<String, Object> outputs;
        try {
            outputs = predict(model);
        } catch (Cycle cycle) {
            throw cycle;
        } catch (RuntimeException | LinkageError error) {
            String reason = error instanceof OfflinePythonWorker.Unavailable
                    || error instanceof ModelFileStore.LocalArtifactUnavailable
                    ? error.getMessage() : "本地模型制品、输入契约或推理环境不可用";
            issues.add(RuleValidationIssue.warning("OFFLINE_MODEL_UNAVAILABLE", model.getModelCode(), reason));
            outputs = Map.of();
        } finally {
            resolving.remove(model.getId());
        }
        computed.put(key, outputs);
        return outputs;
    }

    private Map<String, Object> predict(RuleModel model) {
        var missing = new ArrayList<String>();
        var inputs = new LinkedHashMap<String, Object>();
        if (model.getInputFields() == null) throw new IllegalArgumentException("模型缺少输入定义");
        for (RuleModelInputField field : model.getInputFields()) {
            String name = first(field.getFieldName(), field.getScriptName());
            Object value;
            if (first(field.getSourceOperand()) != null) {
                value = operand(field.getSourceOperand(), Map.of());
            } else if (field.getVarId() != null) {
                value = read(field.getRefType() + ":" + field.getVarId());
            } else {
                String path = first(field.getScriptName(), name);
                String nested = model.getModelCode() + "_fields." + path;
                value = HistoryFieldValues.present(values, nested) ? HistoryFieldValues.read(values, nested)
                        : HistoryFieldValues.read(values, path);
            }
            if (MissingValueSemantics.isMissing(value)) missing.add(name);
            inputs.put(name, value);
        }
        if (!missing.isEmpty()) {
            issues.add(RuleValidationIssue.warning("OFFLINE_MODEL_INPUT_MISSING", model.getModelCode(),
                    "缺少模型输入：" + String.join("、", missing)));
            return Map.of();
        }
        var bound = binder.projectModelInputs(model.getInputFields(), inputs);
        RuleModel selected = model.getModelContent() != null ? model
                : modelService.executableVersion(model.getId(), model.getPublishedVersion());
        if (!model.getId().equals(selected.getId())
                || !java.util.Objects.equals(model.getModelDigest(), selected.getModelDigest())) {
            throw new IllegalArgumentException("选定版本的模型内容已变化");
        }
        var raw = executor.predict(selected, bound);
        var refs = new HashMap<String, Object>();
        for (var field : model.getOutputFields()) refs.put("MODEL_OUTPUT:" + field.getId(), raw.get(field.getFieldName()));
        var result = new LinkedHashMap<>(raw);
        for (var field : model.getOutputFields()) {
            if (first(field.getTransformOperand()) != null) {
                result.put(field.getFieldName(), operand(field.getTransformOperand(), refs));
            }
        }
        return result;
    }

    private Object read(String key) {
        String path = bindings.get(key);
        return HistoryFieldValues.read(this, path);
    }

    private Object operand(String json, Map<String, Object> outputs) {
        var refs = new HashMap<>(outputs);
        for (var reference : OperandValueResolver.collectReferences(json)) {
            if (reference.getLong("refId") == null || "FIXED".equals(reference.getString("versionMode"))) continue;
            String key = reference.getString("refType") + ":" + reference.getLong("refId");
            if (!refs.containsKey(key)) refs.put(key, read(key));
            if (MissingValueSemantics.isMissing(refs.get(key))) return null;
        }
        return OperandValueResolver.resolve(json, this, refs, functions);
    }

    private static final class Cycle extends IllegalArgumentException {
        Cycle(String message) { super(message); }
    }
}
