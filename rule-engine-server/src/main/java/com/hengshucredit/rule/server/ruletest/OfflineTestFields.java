package com.hengshucredit.rule.server.ruletest;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.hengshucredit.rule.core.engine.ResourceVersionCall;
import com.hengshucredit.rule.model.dto.ResolvedField;
import com.hengshucredit.rule.model.dto.RuleTestSchema;
import com.hengshucredit.rule.model.entity.RuleExperiment;
import com.hengshucredit.rule.model.entity.RuleModel;
import com.hengshucredit.rule.model.entity.RuleVariable;
import com.hengshucredit.rule.server.artifact.ArtifactRuntimeSnapshotService.RuntimeSnapshot;
import com.hengshucredit.rule.server.mapper.RuleDataObjectFieldMapper;
import com.hengshucredit.rule.server.mapper.RuleModelOutputFieldMapper;
import com.hengshucredit.rule.server.service.OperandDependencyCollector;
import com.hengshucredit.rule.server.service.ResourceVersionService;
import com.hengshucredit.rule.server.service.RuleModelService;
import com.hengshucredit.rule.server.service.RuleTestTargetResolver;
import com.hengshucredit.rule.server.service.RuleVariableService;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/** 原字段分析器已将来源穿透到业务入参。离线额外暴露按 ID 引用的来源结果，禁止向当前主表回退读取冻结资源。 */
@Service
class OfflineTestFields {
    @Resource private RuleVariableService variables;
    @Resource private RuleModelService models;
    @Resource private RuleModelOutputFieldMapper outputs;
    @Resource private RuleDataObjectFieldMapper objectFields;
    @Resource private RuleTestTargetResolver targets;
    @Resource private ResourceVersionService versions;

    void add(RuleTestTargetResolver.Target target, RuleTestSchema schema) {
        var collector = new Collector(target.projectId(), target.snapshot(), schema);
        collector.collect(target.modelJson());
        if (target.snapshot() != null) {
            for (var child : target.snapshot().getNestedRules()) collector.collect(child.getModelJson());
        }
    }

    void addConditions(RuleExperiment experiment, RuleTestSchema schema) {
        var collector = new Collector(experiment.getProjectId(), null, schema);
        for (var group : experiment.getGroups()) {
            if (Integer.valueOf(1).equals(group.getStatus())) collector.collect(group.getConditionConfig());
        }
    }

    private final class Collector {
        private final Long projectId;
        private final RuntimeSnapshot snapshot;
        private final RuleTestSchema schema;
        private final Set<String> seen = new HashSet<>();

        Collector(Long projectId, RuntimeSnapshot snapshot, RuleTestSchema schema) {
            this.projectId = projectId;
            this.snapshot = snapshot;
            this.schema = schema;
        }

        void collect(String json) {
            if (json == null || json.isBlank()) return;
            for (var ref : OperandDependencyCollector.collectReferences(JSON.parse(json))) {
                if (ref.getRefId() == null || ref.getRefType() == null) continue;
                if (ref.getVersionId() != null) {
                    fixed(ref);
                } else if ("RULE".equals(ref.getRefType()) && snapshot == null) {
                    var source = new com.hengshucredit.rule.model.dto.RuleTestExecutionSource();
                    source.setSourceType("FIXED".equals(ref.getVersionMode()) ? "BUSINESS_VERSION" : "LATEST");
                    if (ref.getVersionBindingId() != null) source.setSourceId(ref.getVersionBindingId().toString());
                    var child = targets.resolve(ref.getRefId(), source, null, null, projectId);
                    if (child.snapshot() != null) add(child, schema);
                } else {
                    reference(ref.getRefType(), ref.getRefId());
                }
            }
        }

        private void reference(String type, Long id) {
            if (id == null || type == null || !seen.add(type + ":" + id)) return;
            switch (type) {
                case "VARIABLE" -> {
                    RuleVariable variable = snapshot == null ? variables.getById(id)
                            : snapshot.getVariables().stream().filter(v -> id.equals(v.getId())).findFirst().orElse(null);
                    if (variable != null) variable(variable, id, null);
                }
                case "DATA_OBJECT" -> {
                    var field = snapshot == null ? objectFields.selectById(id)
                            : snapshot.getDataObjectFields().stream().filter(f -> id.equals(f.getId())).findFirst().orElse(null);
                    if (field != null && field.referencesValue()) reference("VARIABLE", field.getRefVariableId());
                }
                case "MODEL_OUTPUT" -> {
                    if (snapshot == null) {
                        var field = outputs.selectById(id);
                        if (field != null) reference("MODEL", field.getModelId());
                    } else {
                        for (var model : snapshot.getModels()) {
                            if (model.getOutputFields() != null && model.getOutputFields().stream().anyMatch(f -> id.equals(f.getId()))) {
                                reference("MODEL", model.getId());
                            }
                        }
                    }
                }
                case "MODEL" -> {
                    RuleModel model = snapshot == null ? models.getDetail(id)
                            : snapshot.getModels().stream().filter(m -> id.equals(m.getId())).findFirst().orElse(null);
                    if (model != null) model(model);
                }
                case "EXTERNAL_API" -> {
                    var field = TestRunDataService.field("__api_" + id, "外数响应 " + id, "OBJECT", "API");
                    field.getDependencies().add("EXTERNAL_API:" + id);
                    field.getDependencies().add("API_PATH:body");
                    register(field, type, id);
                }
                default -> { /* 函数、常量、规则输出和写操作不接受覆盖。 */ }
            }
        }

        private void fixed(OperandDependencyCollector.Reference ref) {
            if ("FUNCTION".equals(ref.getRefType()) || "CONSTANT".equals(ref.getRefType())) return;
            var call = new ResourceVersionCall(ref.getRefType(), ref.getRefId(), ref.getVersionId(),
                    "", List.of(), null, null, ref.getVersionSource());
            if (!seen.add(call.bindingKey())) return;
            JSONObject stored = snapshot == null ? versions.snapshot(call, projectId)
                    : snapshot.getResourceVersions().get(call.bindingKey());
            if (stored == null) return;
            var payload = stored.getJSONObject("payload");
            if ("VARIABLE".equals(call.refType())) {
                variable(payload.toJavaObject(RuleVariable.class), call.refId(), call.versionId());
            } else if ("MODEL_OUTPUT".equals(call.refType()) || "MODEL".equals(call.refType())
                    || "EXTERNAL_API".equals(call.refType())) {
                String path = ref.getDisplayCode();
                if (path == null || path.isBlank()) path = "__" + call.refType() + "_" + call.refId();
                var field = TestRunDataService.field(path, path, "MODEL_OUTPUT".equals(call.refType()) ? "NUMBER" : "OBJECT",
                        "EXTERNAL_API".equals(call.refType()) ? "API" : "MODEL");
                field.getDependencies().add("VERSION:" + call.versionId());
                register(field, call.refType(), call.refId());
            }
        }

        private void variable(RuleVariable variable, Long id, Long version) {
            String source = variable.getVarSource();
            if (Boolean.TRUE.equals(variable.getSystemConstant()) || source == null
                    || !Set.of("API", "DB", "SFTP", "DERIVED", "LIST", "COMPUTED").contains(source)) return;
            String path = first(variable.getScriptName(), variable.getVarCode());
            var field = TestRunDataService.field(path, variable.getVarLabel(), variable.getVarType(), source);
            if (version != null) field.getDependencies().add("VERSION:" + version);
            String config = variable.getSourceConfig();
            if (config != null && !config.isBlank()) {
                if ("API".equals(source)) {
                    Long apiId = JSON.parseObject(config).getLong("apiConfigId");
                    if (apiId != null) field.getDependencies().add("EXTERNAL_API:" + apiId);
                }
                if (version == null) collect(config);
            }
            register(field, "VARIABLE", id);
        }

        private void model(RuleModel model) {
            if (model.getInputFields() != null) {
                for (var input : model.getInputFields()) {
                    reference(input.getRefType(), input.getVarId());
                    collect(input.getSourceOperand());
                    collect(input.getDefaultOperand());
                }
            }
            if (model.getOutputFields() == null) return;
            for (var output : model.getOutputFields()) {
                if (output.getId() == null) continue;
                String name = first(output.getFieldName(), first(output.getFeatureName(), output.getScriptName()));
                if (name == null || name.isBlank()) continue;
                var field = TestRunDataService.field(model.getModelCode() + "." + name, output.getFieldLabel(),
                        output.getFieldType(), "MODEL");
                field.getDependencies().add("MODEL:" + model.getId());
                if (model.getModelDigest() != null) field.getDependencies().add("DIGEST:" + model.getModelDigest());
                if (model.getCurrentVersion() != null) field.getDependencies().add("MODEL_VERSION:" + model.getCurrentVersion());
                register(field, "MODEL_OUTPUT", output.getId());
            }
        }

        private void register(ResolvedField field, String type, Long id) {
            field.setRefType(type);
            field.setRefId(id);
            for (var existing : schema.getRuntimeNodes()) {
                if (type.equals(existing.getRefType()) && id.equals(existing.getRefId())
                        && Objects.equals(field.getScriptName(), existing.getScriptName())) {
                    if (existing.getDependencies().isEmpty()) existing.setDependencies(field.getDependencies());
                    return;
                }
            }
            schema.getRuntimeNodes().add(field);
        }

        private String first(String preferred, String fallback) {
            return preferred == null || preferred.isBlank() ? fallback : preferred;
        }
    }
}
