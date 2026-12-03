package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.model.dto.RuleReferenceCatalog;
import com.hengshucredit.rule.model.dto.RuleTestExecutionIdentity;
import com.hengshucredit.rule.model.dto.RuleTestExecutionSource;
import com.hengshucredit.rule.model.entity.RuleDefinition;
import com.hengshucredit.rule.model.entity.RuleFunction;
import com.hengshucredit.rule.model.entity.RuleDefinitionVersion;
import com.hengshucredit.rule.model.entity.RuleRevision;
import com.hengshucredit.rule.server.artifact.ArtifactRuntimeSnapshotService;
import com.hengshucredit.rule.server.common.RuleGovernanceException;
import com.hengshucredit.rule.server.mapper.RuleRevisionMapper;
import jakarta.annotation.Resource;
import org.springframework.beans.BeanWrapperImpl;
import org.springframework.stereotype.Service;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
public class RuleReferenceCatalogService {
    @Resource private com.hengshucredit.rule.server.security.ConsoleAccessGuard accessGuard;
    @Resource private com.hengshucredit.rule.server.security.ConsoleProjectAccess projects;
    @Resource private RuleDefinitionService definitionService;
    @Resource private RuleRevisionMapper revisionMapper;
    @Resource private RuleReferenceNamespaceGuard namespaceGuard;
    @Resource private RuleTestTargetResolver targetResolver;
    public RuleReferenceCatalog getCatalog(Long definitionId, String sourceType, String sourceId) {
        RuleTestExecutionSource source = new RuleTestExecutionSource();
        source.setSourceType(sourceType); source.setSourceId(sourceId); source.validate(null);
        long selectedId;
        try { selectedId = Long.parseLong(sourceId); }
        catch (RuntimeException invalid) { throw new IllegalArgumentException("引用目录必须指定有效的来源 ID"); }
        if (selectedId <= 0) throw new IllegalArgumentException("引用目录必须指定有效的来源 ID");
        RuleDefinition definition = definitionService.getById(definitionId);
        if (definition == null) throw new IllegalArgumentException("规则不存在");
        RuleRevision revision = null;
        RuleDefinitionVersion version = null;
        if ("REVISION".equals(sourceType)) {
            revision = revisionMapper.selectById(selectedId);
            if (revision == null || !definitionId.equals(revision.getDefinitionId())) throw new IllegalArgumentException("来源修订不存在或不属于当前规则");
        } else if ("VERSION".equals(sourceType)) {
            version = definitionService.getDesignerVersion(definitionId, selectedId);
            if (version == null) throw new IllegalArgumentException("来源版本不存在或不属于当前规则");
            Long publishedRevision=version.getRevisionId();
            revision = publishedRevision==null ? null : com.hengshucredit.rule.server.security.PublishedDependencyRead.readPublished(()->revisionMapper.selectById(publishedRevision));
            if (revision != null && !definitionId.equals(revision.getDefinitionId())) throw new IllegalArgumentException("版本修订归属不一致");
        } else if (!"WORKSPACE".equals(sourceType) || !definitionId.equals(selectedId)) {
            throw new IllegalArgumentException("引用目录来源无效");
        }

        RuleReferenceCatalog catalog = new RuleReferenceCatalog();
        RuleTestExecutionIdentity identity = new RuleTestExecutionIdentity();
        identity.setDefinitionId(String.valueOf(definitionId)); identity.setSourceType(sourceType); identity.setSourceId(sourceId);
        if (revision != null) {
            identity.setRevisionId(String.valueOf(revision.getId())); identity.setRevisionNo(revision.getRevisionNo());
            identity.setRevisionState(revision.getState());
            if ("DRAFT".equals(revision.getState())) identity.setLockVersion(revision.getLockVersion());
        }
        if (version != null) identity.setVersionNo(RuleVersionBindingService.businessVersion(version));
        catalog.setExecutionIdentity(identity);
        try {
            var proof = namespaceGuard.inspectNamespace(definition, sourceType, selectedId);
            catalog.setImported(proof.imported()); catalog.setLocalEditingAllowed(!proof.imported());
        } catch (RuleGovernanceException invalidOrigin) {
            catalog.getDiagnostics().add(invalidOrigin.getMessage());
        }

        // Pre-artifact versions contain design JSON but no frozen dependency catalog. Their
        // IDs may use the live catalog only after the same provenance proof used by saving.
        boolean legacyVersion = version != null && version.getRevisionId() == null
                && version.getArtifactId() == null && version.getArtifactDigest() == null;
        boolean localRevision = version == null && revision != null && revision.getArtifactId() == null
                && !"DELETED".equals(revision.getState());
        if ("WORKSPACE".equals(sourceType) || legacyVersion || localRevision
                || version == null && revision != null && "DRAFT".equals(revision.getState())) {
            if (catalog.isLocalEditingAllowed()) {
                catalog.setStatus("AVAILABLE"); catalog.setReferenceNamespace("LOCAL");
            } else catalog.getDiagnostics().add("该配置的引用来源尚未物化或无法验证；保留原配置，请先通过离线迁移完成明确资源绑定。");
            return catalog;
        }

        try {
            // Namespace proof controls re-editing only. The selected artifact is the historical fact.
            RuleTestTargetResolver.Target target = targetResolver.resolveReferenceCatalog(definitionId, source);
            catalog.setExecutionIdentity(target.identity()); catalog.setSelectedArtifactImported(target.snapshot().isImported());
            projectSnapshot(catalog, target.snapshot());
            if (accessGuard != null) {
                boolean imported = target.snapshot().isImported();
                Long ruleProject = definition.getProjectId();
                catalog.getVariables().removeIf(row -> !canViewFrozen("variable",row,ruleProject,imported));
                catalog.getObjectTree().removeIf(group -> !(group.get("object") instanceof Map<?,?> row)
                        || !canViewFrozen("object",row,ruleProject,imported));
                catalog.getFunctions().removeIf(row -> !canViewFrozen("function",row,ruleProject,imported));
                if (!canView("model:view",ruleProject)) catalog.getModels().clear();
                if (!canView("datasource:view",ruleProject)) catalog.getApis().clear();
                if (!canView("list:view",ruleProject)) catalog.getLists().clear();
                var visible = new java.util.HashSet<String>();
                for (var row : catalog.getVariables()) {
                    visible.add("VARIABLE:" + row.get("id"));
                    if ("CONSTANT".equals(row.get("varSource"))) visible.add("CONSTANT:" + row.get("id"));
                }
                for (var group : catalog.getObjectTree()) {
                    if (group.get("object") instanceof Map<?,?> row) visible.add("DATA_OBJECT_ROOT:" + row.get("id"));
                    if (group.get("variables") instanceof List<?> fields) for (Object field : fields) if (field instanceof Map<?,?> row)
                        visible.add("DATA_OBJECT:" + row.get("id"));
                }
                for (var row : catalog.getFunctions()) visible.add("FUNCTION:" + row.get("id"));
                catalog.getDisplayLabels().keySet().removeIf(key -> !visibleReference(key,visible,ruleProject));
                catalog.getVersionReferences().removeIf(row -> !visibleReference(row.get("refType") + ":" + row.get("refId"),visible,ruleProject));
            }
            catalog.setStatus("AVAILABLE");
            if (!catalog.isLocalEditingAllowed()) catalog.getDiagnostics().add("当前展示的是所选制品自身保存的引用。其来源未完成本地资源绑定，只能查看和测试冻结内容；编辑请先完成离线迁移。");
        } catch (IllegalArgumentException | IllegalStateException unavailable) {
            catalog.setLocalEditingAllowed(false);
            catalog.getDiagnostics().add(unavailable.getMessage());
        }
        return catalog;
    }

    private boolean canView(String code, Long project) {
        var scope = projects == null ? null : projects.current();
        return scope == null ? accessGuard.can(code) : scope.can(code,project);
    }

    private boolean canViewFrozen(String base, Map<?,?> row, Long ruleProject, boolean imported) {
        String module = "variable".equals(base) && "CONSTANT".equals(row.get("varSource")) ? "constant" : base;
        Long project = ruleProject;
        if (!imported && "GLOBAL".equals(row.get("scope"))) project = 0L;
        else if (!imported && row.get("projectId") != null) project = Long.valueOf(row.get("projectId").toString());
        boolean custom = canView(module + ":view",project);
        boolean builtin = canView("builtin-" + module + ":view",0L);
        if (imported) return custom && builtin;
        if (Boolean.TRUE.equals(row.get("builtIn")) || Boolean.TRUE.equals(row.get("systemConstant"))) return builtin;
        if (Boolean.FALSE.equals(row.get("builtIn")) || "PROJECT".equals(row.get("scope"))) return custom;
        return custom && builtin;
    }

    private boolean visibleReference(String key, java.util.Set<String> visible, Long project) {
        String type = key.split(":",2)[0];
        String module = com.hengshucredit.rule.server.security.ConsoleAccessGuard.resourceModule(type);
        if (java.util.Set.of("variable","constant","object","function").contains(module)) return visible.contains(key);
        return canView(module + ":view",project);
    }

    private void projectSnapshot(RuleReferenceCatalog catalog, ArtifactRuntimeSnapshotService.RuntimeSnapshot snapshot) {
        for (var variable : snapshot.getVariables()) catalog.getVariables().add(row(variable,
                "id", "varCode", "varLabel", "scriptName", "varType", "varSource", "projectId", "scope", "builtIn", "systemConstant", "defaultValue", "exampleValue", "valueRange", "recordResult", "status"));
        Map<String, Map<String, Object>> objects = new LinkedHashMap<>();
        for (var object : snapshot.getDataObjects()) {
            Map<String, Object> group = new LinkedHashMap<>();
            group.put("object", row(object, "id", "objectCode", "objectLabel", "objectType", "scriptName", "projectId", "scope", "builtIn"));
            group.put("variables", new ArrayList<Map<String, Object>>()); objects.put(object.getId().toString(), group);
        }
        for (var field : snapshot.getDataObjectFields()) {
            String objectId = field.getObjectId() == null ? "missing:" + field.getId() : field.getObjectId().toString();
            Map<String, Object> group = objects.computeIfAbsent(objectId, ignored -> {
                Map<String, Object> object = new LinkedHashMap<>(); object.put("id", field.getObjectId() == null ? null : objectId);
                object.put("objectCode", field.getObjectCode()); object.put("scriptName", field.getObjectScriptName());
                Map<String, Object> value = new LinkedHashMap<>(); value.put("object", object); value.put("variables", new ArrayList<Map<String, Object>>()); return value;
            });
            @SuppressWarnings("unchecked") List<Map<String, Object>> fields = (List<Map<String, Object>>) group.get("variables");
            var member = row(field, "id", "objectId", "varCode", "varLabel", "scriptName", "varType", "parentFieldId", "refVariableId", "refObjectId", "referenceMode", "genericType", "recordResult", "status");
            member.put("referencePath", snapshot.getReferencePaths().get("DATA_OBJECT:" + field.getId()));
            fields.add(member);
        }
        catalog.getObjectTree().addAll(objects.values());
        for (var model : snapshot.getModels()) {
            Map<String, Object> value = row(model, "id", "modelCode", "modelName", "modelType", "modelFormat", "currentVersion", "businessVersion");
            value.put("inputFields", fields(model.getInputFields())); value.put("outputFields", fields(model.getOutputFields())); catalog.getModels().add(value);
        }
        for (var function : snapshot.getFunctions()) catalog.getFunctions().add(row(function, "id", "funcCode", "funcName", "returnType", "projectId", "scope", "builtIn", "paramsJson", "implType"));
        for (var pinned : snapshot.getResourceVersions().values()) {
            var payload = pinned.getJSONObject("payload");
            String type = pinned.getString("refType");
            catalog.getVersionReferences().add(versionReference(pinned));
            if ("VARIABLE".equals(type) || "CONSTANT".equals(type)) {
                Map<String, Object> variable = row(payload.toJavaObject(com.hengshucredit.rule.model.entity.RuleVariable.class),
                        "id", "varCode", "varLabel", "scriptName", "varType", "varSource", "projectId", "scope", "builtIn", "systemConstant", "defaultValue", "status");
                variable.put("displayVersion", pinned.getInteger("displayVersion"));
                variable.put("version", pinned.getInteger("version")); catalog.getVariables().add(variable);
            } else if ("FUNCTION".equals(type)) {
                Map<String, Object> function = row(payload.toJavaObject(RuleFunction.class), "id", "funcCode", "funcName", "returnType", "projectId", "scope", "builtIn", "paramsJson", "implType");
                function.put("displayVersion", pinned.getInteger("displayVersion"));
                function.put("version", pinned.getInteger("version")); catalog.getFunctions().add(function);
            } else if (type != null && type.startsWith("MODEL")) {
                var metadata = com.alibaba.fastjson.JSON.parseObject(payload.getString("executionSnapshotJson")).getJSONObject("model");
                var model = metadata.toJavaObject(com.hengshucredit.rule.model.entity.RuleModel.class);
                Map<String, Object> value = row(model, "id", "modelCode", "modelName", "modelType", "modelFormat", "currentVersion", "businessVersion");
                value.put("displayVersion", pinned.getInteger("displayVersion"));
                value.put("inputFields", fields(model.getInputFields())); value.put("outputFields", fields(model.getOutputFields())); catalog.getModels().add(value);
            } else if ("DATA_OBJECT".equals(type) || "DATA_OBJECT_ROOT".equals(type)) {
                Map<String, Object> object = row(payload.toJavaObject(com.hengshucredit.rule.model.entity.RuleDataObject.class), "id", "objectCode", "objectLabel", "objectType", "scriptName", "projectId", "scope", "builtIn");
                object.put("displayVersion", pinned.getInteger("displayVersion"));
                object.put("version", pinned.getInteger("version"));
                List<Map<String, Object>> fields = new ArrayList<>();
                var members = payload.getJSONArray("fields").toJavaList(com.hengshucredit.rule.model.entity.RuleDataObjectField.class);
                var byId = DataObjectScriptPath.index(members);
                for (var field : members) {
                    Map<String, Object> value = row(field, "id", "objectId", "varCode", "varLabel", "scriptName", "varType", "parentFieldId", "genericType", "status");
                    value.put("referencePath", DataObjectScriptPath.resolve((String) object.get("scriptName"), field, byId::get));
                    value.put("version", pinned.getInteger("version")); fields.add(value);
                }
                catalog.getObjectTree().add(Map.of("object", object, "variables", fields));
            } else if ("EXTERNAL_API".equals(type)) {
                var api = payload.toJavaObject(com.hengshucredit.rule.model.entity.RuleExternalApiConfig.class);
                Map<String, Object> metadata = row(api, "id", "apiCode", "apiName");
                metadata.put("displayVersion", pinned.getInteger("displayVersion"));
                metadata.put("resultFields", ExternalApiResponseSchema.catalog(api));
                catalog.getApis().add(metadata);
            }
        }
        for (var rule : snapshot.getNestedRules()) {
            Map<String, Object> value = row(rule, "ruleCode", "ruleName", "modelType", "version", "versionBindingId", "bindingGeneration", "revisionId", "artifactDigest");
            value.put("id", rule.getDefinitionId() == null ? null : rule.getDefinitionId().toString());
            value.put("inputFields", fields(rule.getInputFields())); value.put("outputFields", fields(rule.getOutputFields())); catalog.getRules().add(value);
        }
        for (Map<String, Object> binding : snapshot.getDisplayBindings()) {
            Object id = binding.get("sourceResourceId"); if (id == null) continue;
            String kind = String.valueOf(binding.get("targetResourceType"));
            Map<String, Object> value = new LinkedHashMap<>(); value.put("id", String.valueOf(id));
            if ("EXTERNAL_API".equals(kind)) {
                value.put("apiCode", binding.get("sourceResourceCode")); value.put("apiName", binding.get("sourceResourceName")); catalog.getApis().add(value);
            } else if ("LIST_LIBRARY".equals(kind)) {
                value.put("listCode", binding.get("sourceResourceCode")); value.put("listName", binding.get("sourceResourceName")); catalog.getLists().add(value);
            }
        }
        for (var field : snapshot.getInputFields()) if (field.getRefType() != null && field.getVarId() != null && field.getFieldLabel() != null)
            catalog.getDisplayLabels().put(field.getRefType() + ":" + field.getVarId(), field.getFieldLabel());
        for (var field : snapshot.getOutputFields()) if (field.getRefType() != null && field.getVarId() != null && field.getFieldLabel() != null)
            catalog.getDisplayLabels().putIfAbsent(field.getRefType() + ":" + field.getVarId(), field.getFieldLabel());
    }

    /** 固定版本脚本逆向展示使用完整绑定键，不能借当前同号资源补名称。 */
    private Map<String, Object> versionReference(com.alibaba.fastjson.JSONObject pinned) {
        String type = pinned.getString("refType");
        var payload = pinned.getJSONObject("payload");
        var metadata = payload;
        String prefix = "";
        String objectFieldPath = null;
        if (type != null && type.startsWith("MODEL")) {
            metadata = com.alibaba.fastjson.JSON.parseObject(payload.getString("executionSnapshotJson")).getJSONObject("model");
            if ("MODEL_OUTPUT".equals(type)) {
                prefix = metadata.getString("modelCode");
                metadata = versionField(metadata.getJSONArray("outputFields"), pinned.getString("refId"), metadata);
            }
        } else if ("DATA_OBJECT".equals(type)) {
            metadata = versionField(payload.getJSONArray("fields"), pinned.getString("refId"), payload);
            if (metadata != payload) objectFieldPath = ResourceVersionService.objectPath(payload,
                    metadata.toJavaObject(com.hengshucredit.rule.model.entity.RuleDataObjectField.class));
        }
        String code = firstDisplayText(metadata, "scriptName", "varCode", "funcCode", "modelCode", "objectCode", "apiCode", "fieldName");
        if (objectFieldPath != null) code = objectFieldPath;
        if (prefix != null && !prefix.isBlank() && code != null && !code.startsWith(prefix + ".")) code = prefix + "." + code;
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("refType", type); result.put("refId", pinned.getString("refId"));
        result.put("versionId", pinned.getString("versionId")); result.put("versionSource", pinned.getString("versionSource"));
        result.put("version", pinned.getInteger("version")); result.put("displayVersion", pinned.getInteger("displayVersion"));
        result.put("versionMode", "FIXED"); result.put("code", code);
        result.put("label", firstDisplayText(metadata, "varLabel", "funcName", "modelName", "objectLabel", "apiName", "fieldLabel", "fieldName"));
        String valueType = firstDisplayText(metadata, "varType", "returnType", "fieldType");
        result.put("valueType", valueType == null && !"FUNCTION".equals(type) ? "OBJECT" : valueType);
        return result;
    }

    private com.alibaba.fastjson.JSONObject versionField(com.alibaba.fastjson.JSONArray fields, String refId, com.alibaba.fastjson.JSONObject fallback) {
        if (fields != null) for (int i = 0; i < fields.size(); i++) {
            var field = fields.getJSONObject(i);
            if (refId.equals(field.getString("id"))) return field;
        }
        return fallback;
    }

    private String firstDisplayText(com.alibaba.fastjson.JSONObject source, String... names) {
        for (String name : names) { String value = source.getString(name); if (value != null && !value.isBlank()) return value; }
        return null;
    }

    private List<Map<String, Object>> fields(List<?> fields) {
        List<Map<String, Object>> rows = new ArrayList<>();
        if (fields != null) for (Object field : fields) rows.add(row(field, "id", "varId", "refType", "modelId", "fieldName", "fieldLabel", "scriptName", "fieldType", "defaultValue", "exampleValue", "validValues", "required", "recordResult"));
        return rows;
    }

    private Map<String, Object> row(Object bean, String... names) {
        Map<String, Object> result = new LinkedHashMap<>();
        var properties = new BeanWrapperImpl(bean);
        // Read only whitelisted properties: never serialize model bytes or function/source implementations just to filter them.
        for (String name : names) if (properties.isReadableProperty(name)) {
            Object value = properties.getPropertyValue(name);
            result.put(name, value != null && ("id".equals(name) || name.endsWith("Id")) ? String.valueOf(value) : value);
        }
        return result;
    }
}
