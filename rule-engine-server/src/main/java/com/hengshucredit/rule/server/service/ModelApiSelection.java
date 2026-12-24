package com.hengshucredit.rule.server.service;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.hengshucredit.rule.model.entity.RuleModel;
import com.hengshucredit.rule.model.entity.RuleModelInputField;
import com.hengshucredit.rule.model.entity.RuleVariable;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiFunction;

/** 模型的外数选择随输入操作数保存。独立于变量自己的版本，空锚点表示跟随接口的生产指针。 */
public record ModelApiSelection(long apiId, Long versionId) {
    public static final String PROPERTY = "externalApiVersion";

    public ModelApiSelection {
        if (apiId <= 0 || versionId != null && versionId <= 0) throw new IllegalArgumentException("模型外数版本标识无效");
    }

    /** 通过变量主键核对实际接口，禁止把其他接口或历史快照伪装成业务版本。 */
    static ModelApiSelection read(RuleModelInputField field, BiFunction<Long, Long, RuleVariable> lookup) {
        if (Integer.valueOf(0).equals(field.getStatus())) return null;
        String json = field.getSourceOperand();
        JSONObject source = json == null || json.isBlank() ? new JSONObject() : JSON.parseObject(json);
        JSONObject choice = source.getJSONObject(PROPERTY);
        Long variableId = source.getLong("refId");
        if (variableId == null) variableId = field.getVarId();
        String type = source.getString("refType");
        if (type == null) type = field.getRefType();
        boolean fixed = "FIXED".equals(source.getString("versionMode"));
        if (variableId == null || !"VARIABLE".equals(type)
                || fixed && !"BUSINESS_VERSION".equals(source.getString("versionSource"))) {
            if (choice != null) throw new IllegalArgumentException("外数版本必须绑定 API 来源变量的最新版或指定业务版本");
            return null;
        }
        Long variableAnchor = fixed ? source.getLong("versionId") : null;
        if (fixed && (variableAnchor == null || variableAnchor <= 0)) throw new IllegalArgumentException("输入变量业务版本标识无效");
        RuleVariable variable = lookup.apply(variableId, variableAnchor);
        if (variable == null || !"API".equals(variable.getVarSource())) {
            if (choice != null) throw new IllegalArgumentException("模型引用的变量已不再使用该外数接口");
            return null;
        }
        JSONObject config = JSON.parseObject(variable.getSourceConfig());
        Long id = config == null ? null : config.getLong("apiConfigId");
        if (id == null) throw new IllegalArgumentException("模型输入变量缺少外数接口 ID");
        if (choice == null) return new ModelApiSelection(id,
                com.hengshucredit.rule.server.governance.SourceVersions.anchor(config, "EXTERNAL_API", id));
        if (!"EXTERNAL_API".equals(choice.getString("refType")) || !id.equals(choice.getLong("refId"))
                || field.getVarId() != null && !variableId.equals(field.getVarId()))
            throw new IllegalArgumentException("所选外数接口与输入变量不匹配");
        Long anchor = choice.getLong("versionId");
        if ("LATEST".equals(choice.getString("versionMode")) && anchor == null && choice.get("versionSource") == null)
            return new ModelApiSelection(id, null);
        if ("FIXED".equals(choice.getString("versionMode")) && "BUSINESS_VERSION".equals(choice.getString("versionSource"))
                && anchor != null) return new ModelApiSelection(id, anchor);
        throw new IllegalArgumentException("模型外数仅支持最新版或指定业务版本");
    }

    static Map<Long, ModelApiSelection> collect(RuleModel model, BiFunction<Long, Long, RuleVariable> lookup) {
        Map<Long, ModelApiSelection> result = new LinkedHashMap<>();
        if (model.getInputFields() != null) for (var field : model.getInputFields()) {
            var choice = read(field, lookup);
            if (choice != null) merge(result, choice);
        }
        return result;
    }

    static void merge(Map<Long, ModelApiSelection> target, ModelApiSelection choice) {
        var existing = target.putIfAbsent(choice.apiId(), choice);
        if (existing != null && !Objects.equals(existing.versionId(), choice.versionId()))
            throw new IllegalArgumentException("同一执行中外数接口 #" + choice.apiId() + " 的模型取数版本冲突");
    }
}
