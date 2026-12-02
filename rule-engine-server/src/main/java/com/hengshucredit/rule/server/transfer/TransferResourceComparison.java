package com.hengshucredit.rule.server.transfer;

import com.hengshucredit.rule.server.service.ModelFileStore;

import com.alibaba.fastjson.JSON;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** 比较可迁移配置。仅去掉已知实体的归属/审计字段，业务 JSON 和外部引用 ID 必须保留。 */
final class TransferResourceComparison {
    private static final Set<String> METADATA = Set.of("id", "projectId", "scope", "projectCode", "projectName",
            "createTime", "updateTime", "createBy", "updateBy");
    private static final Set<String> JSON_FIELDS = Set.of("sourceConfig", "paramsJson", "modelConfig", "modelJson",
            "headerConfig", "queryConfig", "requestMapping", "responseMapping", "bodyTemplate", "authConfig",
            "authApiConfig", "asyncPollConfig", "asyncCallbackConfig", "conditionConfig", "executionConfig",
            "payloadCaptureConfig", "openApiConfigJson", "inputSchemaJson", "outputSchemaJson");

    private TransferResourceComparison() { }

    static void rebindApiBilling(Map<String,Object> config, long targetApi) {
        config.put("billingCode", "API_" + targetApi);
        if (config.get("description") instanceof String text)
            config.put("description", com.hengshucredit.rule.server.service.RuleBillingService.rebindApiBillingDescription(text, targetApi));
    }

    static void removeInactiveFunctionFields(Map<String, Object> config) {
        if ("SCRIPT".equals(config.get("implType"))) {
            config.remove("implClass"); config.remove("implMethod"); config.remove("implBeanName");
        } else if ("JAVA".equals(config.get("implType"))) {
            config.remove("implScript"); config.remove("implBeanName");
        } else if ("BEAN".equals(config.get("implType"))) {
            config.remove("implScript"); config.remove("implClass");
        }
    }

    static boolean sameVariableType(Map<String, Object> source, Map<String, Object> target) {
        Object type = source.get("varType");
        return type instanceof String text && !text.isBlank() && type.equals(target.get("varType"))
                && Objects.equals("CONSTANT".equals(source.get("varSource")), "CONSTANT".equals(target.get("varSource")));
    }

    static String conflict(TransferResourceType type, Map<String, Object> source, Map<String, Object> target,
                           String effectiveStatus) {
        if (!"ACTIVE".equals(effectiveStatus)) return "INACTIVE";
        if (type == TransferResourceType.VARIABLE && !sameVariableType(source, target)) return "TYPE_CONFLICT";
        // 凭据不进入迁移包，不能根据“已配置”标记断言两份凭据内容相同。
        if (configuredSecrets(source) || configuredSecrets(target)) return "ENVIRONMENT_REVIEW_REQUIRED";
        if (type == TransferResourceType.MODEL && (source.get("modelContent") == null || target.get("modelContent") == null)) return "CONFIG_CONFLICT";
        return CanonicalJson.write(normalize(type, source)).equals(CanonicalJson.write(normalize(type, target)))
                ? "IDENTICAL" : "CONFIG_CONFLICT";
    }

    static String conflict(TransferResourceType type, Map<String,Object> source, Map<String,Object> target, String status,
                           com.hengshucredit.rule.server.artifact.DecisionArtifactPackage.Component file) {
        if (type != TransferResourceType.MODEL || !TransferProjectUpdate.sameModelFile(target, file))
            return conflict(type, source, target, status);
        var left = new java.util.LinkedHashMap<>(source);
        var right = new java.util.LinkedHashMap<>(target);
        left.remove("_modelContentVersionId");
        right.remove("_modelContentVersionId");
        left.put("modelContent", "");
        right.put("modelContent", "");
        return conflict(type, left, right, status);
    }

    /** 现场连接切换会显式提供密码或鉴权内容；以治理写入使用的归一化和密文摘要核对。 */
    static String importConflict(TransferResourceType type, Map<String,Object> incoming, Map<String,Object> current,
                                 com.hengshucredit.rule.server.governance.ResourceSnapshot effective,
                                 com.hengshucredit.rule.server.governance.GovernedResourceAdapterRegistry adapters,
                                 com.hengshucredit.rule.server.artifact.DecisionArtifactPackage.Component file) {
        var fields = switch (type) {
            case DATABASE -> com.hengshucredit.rule.server.governance.CredentialChanges.DATABASE_FIELDS;
            case SFTP -> com.hengshucredit.rule.server.governance.CredentialChanges.SFTP_FIELDS;
            case EXTERNAL_DATASOURCE -> Set.of("authConfig");
            case EXTERNAL_API -> Set.of("headerConfig", "authApiConfig", "asyncCallbackConfig");
            default -> Set.<String>of();
        };
        boolean explicit = !fields.isEmpty() && (fields.stream().anyMatch(key -> incoming.get(key) != null
                && !incoming.get(key).toString().isBlank()) || incoming.get("clearCredentials") instanceof List<?> clear && !clear.isEmpty());
        if (!explicit || adapters == null || effective.secretPayloadCiphertext() == null)
            return conflict(type, incoming, current, effective.effectiveStatus(), file);
        var normalized = adapters.require(type.name()).normalizeDraft(new com.hengshucredit.rule.server.governance.ResourceSnapshot(
                CanonicalJson.write(incoming), effective.effectiveStatus(), effective.secretPayloadCiphertext(), effective.secretDigest()));
        if (effective.secretDigest() == null || !Objects.equals(effective.secretDigest(), normalized.secretDigest()))
            return "ENVIRONMENT_REVIEW_REQUIRED";
        var desired = CanonicalJson.readMap(normalized.snapshotJson());
        var target = new java.util.LinkedHashMap<>(current);
        if (!Objects.equals(desired.get("_secretConfigured"), target.get("_secretConfigured"))) return "ENVIRONMENT_REVIEW_REQUIRED";
        desired.remove("_secretConfigured");
        target.remove("_secretConfigured");
        return conflict(type, desired, target, effective.effectiveStatus());
    }

    static boolean reusable(TransferResourceType type, Map<String, Object> source, Map<String, Object> target,
                            String effectiveStatus) {
        return "ACTIVE".equals(effectiveStatus) && (type == TransferResourceType.VARIABLE
                ? sameVariableType(source, target) : "IDENTICAL".equals(conflict(type, source, target, effectiveStatus)));
    }

    private static boolean configuredSecrets(Map<String, Object> config) {
        return config.get("_secretConfigured") instanceof Map<?, ?> secrets && secrets.values().stream().anyMatch(Boolean.TRUE::equals);
    }

    private static final Set<String> REVIEW_TEXT = Set.of("projectCode","projectName","ruleCode","ruleName","modelCode","modelName","objectCode",
            "objectLabel","funcCode","funcName","varCode","varLabel","apiCode","apiName","datasourceCode","datasourceName","fieldName","fieldType",
            "varType","varSource","scope","modelType","modelFormat","modelDigest","returnType","dbType","status","implType","environment");

    static List<Map<String,Object>> reviewValues(TransferResourceType type,Map<String,Object> source,Map<String,Object> target) {
        var proposed=normalize(type,source);
        var current=normalize(type,target);
        var fields=new java.util.TreeSet<String>();
        fields.addAll(proposed.keySet());fields.addAll(current.keySet());
        var rows=new java.util.ArrayList<Map<String,Object>>();
        for(String field:fields) {
            if(field.startsWith("_transfer") || Objects.equals(proposed.get(field),current.get(field))) continue;
            rows.add(Map.of("field",field,"source",reviewValue(field,proposed.get(field)),"target",reviewValue(field,current.get(field))));
        }
        return rows;
    }

    private static String reviewValue(String key,Object value) {
        if(value==null) return "未配置";
        if(REVIEW_TEXT.contains(key) || value instanceof Boolean || value instanceof Number)
            return String.valueOf(value);
        // Complex definitions and connection details may include credentials. Show their comparison fingerprint.
        return "已配置 · " + com.hengshucredit.rule.server.artifact.Sha256Digests.text(CanonicalJson.write(value)).substring(0,12);
    }

    static List<String> differences(TransferResourceType type, Map<String,Object> from, Map<String,Object> to) {
        var left = normalize(type, from);
        var right = normalize(type, to);
        var keys = new java.util.TreeSet<>(left.keySet());
        keys.addAll(right.keySet());
        return keys.stream().filter(key -> left.containsKey(key) != right.containsKey(key)
                || !CanonicalJson.write(left.get(key)).equals(CanonicalJson.write(right.get(key)))).toList();
    }

    static Map<String, Object> normalize(TransferResourceType type, Map<String, Object> input) {
        Map<String, Object> config = TransferBundle.copyConfiguration(input);
        if (type == TransferResourceType.MODEL && config.get("modelContent") instanceof String content) {
            config.put("modelContent", ModelFileStore.contentDigest(content));
        }
        for (String marker:List.of("_transferOriginScope","_transferPreserveGlobal","_transferProtectedGlobal","_transferGlobalDestination","_transferNewGlobalProject"))
            config.remove(marker);
        config.remove("_transferSourceModelVersion");
        config.remove("_transferSourceGovernedSnapshot");
        config.remove("_transferSourceRuleBinding");
        config.remove("_transferSourceFunctionVersion");
        // 内置来源由目标环境持久化，不属于可覆盖的业务配置。
        if (type == TransferResourceType.FUNCTION || type == TransferResourceType.DATA_OBJECT || type == TransferResourceType.VARIABLE)
            config.remove("builtIn");
        entity(config);
        switch (type) {
            case FUNCTION -> removeInactiveFunctionFields(config);
            case VARIABLE -> children(config.get("options"), "variableId");
            case DATA_OBJECT -> {
                TransferObjectFieldIndex index = TransferObjectFieldIndex.of(config);
                if (config.get("fields") instanceof List<?>) {
                    List<Map<String, Object>> fields = index.sortedFields();
                    for (Map<String, Object> field : fields) {
                        Object parent = field.get("parentFieldId");
                        if (parent != null) field.put("parentFieldId", index.path(Long.valueOf(String.valueOf(parent))));
                        children(field.get("options"), "fieldId");
                    }
                    children(fields, "objectId");
                    config.put("fields", fields);
                }
            }
            case EXTERNAL_API -> normalizeJsonField(config, "billingCondition");
            case BILLING_CONFIG -> {
                if (input.get("unitPrice") instanceof Number price)
                    config.put("unitPrice", new java.math.BigDecimal(price.toString()).stripTrailingZeros());
            }
            case MODEL -> {
                config.remove("currentVersion"); config.remove("publishedVersion"); config.remove("businessVersion");
                children(config.get("inputFields"), "modelId", "sourceOperand", "defaultOperand");
                children(config.get("outputFields"), "modelId", "targetOperand", "transformOperand");
            }
            case EXPERIMENT -> { config.remove("currentVersion"); children(config.get("groups"), "experimentId"); }
            case RULE -> {
                config.remove("currentVersion"); config.remove("publishedVersion");
                Map<String, Object> content = object(config.get("content"));
                entity(content); content.remove("definitionId"); content.remove("compileTime"); content.remove("compileMessage");
                children(config.get("inputFieldsJson"), "definitionId");
                children(config.get("outputFieldsJson"), "definitionId");
            }
            default -> { }
        }
        return config;
    }

    private static void entity(Map<String, Object> value) {
        METADATA.forEach(value::remove);
        for (String key : JSON_FIELDS) normalizeJsonField(value, key);
    }

    private static void normalizeJsonField(Map<String, Object> value, String key) {
        if (value.get(key) instanceof String text) {
            try {
                Object parsed = JSON.parse(text);
                if (parsed instanceof Map || parsed instanceof List) value.put(key, parsed);
            } catch (RuntimeException ignored) { /* 非 JSON 模板保留原文参与比较。 */ }
        }
    }

    private static void children(Object value, String ownerKey, String... jsonFields) {
        if (!(value instanceof List<?> items)) return;
        for (Object child : items) {
            Map<String, Object> map = object(child);
            entity(map);
            map.remove(ownerKey);
            for (String key : jsonFields) normalizeJsonField(map,key);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(Object value) {
        return value instanceof Map<?, ?> ? (Map<String, Object>) value : new HashMap<>();
    }
}
