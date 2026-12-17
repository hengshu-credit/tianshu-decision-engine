package com.hengshucredit.rule.server.derived;

import com.alibaba.fastjson.JSON;
import com.hengshucredit.rule.model.entity.RuleDataObjectField;
import com.hengshucredit.rule.model.entity.RuleModel;
import com.hengshucredit.rule.model.entity.RuleVariable;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.HashSet;

/**
 * 记录历史字段的稳定身份、来源与读取路径，避免展示名称变化破坏跨进件关联。
 *
 * @param key 资源类型与主键组成的稳定键
 * @param path 运行上下文中的读取路径
 * @param source 字段取值来源
 * @param recordResult 是否显式记录结果
 * @param inputRootKey 输入端追溯到的根字段标识
 * @param apiId 外数接口主键，可为空
 * @param apiResultPath 响应中的字段路径，可为空
 */
public record HistoricalFieldDefinition(String key, String path, String source, boolean recordResult,
        String inputRootKey, Long apiId, String apiResultPath) {
    /**
     * 判断历史快照能否提供该字段，输入、外数和系统字段默认可读。
     *
     * @return 来源默认支持或已开启结果记录时为真
     */
    public boolean queryable() { return "INPUT".equals(source) || "API".equals(source) || "ENGINE".equals(source) || recordResult; }

    /**
     * 从变量、对象父级与模型出参推导可读性和响应子路径。
     *
     * @param variables 当前可用的变量集合
     * @param fields 执行快照中的数据对象字段
     * @param models 包含输出元数据的模型集合
     * @param paths 字段类型与主键到执行路径的映射
     * @return 按字段稳定键索引的定义表
     */
    public static Map<String, HistoricalFieldDefinition> build(List<RuleVariable> variables,
            List<RuleDataObjectField> fields, List<RuleModel> models, Map<String, String> paths) {
        Map<String, HistoricalFieldDefinition> result = new LinkedHashMap<>();
        Map<Long, RuleVariable> variableMap = new LinkedHashMap<>();
        for (RuleVariable variable : variables) {
            variableMap.put(variable.getId(), variable);
            String key = ("CONSTANT".equals(variable.getVarSource()) ? "CONSTANT:" : "VARIABLE:") + variable.getId();
            Long apiId = null;
            String apiPath = null;
            if ("API".equals(variable.getVarSource()) && variable.getSourceConfig() != null) {
                var config = JSON.parseObject(variable.getSourceConfig());
                apiId = config.getLong("apiConfigId");
                apiPath = config.getString("resultPath");
                if (apiPath == null || apiPath.isBlank()) apiPath = "body";
            }
            result.put(key, new HistoricalFieldDefinition(key, paths.get(key), variable.getVarSource(),
                    Boolean.TRUE.equals(variable.getRecordResult()), key, apiId, apiPath));
        }
        Map<Long, RuleDataObjectField> fieldMap = new LinkedHashMap<>();
        fields.forEach(field -> fieldMap.put(field.getId(), field));
        for (RuleDataObjectField field : fields) {
            RuleDataObjectField anchor = field;
            var visited = new HashSet<Long>();
            while (!anchor.referencesValue() && anchor.getParentFieldId() != null && visited.add(anchor.getId())) {
                var parent = fieldMap.get(anchor.getParentFieldId());
                if (parent == null) break;
                anchor = parent;
            }
            RuleVariable variable = anchor.referencesValue() ? variableMap.get(anchor.getRefVariableId()) : null;
            String key = "DATA_OBJECT:" + field.getId();
            String path = paths.get(key);
            HistoricalFieldDefinition source = variable == null ? null : result.get(
                    ("CONSTANT".equals(variable.getVarSource()) ? "CONSTANT:" : "VARIABLE:") + variable.getId());
            String apiPath = source == null ? null : source.apiResultPath();
            if (apiPath != null && source.path() != null && path != null && path.startsWith(source.path() + ".")) {
                apiPath += path.substring(source.path().length());
            }
            result.put(key, new HistoricalFieldDefinition(key, path, source == null ? "INPUT" : source.source(),
                    Boolean.TRUE.equals(field.getRecordResult()) || source != null && source.recordResult(),
                    source == null ? "DATA_OBJECT:" + anchor.getId() : source.inputRootKey(),
                    source == null ? null : source.apiId(), apiPath));
        }
        for (RuleModel model : models) {
            if (model.getOutputFields() == null) continue;
            for (var field : model.getOutputFields()) {
                String key = "MODEL_OUTPUT:" + field.getId();
                result.put(key, new HistoricalFieldDefinition(key, paths.get(key), "MODEL", Boolean.TRUE.equals(field.getRecordResult()), null, null, null));
            }
        }
        return result;
    }
}
