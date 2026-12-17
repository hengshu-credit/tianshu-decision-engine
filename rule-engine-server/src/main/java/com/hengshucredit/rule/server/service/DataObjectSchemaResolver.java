package com.hengshucredit.rule.server.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.hengshucredit.rule.model.dto.RuleValidationIssue;
import com.hengshucredit.rule.model.entity.RuleDataObject;
import com.hengshucredit.rule.model.entity.RuleDataObjectField;
import com.hengshucredit.rule.server.mapper.RuleDataObjectFieldMapper;
import com.hengshucredit.rule.server.mapper.RuleDataObjectMapper;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** 从数据对象字段和嵌套引用生成输入输出结构，供字段分析和契约校验使用。 */
@Service
public class DataObjectSchemaResolver {

    private final RuleDataObjectMapper objectMapper;
    private final RuleDataObjectFieldMapper fieldMapper;

    /**
     * 初始化数据对象结构所需的协作组件。
     *
     * @param objectMapper 数据对象数据访问接口
     * @param fieldMapper 数据对象字段数据访问接口
     */
    public DataObjectSchemaResolver(RuleDataObjectMapper objectMapper,
                                    RuleDataObjectFieldMapper fieldMapper) {
        this.objectMapper = objectMapper;
        this.fieldMapper = fieldMapper;
    }

    /**
     * 解析整个数据对象的根结构。调用入口见 {@code RuleFieldAnalyzer.dataObjectShape}。
     *
     * @param objectId 数据对象主键
     * @param projectId 业务所属项目的主键
     * @return 字段结构、叶子类型和诊断信息
     */
    public ShapeResult resolveRoot(Long objectId, Long projectId) {
        List<RuleValidationIssue> diagnostics = new ArrayList<>();
        ResolutionContext context = new ResolutionContext(projectId, diagnostics);
        Set<String> visiting = new LinkedHashSet<>();
        List<RuleDataObjectField> roots = context.referencedRootFields(objectId, visiting);
        NodeShape shape = roots.isEmpty() ? openFor("OBJECT") : objectFromFields(roots, context, visiting);
        return new ShapeResult(shape.schema, diagnostics, shape.leafTypes);
    }

    /**
     * 解析指定字段及其下级属性。调用入口见 {@code objectFromFields}。
     *
     * @param fieldId 字段记录主键
     * @param projectId 业务所属项目的主键
     * @return 字段结构、叶子类型和诊断信息
     */
    public ShapeResult resolveField(Long fieldId, Long projectId) {
        List<RuleValidationIssue> diagnostics = new ArrayList<>();
        if (fieldId == null) {
            diagnostics.add(RuleValidationIssue.error(
                    "REFERENCE_NOT_FOUND", "$", "数据对象字段 ID 不能为空"));
            return new ShapeResult(Collections.emptyMap(), diagnostics, Collections.emptyMap());
        }
        RuleDataObjectField field = fieldMapper.selectById(fieldId);
        if (field == null) {
            diagnostics.add(RuleValidationIssue.error(
                    "REFERENCE_NOT_FOUND", "$.field." + fieldId, "数据对象字段不存在"));
            return new ShapeResult(Collections.emptyMap(), diagnostics, Collections.emptyMap());
        }
        if (!active(field.getStatus()) || !available(
                field.getScope(), field.getProjectId(), projectId)) {
            diagnostics.add(RuleValidationIssue.error(
                    "REFERENCE_TYPE_MISMATCH", "$.field." + fieldId,
                    "数据对象字段状态或项目范围不匹配"));
            return new ShapeResult(Collections.emptyMap(), diagnostics, Collections.emptyMap());
        }

        ResolutionContext context = new ResolutionContext(projectId, diagnostics);
        if (field.getObjectId() != null
                && context.object(field.getObjectId()) == null) {
            return new ShapeResult(
                    Collections.emptyMap(), diagnostics, Collections.emptyMap());
        }
        NodeShape shape = resolveField(field, context, new LinkedHashSet<>());
        return new ShapeResult(shape.schema, diagnostics, shape.leafTypes);
    }

    /**
     * 解析指定字段及其下级属性。供 {@code objectFromFields} 使用。
     *
     * @param field 数据对象的字段定义
     * @param context 解析上下文
     * @param visiting 当前递归展开的对象标识，用于识别循环引用
     * @return 字段结构、叶子类型和诊断信息
     */
    private NodeShape resolveField(RuleDataObjectField field,
                                   ResolutionContext context,
                                   Set<String> visiting) {
        String fieldKey = "FIELD:" + field.getId();
        if (!visiting.add(fieldKey)) {
            context.cycle(fieldKey);
            return openFor(field.getVarType());
        }
        try {
            String type = normalizedType(field.getVarType());
            if ("OBJECT".equals(type) || "MAP".equals(type)) {
                return resolveObject(field, context, visiting);
            }
            if ("LIST".equals(type) || "ARRAY".equals(type) || "SET".equals(type)) {
                return resolveList(field, context, visiting);
            }
            Map<String, String> leafTypes = new LinkedHashMap<>();
            leafTypes.put("", type);
            return new NodeShape(property(type), leafTypes);
        } finally {
            visiting.remove(fieldKey);
        }
    }

    /**
     * 递归展开子对象并跟踪当前访问路径。供 {@code resolveField} 使用。
     *
     * @param field 数据对象的字段定义
     * @param context 解析上下文
     * @param visiting 当前递归展开的对象标识，用于识别循环引用
     * @return 节点结构
     */
    private NodeShape resolveObject(RuleDataObjectField field,
                                    ResolutionContext context,
                                    Set<String> visiting) {
        List<RuleDataObjectField> inlineFields = context.inlineChildren(field.getId());
        List<RuleDataObjectField> referencedFields =
                context.referencedRootFields(field.getRefObjectId(), visiting);
        List<RuleDataObjectField> fields =
                mergeByStableId(inlineFields, referencedFields);
        if (fields.isEmpty()) {
            context.incomplete(field, "对象字段缺少可由稳定 ID 证明的子字段");
            Map<String, Object> schema = property("OBJECT");
            schema.put("additionalProperties", true);
            return new NodeShape(schema, Collections.emptyMap());
        }
        return objectFromFields(fields, context, visiting);
    }

    /**
     * 推导集合元素及嵌套字段的结构。供 {@code resolveField} 使用。
     *
     * @param field 数据对象的字段定义
     * @param context 解析上下文
     * @param visiting 当前递归展开的对象标识，用于识别循环引用
     * @return 节点结构
     */
    private NodeShape resolveList(RuleDataObjectField field,
                                  ResolutionContext context,
                                  Set<String> visiting) {
        Map<String, Object> schema = property("LIST");
        List<RuleDataObjectField> inlineFields = context.inlineChildren(field.getId());
        List<RuleDataObjectField> referencedFields =
                context.referencedRootFields(field.getRefObjectId(), visiting);
        List<RuleDataObjectField> objectFields =
                mergeByStableId(inlineFields, referencedFields);
        if (!objectFields.isEmpty()) {
            NodeShape items = objectFromFields(objectFields, context, visiting);
            schema.put("items", items.schema);
            Map<String, String> leafTypes = new LinkedHashMap<>();
            for (Map.Entry<String, String> entry : items.leafTypes.entrySet()) {
                leafTypes.put(prefixListItem(entry.getKey()), entry.getValue());
            }
            return new NodeShape(schema, leafTypes);
        }

        String genericType = normalizedType(field.getGenericType());
        if (genericType != null
                && !"OBJECT".equals(genericType) && !"MAP".equals(genericType)) {
            schema.put("items", property(genericType));
            return new NodeShape(schema, Collections.singletonMap("[]", genericType));
        }

        context.incomplete(field, "列表字段缺少可由稳定 ID 证明的元素结构");
        schema.put("items", Collections.emptyMap());
        return new NodeShape(schema, Collections.emptyMap());
    }

    /**
     * 按字段元数据构造对象属性表。供 {@code resolveList} 使用。
     *
     * @param fields 数据对象字段集合
     * @param context 解析上下文
     * @param visiting 当前递归展开的对象标识，用于识别循环引用
     * @return 节点结构
     */
    private NodeShape objectFromFields(List<RuleDataObjectField> fields,
                                       ResolutionContext context,
                                       Set<String> visiting) {
        Map<String, Object> properties = new LinkedHashMap<>();
        Map<String, Long> propertyIds = new LinkedHashMap<>();
        Map<String, String> leafTypes = new LinkedHashMap<>();
        for (RuleDataObjectField child : fields) {
            String propertyName = fieldName(child);
            if (propertyName == null || child.getId() == null) {
                context.incomplete(child, "对象子字段缺少稳定 ID 或脚本字段名");
                continue;
            }
            Long existingId = propertyIds.get(propertyName);
            if (existingId != null && !existingId.equals(child.getId())) {
                context.conflict(child, propertyName, existingId);
                continue;
            }
            if (existingId != null) {
                continue;
            }
            NodeShape childShape = resolveField(child, context, visiting);
            properties.put(propertyName, childShape.schema);
            propertyIds.put(propertyName, child.getId());
            appendLeaves(leafTypes, propertyName, childShape.leafTypes);
        }
        Map<String, Object> schema = property("OBJECT");
        schema.put("properties", properties);
        schema.put("additionalProperties", false);
        return new NodeShape(schema, leafTypes);
    }

    /**
     * 按字段主键合并来自不同路径的结构定义。供 {@code resolveList} 使用。
     *
     * @param inlineFields 内联字段
     * @param referencedFields 被引用的字段
     * @return 数据对象字段列表
     */
    private List<RuleDataObjectField> mergeByStableId(
            List<RuleDataObjectField> inlineFields,
            List<RuleDataObjectField> referencedFields) {
        Map<Long, RuleDataObjectField> fieldsById = new LinkedHashMap<>();
        for (RuleDataObjectField field : inlineFields) {
            if (field != null && field.getId() != null) {
                fieldsById.putIfAbsent(field.getId(), field);
            }
        }
        for (RuleDataObjectField field : referencedFields) {
            if (field != null && field.getId() != null) {
                fieldsById.putIfAbsent(field.getId(), field);
            }
        }
        return new ArrayList<>(fieldsById.values());
    }

    /**
     * 递归追加可访问的叶子字段。供 {@code objectFromFields} 使用。
     *
     * @param target 接收写入结果的目标对象
     * @param propertyName 属性名称
     * @param childLeaves 子级叶子节点
     */
    private void appendLeaves(Map<String, String> target,
                              String propertyName,
                              Map<String, String> childLeaves) {
        for (Map.Entry<String, String> entry : childLeaves.entrySet()) {
            String childPath = entry.getKey();
            String path;
            if (childPath == null || childPath.isEmpty()) {
                path = propertyName;
            } else if (childPath.startsWith("[]")) {
                path = propertyName + childPath;
            } else {
                path = propertyName + "." + childPath;
            }
            target.putIfAbsent(path, entry.getValue());
        }
    }

    /**
     * 给集合元素的叶子字段增加上层路径。供 {@code resolveList} 使用。
     *
     * @param path 需要定位的路径
     * @return 带集合元素前缀的路径
     */
    private String prefixListItem(String path) {
        return path == null || path.isEmpty() ? "[]" : "[]." + path;
    }

    /**
     * 为没有明细的复合类型生成开放结构。供 {@code resolveRoot} 使用。
     *
     * @param fieldType 字段类型
     * @return 节点结构
     */
    private NodeShape openFor(String fieldType) {
        String type = normalizedType(fieldType);
        if ("LIST".equals(type) || "ARRAY".equals(type) || "SET".equals(type)) {
            Map<String, Object> schema = property("LIST");
            schema.put("items", Collections.emptyMap());
            return new NodeShape(schema, Collections.emptyMap());
        }
        Map<String, Object> schema = property("OBJECT");
        schema.put("additionalProperties", true);
        return new NodeShape(schema, Collections.emptyMap());
    }

    /**
     * 将字段定义转换为单个属性的描述。供 {@code openFor} 使用。
     *
     * @param rawType 原始类型
     * @return 包含{@code type}、{@code format}字段的映射
     */
    private Map<String, Object> property(String rawType) {
        String ruleType = normalizedType(rawType);
        if (ruleType == null) {
            ruleType = "OBJECT";
        }
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", switch (ruleType) {
            case "INTEGER", "LONG", "SHORT", "BYTE" -> "integer";
            case "NUMBER", "DOUBLE", "FLOAT", "DECIMAL", "BIGDECIMAL" -> "number";
            case "BOOLEAN", "BOOL" -> "boolean";
            case "LIST", "ARRAY", "SET" -> "array";
            case "OBJECT", "MAP" -> "object";
            default -> "string";
        });
        if ("DATE".equals(ruleType)) {
            schema.put("format", "date");
        } else if ("DATETIME".equals(ruleType) || "LOCALDATETIME".equals(ruleType)) {
            schema.put("format", "date-time");
        }
        schema.put("x-rule-type", ruleType);
        return schema;
    }

    /**
     * 取得结构中使用的原始字段名。供 {@code objectFromFields} 使用。
     *
     * @param field 数据对象的字段定义
     * @return 结构中使用的原始字段名，无可用值时返回 null
     */
    private String fieldName(RuleDataObjectField field) {
        if (field == null) {
            return null;
        }
        String scriptName = trimToNull(field.getScriptName());
        String name = scriptName != null ? scriptName : trimToNull(field.getVarCode());
        if (name == null) return null;
        // 导入保存对象内相对路径；嵌套 JSON Schema 的 properties 只使用当前一级属性名。
        return name.substring(name.lastIndexOf('.') + 1);
    }

    /**
     * 对齐字段类型的表示方式。供 {@code openFor} 使用。
     *
     * @param type 用于选择处理分支的类型
     * @return 规范化后的类型
     */
    private String normalizedType(String type) {
        String value = trimToNull(type);
        return value == null ? null : value.toUpperCase(Locale.ROOT);
    }

    /**
     * 去掉首尾空白，空字符串按缺失值处理。
     *
     * @param value 待检查的文本，可为 null
     * @return 去除首尾空白的文本，空白值返回null
     */
    private String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /**
     * 判断数据对象结构是否生效。供 {@code object} 使用。
     *
     * @param status 状态值
     * @return 数据对象结构是否生效
     */
    private boolean active(Integer status) {
        return Integer.valueOf(1).equals(status);
    }

    /**
     * 判断数据对象结构是否可用。供 {@code object} 使用。
     *
     * @param scope 业务作用域
     * @param resourceProjectId 资源项目主键
     * @param projectId 业务所属项目的主键
     * @return 数据对象结构是否可用
     */
    private boolean available(String scope, Long resourceProjectId, Long projectId) {
        return RuleVariableService.SCOPE_GLOBAL.equalsIgnoreCase(
                scope == null ? "" : scope.trim())
                || projectId == null
                || Objects.equals(resourceProjectId, projectId);
    }

    /** 数据对象结构使用的解析上下文。 */
    private final class ResolutionContext {

        private final Long projectId;
        private final List<RuleValidationIssue> diagnostics;
        private final Map<Long, RuleDataObject> objects = new LinkedHashMap<>();
        private final Set<Long> missingObjects = new LinkedHashSet<>();
        private final Map<Long, List<RuleDataObjectField>> inlineFields =
                new LinkedHashMap<>();
        private final Map<Long, List<RuleDataObjectField>> objectFields =
                new LinkedHashMap<>();
        private final Set<String> diagnosticKeys = new LinkedHashSet<>();

        /**
         * 构造解析上下文，供数据对象结构使用。
         *
         * @param projectId 业务所属项目的主键
         * @param diagnostics 规则校验问题集合
         */
        private ResolutionContext(Long projectId,
                                  List<RuleValidationIssue> diagnostics) {
            this.projectId = projectId;
            this.diagnostics = diagnostics;
        }

        /**
         * 收集当前字段下内联定义的子字段。
         *
         * @param fieldId 字段记录主键
         * @return 数据对象字段列表
         */
        private List<RuleDataObjectField> inlineChildren(Long fieldId) {
            if (fieldId == null) {
                return Collections.emptyList();
            }
            return inlineFields.computeIfAbsent(fieldId, id -> {
                List<RuleDataObjectField> selected = fieldMapper.selectList(
                        new LambdaQueryWrapper<RuleDataObjectField>()
                                .eq(RuleDataObjectField::getParentFieldId, id)
                                .eq(RuleDataObjectField::getStatus, 1)
                                .orderByAsc(RuleDataObjectField::getSortOrder)
                                .orderByAsc(RuleDataObjectField::getId));
                List<RuleDataObjectField> result = new ArrayList<>();
                for (RuleDataObjectField field : selected == null
                        ? Collections.<RuleDataObjectField>emptyList() : selected) {
                    if (Objects.equals(field.getParentFieldId(), id)
                            && active(field.getStatus())
                            && available(field.getScope(), field.getProjectId(), projectId)) {
                        result.add(field);
                    }
                }
                return result;
            });
        }

        /**
         * 读取被引用对象的根字段。
         *
         * @param objectId 数据对象主键
         * @param visiting 当前递归展开的对象标识，用于识别循环引用
         * @return 数据对象字段列表
         */
        private List<RuleDataObjectField> referencedRootFields(
                Long objectId, Set<String> visiting) {
            if (objectId == null) {
                return Collections.emptyList();
            }
            String objectKey = "OBJECT:" + objectId;
            if (!visiting.add(objectKey)) {
                cycle(objectKey);
                return Collections.emptyList();
            }
            try {
                RuleDataObject object = object(objectId);
                if (object == null) {
                    return Collections.emptyList();
                }
                List<RuleDataObjectField> selected =
                        objectFields.computeIfAbsent(objectId, id -> {
                            List<RuleDataObjectField> values = fieldMapper.selectList(
                                    new LambdaQueryWrapper<RuleDataObjectField>()
                                            .eq(RuleDataObjectField::getObjectId, id)
                                            .eq(RuleDataObjectField::getStatus, 1)
                                            .orderByAsc(RuleDataObjectField::getSortOrder)
                                            .orderByAsc(RuleDataObjectField::getId));
                            List<RuleDataObjectField> result = new ArrayList<>();
                            for (RuleDataObjectField field : values == null
                                    ? Collections.<RuleDataObjectField>emptyList() : values) {
                                if (Objects.equals(field.getObjectId(), id)
                                        && active(field.getStatus())
                                        && available(field.getScope(), field.getProjectId(), projectId)) {
                                    result.add(field);
                                }
                            }
                            return result;
                        });
                List<RuleDataObjectField> roots = new ArrayList<>();
                for (RuleDataObjectField field : selected) {
                    if (field.getParentFieldId() == null) {
                        roots.add(field);
                    }
                }
                return roots;
            } finally {
                visiting.remove(objectKey);
            }
        }

        /**
         * 将输入解析为对象结构。
         *
         * @param objectId 数据对象主键
         * @return 数据对象，无可用值时返回 null
         */
        private RuleDataObject object(Long objectId) {
            if (objects.containsKey(objectId)) {
                return objects.get(objectId);
            }
            if (missingObjects.contains(objectId)) {
                return null;
            }
            RuleDataObject object = objectMapper.selectById(objectId);
            if (object == null) {
                missingObjects.add(objectId);
                addDiagnostic("REFERENCE_NOT_FOUND|OBJECT:" + objectId,
                        RuleValidationIssue.error(
                                "REFERENCE_NOT_FOUND", "$.object." + objectId,
                                "引用数据对象不存在"));
                return null;
            }
            if (!active(object.getStatus())
                    || !available(object.getScope(), object.getProjectId(), projectId)) {
                missingObjects.add(objectId);
                addDiagnostic("REFERENCE_TYPE_MISMATCH|OBJECT:" + objectId,
                        RuleValidationIssue.error(
                                "REFERENCE_TYPE_MISMATCH", "$.object." + objectId,
                                "引用数据对象状态或项目范围不匹配"));
                return null;
            }
            objects.put(objectId, object);
            return object;
        }

        /**
         * 生成结构信息不足的诊断。
         *
         * @param field 数据对象的字段定义
         * @param message 返回或记录的提示信息
         */
        private void incomplete(RuleDataObjectField field, String message) {
            Long fieldId = field == null ? null : field.getId();
            addDiagnostic("OBJECT_SHAPE_INCOMPLETE|FIELD:" + fieldId,
                    RuleValidationIssue.warning(
                            "OBJECT_SHAPE_INCOMPLETE",
                            "$.field." + fieldId, message));
        }

        /**
         * 收集相同字段路径存在冲突的结构诊断。
         *
         * @param field 数据对象的字段定义
         * @param propertyName 属性名称
         * @param existingId 现有主键
         */
        private void conflict(RuleDataObjectField field,
                              String propertyName,
                              Long existingId) {
            addDiagnostic("OBJECT_SHAPE_CONFLICT|" + propertyName + "|"
                            + existingId + "|" + field.getId(),
                    RuleValidationIssue.error(
                            "OBJECT_SHAPE_CONFLICT",
                            "$.field." + field.getId(),
                            "同名对象属性对应不同稳定字段 ID: " + propertyName));
        }

        /**
         * 记录递归引用导致的结构循环。
         *
         * @param key 查找或写入时使用的键
         */
        private void cycle(String key) {
            addDiagnostic("DEPENDENCY_CYCLE|" + key,
                    RuleValidationIssue.error(
                            "DEPENDENCY_CYCLE", "$." + key,
                            "数据对象字段依赖形成循环"));
        }

        /**
         * 将问题及其字段位置加入解析结果。
         *
         * @param key 查找或写入时使用的键
         * @param issue 问题
         */
        private void addDiagnostic(String key, RuleValidationIssue issue) {
            if (diagnosticKeys.add(key)) {
                diagnostics.add(issue);
            }
        }
    }

    /** 数据对象结构使用的节点结构。 */
    private static final class NodeShape {

        private final Map<String, Object> schema;
        private final Map<String, String> leafTypes;

        /**
         * 构造节点结构，供数据对象结构使用。
         *
         * @param schema 字段结构描述
         * @param leafTypes 叶子类型
         */
        private NodeShape(Map<String, Object> schema,
                          Map<String, String> leafTypes) {
            this.schema = schema;
            this.leafTypes = leafTypes;
        }
    }

    /** 数据对象结构使用的结构解析结果。 */
    public static final class ShapeResult {

        private final Map<String, Object> schema;
        private final List<RuleValidationIssue> diagnostics;
        private final Map<String, String> leafTypesByPath;

        /**
         * 构造结构解析结果，供数据对象结构使用。
         *
         * @param schema 字段结构描述
         * @param diagnostics 规则校验问题集合
         * @param leafTypesByPath 叶子类型按路径
         */
        public ShapeResult(Map<String, Object> schema,
                           List<RuleValidationIssue> diagnostics,
                           Map<String, String> leafTypesByPath) {
            this.schema = deepCopySchema(schema);
            this.diagnostics = List.copyOf(diagnostics);
            this.leafTypesByPath = Collections.unmodifiableMap(
                    new LinkedHashMap<>(leafTypesByPath));
        }

        /**
         * 读取结构。
         *
         * @return 字段结构描述
         */
        public Map<String, Object> getSchema() {
            return deepCopySchema(schema);
        }

        /**
         * 读取诊断信息。
         *
         * @return 字段或配置诊断信息
         */
        public List<RuleValidationIssue> getDiagnostics() {
            return diagnostics;
        }

        /**
         * 读取叶子类型按路径。
         *
         * @return 字段路径到叶子类型的映射
         */
        public Map<String, String> getLeafTypesByPath() {
            return leafTypesByPath;
        }
    }

    /**
     * 复制嵌套属性的值。供 {@code deepCopySchema} 使用。
     *
     * @param <T> 调用方约定的返回值类型
     * @param value 待处理的原值
     * @return 回调或转换方法产生的值
     */
    @SuppressWarnings("unchecked")
    private static <T> T deepCopyValue(T value) {
        if (value instanceof Map) {
            Map<Object, Object> copy = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
                copy.put(entry.getKey(), deepCopyValue(entry.getValue()));
            }
            return (T) copy;
        }
        if (value instanceof List) {
            List<Object> copy = new ArrayList<>();
            for (Object item : (List<?>) value) {
                copy.add(deepCopyValue(item));
            }
            return (T) copy;
        }
        return value;
    }

    /**
     * 复制结构描述以便单独调整子属性。供 {@code ShapeResult} 使用。
     *
     * @param schema 字段结构描述
     * @return 互不共享嵌套属性的结构副本
     */
    private static Map<String, Object> deepCopySchema(Map<String, Object> schema) {
        if (schema == null || schema.isEmpty()) {
            return new LinkedHashMap<>();
        }
        return deepCopyValue(schema);
    }
}
