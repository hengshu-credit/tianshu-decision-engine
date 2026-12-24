package com.hengshucredit.rule.server.transfer;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** 模型字段按导出的聚合位置导入；重写引用时使用实际入库的字段 ID。 */
final class TransferModelFields {
    /**
     * 限制实例化，模型迁移统一按输入输出契约匹配主键。
     */
    private TransferModelFields() { }

    static void remapLocalOutputs(Map<String,Object> incoming, Map<String,Object> existing) {
        var source = fields(incoming,"outputFields");
        var ids = new LinkedHashMap<Long,Long>();
        var matched = existing==null ? Map.<String,Long>of() : existingOutputPaths(incoming,existing);
        for (int i=0; i<source.size(); i++) {
            Long original = id(source.get(i));
            if (original!=null)
                ids.put(original,matched.getOrDefault("/outputFields/"+i+"/id",-(i+1L)));
        }
        for (var field : source) {
            Object operand = field.get("transformOperand");
            if (operand==null) continue;
            String text = operand instanceof String value ? value
                    : com.hengshucredit.rule.server.artifact.CanonicalJson.write(operand);
            field.put("transformOperand",com.hengshucredit.rule.server.service.ModelLocalOutputs.rebind(text,ids));
        }
    }

    /**
     * 在所选版本的输出列表中按实际主键定位字段。
     *
     * @param model 源模型版本配置
     * @param fieldId 业务字段主键
     * @return 包内输出字段 ID 的指针路径
     */
    static String outputPath(Map<String,Object> model, long fieldId) {
        List<Map<String,Object>> fields = fields(model, "outputFields");
        for (int i = 0; i < fields.size(); i++) {
            if (Objects.equals(id(fields.get(i)), fieldId)) return "/outputFields/" + i + "/id";
        }
        throw new IllegalArgumentException("所选模型版本不包含输出字段 ID " + fieldId);
    }

    /**
     * 清除来源库身份后逐项比对契约，仅在唯一匹配时保留目标主键。
     *
     * @param incoming 原地更新的输入输出契约
     * @param existing 既有模型配置，新建时为空
     */
    static void prepare(Map<String,Object> incoming, Map<String,Object> existing) {
        remapLocalOutputs(incoming,existing);
        for (String collection : List.of("inputFields", "outputFields")) {
            var source = fields(incoming, collection);
            var target = existing == null ? List.<Map<String,Object>>of() : fields(existing, collection);
            for (var field : source) {
                field.remove("modelId");
                field.remove("id");
                var matches = target.stream().filter(slot -> sameSlot(field, slot)).toList();
                if (matches.size() > 1) throw new IllegalArgumentException("目标模型字段契约重复，无法确认字段身份");
                if (matches.size() == 1) field.put("id", id(matches.get(0)));
            }
        }
    }

    /**
     * 写入后按原顺序逐项验证输出契约并建立主键映射。
     *
     * @param source 源资源配置
     * @param applied 目标环境实际保存的模型配置
     * @return 源输出 ID 到实际目标输出 ID 的映射
     */
    static Map<Long,Long> outputMapping(Map<String,Object> source, Map<String,Object> applied) {
        var originals = fields(source, "outputFields");
        var targets = fields(applied, "outputFields");
        Map<Long,Long> mapping = new LinkedHashMap<>();
        for (int i = 0; i < originals.size(); i++) {
            Long old = id(originals.get(i));
            if (old == null) continue;
            if (i >= targets.size()) throw new IllegalArgumentException("目标模型缺少导入的输出字段");
            var target = targets.get(i);
            if (!sameSlot(originals.get(i), target)) throw new IllegalArgumentException("模型输出字段的导入结果与源契约不一致");
            Long actual = id(target);
            if (actual == null || mapping.put(old,actual) != null) throw new IllegalArgumentException("模型输出字段身份不完整或重复");
        }
        return mapping;
    }

    /**
     * 预检时为唯一可匹配的模型输出建立路径对应关系。
     *
     * @param incoming 按目标身份改写后的导入配置
     * @param current 当前目标配置
     * @return 导入项输出路径到已有字段主键的映射
     */
    static Map<String,Long> existingOutputPaths(Map<String,Object> incoming, Map<String,Object> current) {
        var source = fields(incoming, "outputFields");
        var targets = fields(current, "outputFields");
        Map<String,Long> ids = new LinkedHashMap<>();
        for (int index = 0; index < source.size(); index++) {
            var field = source.get(index);
            var matches = targets.stream().filter(slot -> sameSlot(field,slot)).toList();
            if (matches.size() == 1) ids.put("/outputFields/" + index + "/id",id(matches.get(0)));
        }
        return ids;
    }

    /**
     * 比较模型约定的原始名称、字段类型及特征名。
     *
     * @param source 源资源配置
     * @param target 目标资源配置
     * @return 三项声明均一致时为 true
     */
    private static boolean sameSlot(Map<String,Object> source, Map<String,Object> target) {
        for (String key : List.of("fieldName","fieldType","featureName")) {
            if (!Objects.equals(source.get(key),target.get(key))) return false;
        }
        return true;
    }

    /**
     * 读取模型字段的可选主键。
     *
     * @param field 单个输入或输出字段配置
     * @return 长整型主键，缺失时为空
     */
    private static Long id(Map<String,Object> field) {
        Object value = field.get("id");
        return value == null ? null : Long.valueOf(value.toString());
    }

    /**
     * 读取模型指定方向的字段列表。
     *
     * @param model 模型配置
     * @param key 输入或输出字段数组名
     * @return 字段配置列表，未提供时为空
     */
    @SuppressWarnings("unchecked")
    private static List<Map<String,Object>> fields(Map<String,Object> model,String key) {
        return model.get(key) instanceof List<?> rows ? (List<Map<String,Object>>) rows : List.of();
    }
}
