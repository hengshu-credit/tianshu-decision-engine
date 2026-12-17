package com.hengshucredit.rule.server.governance;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.hengshucredit.rule.server.service.ReservedContentCode;
import com.hengshucredit.rule.server.service.BuiltinFunctionCatalog;

import java.util.ArrayList;
import java.util.List;

import static com.hengshucredit.rule.server.governance.GovernanceResourceTypes.*;

/**
 * 在资源声明位置检查保留编码，区分新名称、已有平台函数及用户表达式中的业务取值。
 */
public final class ResourceCodeValidation {
    /**
     * 配置中与平台保留名称冲突的一项声明。
     *
     * @param path 声明字段在配置中的位置
     * @param message 不能使用该名称的原因
     */
    public record Issue(String path, String message) { }

    /**
     * 限制实例化，受治理资源共用保留编码检查。
     */
    private ResourceCodeValidation() { }

    /**
     * 遍历资源编码及声明字段，保留已有平台内置函数的原生参数约定。
     *
     * @param type 治理资源类型
     * @param snapshot 本次操作的资源快照
     * @param existingBuiltinFunction 是否已核实当前定义为既有内置函数
     * @return 带字段位置的保留编码问题
     */
    static List<Issue> inspect(String type, ResourceSnapshot snapshot, boolean existingBuiltinFunction) {
        String field = ReservedContentCode.resourceField(type);
        if (field == null) return List.of();
        JSONObject value = JSON.parseObject(snapshot.snapshotJson());
        List<Issue> issues = new ArrayList<>();
        if (!existingBuiltinFunction) check(issues, "$", value, field);
        if (VARIABLE.equals(type) || DATA_OBJECT.equals(type)) check(issues, "$", value, "scriptName");
        switch (type) {
            case DATA_OBJECT -> rows(issues, value, "fields", "$", "varCode", "scriptName");
            case EXPERIMENT -> rows(issues, value, "groups", "$", "groupCode");
            case FUNCTION -> {
                List<String> builtinParams = existingBuiltinFunction
                        ? BuiltinFunctionCatalog.parameterNames(value.getString(field)) : List.of();
                if (value.get("paramsJson") != null && JSON.isValidArray(value.getString("paramsJson"))) {
                    JSONArray params = JSON.parseArray(value.getString("paramsJson"));
                    for (int i = 0; i < params.size(); i++) {
                        if (params.get(i) instanceof JSONObject param && param.getString("name") != null && !builtinParams.contains(param.getString("name")))
                            check(issues, "$.paramsJson[" + i + "]", param, "name");
                    }
                }
            }
            case RULE -> {
                JSONObject content = value.getJSONObject("content");
                if (content != null) issues.addAll(designer(value.getString("modelType"), content.getString("modelJson")));
            }
            default -> { }
        }
        return issues;
    }

    /**
     * 仅检查决策图节点和规则集条目的编码声明，跳过脚本内的引用。
     *
     * @param type 规则模型类型
     * @param modelJson 设计器模型 JSON
     * @return 设计器中的冲突路径与原因
     */
    public static List<Issue> designer(String type, String modelJson) {
        boolean graph = "TREE".equals(type) || "FLOW".equals(type);
        if ((!graph && !"RULE_SET".equals(type)) || !JSON.isValidObject(modelJson)) return List.of();
        JSONObject model = JSON.parseObject(modelJson);
        List<Issue> issues = new ArrayList<>();
        if (graph) {
            JSONObject canvas = model.getJSONObject("logicflow");
            if (canvas != null && canvas.get("nodes") instanceof JSONArray nodes) {
                for (int i = 0; i < nodes.size(); i++) {
                    if (nodes.get(i) instanceof JSONObject node && node.get("properties") instanceof JSONObject props)
                        check(issues, "$.logicflow.nodes[" + i + "].properties", props, "nodeCode");
                }
            }
        } else {
            rows(issues, model, "rules", "$", "ruleCode");
        }
        return issues;
    }

    /**
     * 遍历数组或序列化数组中的配置项，逐字段检测保留编码。
     *
     * @param issues 接收校验问题的列表
     * @param owner 包含列表的父配置
     * @param key 配置字段名
     * @param path 配置字段路径
     * @param fields 需要检查的声明字段名
     */
    private static void rows(List<Issue> issues, JSONObject owner, String key, String path, String... fields) {
        Object raw = owner.get(key);
        if (raw instanceof String json && JSON.isValidArray(json)) raw = JSON.parseArray(json);
        if (!(raw instanceof JSONArray array)) return;
        for (int i = 0; i < array.size(); i++) {
            if (!(array.get(i) instanceof JSONObject row)) continue;
            for (String field : fields) check(issues, path + "." + key + "[" + i + "]", row, field);
        }
    }

    /**
     * 检查单个声明字段并附上完整属性位置。
     *
     * @param issues 接收校验问题的列表
     * @param path 配置字段路径
     * @param row 当前声明对象
     * @param field 待检查的编码属性
     */
    private static void check(List<Issue> issues, String path, JSONObject row, String field) {
        String error = ReservedContentCode.error(row.getString(field));
        if (error != null) issues.add(new Issue(path + "." + field, error));
    }

    /**
     * 写入前用第一个保留编码问题阻断非法申请。
     *
     * @param issues 已收集的编码冲突
     */
    public static void requireValid(List<Issue> issues) {
        if (!issues.isEmpty()) {
            Issue first = issues.get(0);
            throw new IllegalArgumentException(first.path() + " " + first.message());
        }
    }
}
