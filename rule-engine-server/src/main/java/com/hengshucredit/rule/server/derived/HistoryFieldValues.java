package com.hengshucredit.rule.server.derived;

import com.hengshucredit.rule.model.entity.RuleVariable;
import com.hengshucredit.rule.server.artifact.ArtifactRuntimeSnapshotService;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 字段 ID 快照，不以编码作为跨进件的关联键。列表内叶子读取为多值集合。 */
public final class HistoryFieldValues {
    /** 只提供稳定字段路径和取值的静态转换方法。 */
    private HistoryFieldValues() { }

    /**
     * 按路径是否存在判断，显式空值或空父对象均视作已赋值。
     *
     * @param values 本次执行上下文中的实际值
     * @param path 读取字段使用的脚本路径
     * @return 当前上下文是否已经提供此路径
     */
    public static boolean present(Map<String, Object> values, String path) {
        if (values == null || path == null) return false;
        if (values.containsKey(path)) return true;
        Object current = values;
        for (String part : path.split("\\.")) {
            if (!(current instanceof Map<?, ?> map) || !map.containsKey(part)) return false;
            current = map.get(part);
            if (current == null) return true;
        }
        return true;
    }

    /**
     * 处理引用别名后优先使用本次已经赋值的对象字段路径。
     *
     * @param resolved 待就地修正的路径表
     * @param objectPaths 未解析别名前的对象路径
     * @param values 本次执行上下文中的实际值
     */
    public static void preferAssignedObjectPaths(Map<String, String> resolved,
            Map<String, String> objectPaths, Map<String, Object> values) {
        objectPaths.forEach((key, path) -> {
            if (key.startsWith("DATA_OBJECT:") && present(values, path)) resolved.put(key, path);
        });
    }

    /**
     * 通过每个路径读取执行值，跳过空值并保留稳定字段键。
     *
     * @param paths 字段类型与主键到执行路径的映射
     * @param values 本次执行上下文中的实际值
     * @return 适合构造进件数据的非空字段映射
     */
    public static Map<String, Object> snapshot(Map<String, String> paths, Map<String, Object> values) {
        Map<String, Object> result = new LinkedHashMap<>();
        paths.forEach((key, path) -> {
            Object value = read(values, path);
            if (value != null) result.put(key, value);
        });
        return result;
    }

    /**
     * 优先读取与完整路径同名的键，否则逐层解析对象或列表。
     *
     * @param values 本次执行上下文中的实际值
     * @param path 读取字段使用的脚本路径
     * @return 路径对应的值或多值列表，未命中时为空
     */
    public static Object read(Object values, String path) {
        if (path == null || path.isBlank()) return null;
        if (values instanceof Map<?, ?> map && map.containsKey(path)) return map.get(path);
        return read(values, path.replace("[]", "").split("\\."), 0);
    }

    /**
     * 递归读取路径，数字段定位列表元素，普通字段对列表逐项取值并合并。
     *
     * @param node 当前遍历的值
     * @param path 分段后的路径
     * @param index 下一段路径下标
     * @return 本层命中的单值或合并后的列表
     */
    private static Object read(Object node, String[] path, int index) {
        if (index == path.length) return node;
        if (node instanceof Map<?, ?> map) return read(map.get(path[index]), path, index + 1);
        if (node instanceof List<?> list) {
            if (path[index].matches("[0-9]+")) {
                int position = Integer.parseInt(path[index]);
                return position < list.size() ? read(list.get(position), path, index + 1) : null;
            }
            List<Object> values = new ArrayList<>();
            for (Object item : list) {
                Object value = read(item, path, index);
                if (value instanceof List<?> nested) values.addAll(nested);
                else if (value != null) values.add(value);
            }
            return values;
        }
        return null;
    }

    /**
     * 从制品中汇集变量、对象、子规则和模型出参的读取位置，再应用字段绑定。
     *
     * @param snapshot 执行时使用的冻结依赖
     * @return 与冻结身份一致的字段路径表
     */
    public static Map<String, String> frozenPaths(ArtifactRuntimeSnapshotService.RuntimeSnapshot snapshot) {
        Map<String, String> paths = new LinkedHashMap<>(snapshot.getReferencePaths());
        for (RuleVariable variable : snapshot.getVariables()) {
            paths.put(("CONSTANT".equals(variable.getVarSource()) ? "CONSTANT:" : "VARIABLE:") + variable.getId(),
                    first(variable.getScriptName(), variable.getVarCode()));
        }
        snapshot.getInputFields().forEach(field -> put(paths, field.getRefType(), field.getVarId(), first(field.getScriptName(), field.getFieldName())));
        snapshot.getOutputFields().forEach(field -> put(paths, field.getRefType(), field.getVarId(), first(field.getScriptName(), field.getFieldName())));
        snapshot.getNestedRules().forEach(rule -> {
            rule.getInputFields().forEach(field -> put(paths, field.getRefType(), field.getVarId(), first(field.getScriptName(), field.getFieldName())));
            rule.getOutputFields().forEach(field -> put(paths, field.getRefType(), field.getVarId(), first(field.getScriptName(), field.getFieldName())));
        });
        snapshot.getDataObjectFields().forEach(field -> put(paths, "DATA_OBJECT", field.getId(), first(field.getScriptName(), field.getVarCode())));
        snapshot.getModels().forEach(model -> {
            if (model.getOutputFields() != null) model.getOutputFields().forEach(field -> put(paths, "MODEL_OUTPUT", field.getId(),
                    model.getModelCode() + "." + first(field.getFieldName(), field.getFeatureName())));
        });
        applyAliases(paths, snapshot.getDataObjectFields());
        return paths;
    }

    /**
     * 按字段与父级的实际引用更新对象别名，不改原始变量名。
     *
     * @param paths 字段类型与主键到执行路径的映射
     * @param fields 参与别名解析的对象字段
     */
    public static void applyAliases(Map<String, String> paths, List<com.hengshucredit.rule.model.entity.RuleDataObjectField> fields) {
        Map<String, String> original = new LinkedHashMap<>(paths);
        Map<Long, com.hengshucredit.rule.model.entity.RuleDataObjectField> byId = new LinkedHashMap<>();
        fields.forEach(field -> byId.put(field.getId(), field));
        for (var field : fields) {
            String path = aliasPath(field, original, byId, new java.util.HashSet<>());
            if (path != null) paths.put("DATA_OBJECT:" + field.getId(), path);
        }
    }

    /**
     * 递归寻找变量或常量的读取位置，继承父级别名时保留原相对路径，检测到环时拒绝。
     *
     * @param field 当前对象字段
     * @param original 未替换别名前的路径
     * @param fields 按主键索引的对象字段
     * @param visited 当前路径已访问的字段主键
     * @return 该对象字段的实际取值路径
     */
    private static String aliasPath(com.hengshucredit.rule.model.entity.RuleDataObjectField field,
            Map<String, String> original, Map<Long, com.hengshucredit.rule.model.entity.RuleDataObjectField> fields,
            java.util.Set<Long> visited) {
        if (!visited.add(field.getId())) throw new IllegalArgumentException("数据对象字段父级存在循环");
        if (field.referencesValue()) {
            String variable = original.get("VARIABLE:" + field.getRefVariableId());
            if (variable == null) variable = original.get("CONSTANT:" + field.getRefVariableId());
            if (variable != null) return variable;
        }
        String path = original.get("DATA_OBJECT:" + field.getId());
        var parent = fields.get(field.getParentFieldId());
        if (parent != null) {
            String previousParent = original.get("DATA_OBJECT:" + parent.getId());
            String resolvedParent = aliasPath(parent, original, fields, visited);
            if (path != null && previousParent != null && resolvedParent != null && path.startsWith(previousParent + ".")) {
                return resolvedParent + path.substring(previousParent.length());
            }
        }
        return path;
    }

    /**
     * 类型、主键和路径齐备时补充缺失映射，保留已有路径。
     *
     * @param paths 字段类型与主键到执行路径的映射
     * @param type 资源引用类型
     * @param id 资源主键
     * @param path 读取字段使用的脚本路径
     */
    private static void put(Map<String, String> paths, String type, Long id, String path) {
        if (type != null && id != null && path != null) paths.putIfAbsent(type + ":" + id, path);
    }

    /**
     * 在脚本名和原字段名间按优先级选取路径片段。
     *
     * @param first 首选名称
     * @param second 后备名称
     * @return 首项非空白时取首项，否则取后备值
     */
    private static String first(String first, String second) {
        return first == null || first.isBlank() ? second : first;
    }
}
