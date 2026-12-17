package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.model.entity.RuleDataObjectField;
import java.util.ArrayDeque;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

/** 组合数据对象根路径与字段名，兼容历史模型中已经带有对象前缀的路径。 */
public final class DataObjectScriptPath {
    /** 仅提供静态操作，禁止外部实例化。 */
    private DataObjectScriptPath() {}

    /**
     * 按主键索引对象字段，供后续定位父节点。调用入口见 {@code ResourceVersionService.fields}。
     *
     * @param fields 数据对象字段集合
     * @return 以字段主键为键的索引
     */
    public static Map<Long, RuleDataObjectField> index(Collection<RuleDataObjectField> fields) {
        Map<Long, RuleDataObjectField> result = new HashMap<>();
        for (var field : fields) result.put(field.getId(), field);
        return result;
    }

    /**
     * 将根对象、父字段及叶子路径组合为脚本实际访问路径。调用入口见 {@code ResourceVersionService.fields}。
     *
     * @param root 遍历的根节点
     * @param leaf 叶子
     * @param parentById 将输入转换为目标值的函数
     * @return 可直接从当前对象读取的脚本路径
     */
    public static String resolve(String root, RuleDataObjectField leaf, Function<Long, RuleDataObjectField> parentById) {
        var chain = new ArrayDeque<RuleDataObjectField>();
        Set<Long> visited = new HashSet<>();
        for (var field = leaf; field != null; field = parentById.apply(field.getParentFieldId())) {
            if (!visited.add(field.getId()) || !Objects.equals(leaf.getObjectId(), field.getObjectId())) return null;
            chain.addFirst(field);
            if (field.getParentFieldId() == null) break;
        }
        String relative = "";
        String parentCodePath = "";
        for (var field : chain) {
            String code = field.getVarCode();
            String name = field.getScriptName();
            if (name == null || name.isBlank()) name = code;
            if (name == null || name.isBlank()) return null;
            if (!name.contains(".")) {
                relative = relative.isEmpty() ? name : relative + "." + name;
            } else if (!relative.isEmpty() && name.startsWith(relative + ".")) {
                relative = name;
            } else if (!parentCodePath.isEmpty() && name.startsWith(parentCodePath + ".")) {
                relative += name.substring(parentCodePath.length());
            } else if (root != null && name.startsWith(root + ".")) {
                relative = name.substring(root.length() + 1);
                // Older imports stored the qualified path in both varCode and scriptName.
                if (name.equals(code)) {
                    while (relative.startsWith(root + ".")) relative = relative.substring(root.length() + 1);
                }
            } else {
                relative = name;
            }
            String segment = code == null || code.isBlank() ? name : code;
            parentCodePath = parentCodePath.isEmpty() ? segment : parentCodePath + "." + segment;
        }
        return root == null || root.isBlank() ? relative : root + "." + relative;
    }
}
