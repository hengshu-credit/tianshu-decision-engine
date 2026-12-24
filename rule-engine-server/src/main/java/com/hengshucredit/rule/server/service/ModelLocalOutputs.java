package com.hengshucredit.rule.server.service;

import com.alibaba.fastjson.JSON;
import com.hengshucredit.rule.server.artifact.CanonicalJson;

import java.util.Map;
import java.util.Objects;

/** 转换参数可读取本次推理的原始输出。跨库时用负序号占位，插入字段后立即替换为目标字段 ID。 */
public final class ModelLocalOutputs {
    private ModelLocalOutputs() {}

    public static String rebind(String json, Map<Long,Long> ids) {
        if (json == null || json.isBlank() || !json.contains("MODEL_OUTPUT")) return json;
        var operand = JSON.parseObject(json);
        var args = operand.getJSONArray("args");
        if (args == null) return json;
        boolean changed = false;
        for (int i = 0; i < args.size(); i++) {
            var arg = args.getJSONObject(i);
            if (arg == null || !"MODEL_OUTPUT".equals(arg.getString("refType"))
                    || "FIXED".equals(arg.getString("versionMode")) || "LITERAL".equals(arg.getString("kind"))) continue;
            Long original = arg.getLong("refId");
            if (original==null || !ids.containsKey(original)) continue;
            Long target = ids.get(original);
            if (target==null) throw new IllegalArgumentException("模型原始输出缺少落库字段 ID");
            if (!Objects.equals(original,target)) {
                arg.put("refId",target);
                changed = true;
            }
        }
        return changed ? CanonicalJson.write(operand) : json;
    }
}
