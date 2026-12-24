package com.hengshucredit.rule.server.governance;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 依赖归并到所属治理资源时仍保留原始字段身份和版本来源，避免不同版本表的同号记录混用。
 *
 * @param refType 原始资源或字段的引用类型
 * @param refId 原始引用主键
 * @param versionSource 规则绑定、业务版本、函数历史等版本来源
 * @param versionId 对应版本来源下的主键
 */
public record DependencyVersionSelection(String refType, Long refId, String versionSource, Long versionId) {
    /**
     * 从依赖记录中还原资源和版本身份。
     *
     * @param json 已持久化的版本选择 JSON
     * @return 固定版本选择，空白输入返回 null
     */
    static DependencyVersionSelection read(String json) {
        if (json == null || json.isBlank()) return null;
        var value = com.alibaba.fastjson.JSON.parseObject(json);
        return new DependencyVersionSelection(value.getString("refType"), value.getLong("refId"),
                value.getString("versionSource"), value.getLong("versionId"));
    }

    /**
     * 按引用角色检查直接或镜像操作数，只有资源 ID 一致时才继承固定版本。
     *
     * @param key 引用字段名
     * @param owner 包含引用和操作数的父配置
     * @param id 当前引用的资源主键
     * @return 匹配的版本选择，未匹配时为空
     */
    static DependencyVersionSelection forReference(String key, Map<String, Object> owner, Long id) {
        DependencyVersionSelection direct = from(owner);
        if (direct != null && Objects.equals(id, direct.refId()) && key.equals(idField(owner))) return direct;
        List<String> operands = switch (key) {
            case "apiId", "functionId" -> List.of("callOperand");
            case "leftVarId", "_condVarId" -> List.of("leftOperand");
            case "rightVarId", "_rightVarId" -> List.of("rightOperand");
            case "_targetVarId" -> List.of("targetOperand");
            case "_matchVarId" -> List.of("matchOperand");
            case "_checkVarId" -> List.of("checkOperand");
            case "_varId", "varId" -> List.of("leftOperand", "targetOperand", "operand", "sourceOperand", "valueOperand");
            default -> List.of();
        };
        for (String operand : operands) {
            Object raw = owner.get(operand);
            if (raw instanceof String json && json.stripLeading().startsWith("{")) raw = com.alibaba.fastjson.JSON.parseObject(json);
            if (!(raw instanceof Map<?, ?> map)) continue;
            DependencyVersionSelection selection = from(map);
            if (selection != null && Objects.equals(id, selection.refId())) return selection;
        }
        return null;
    }

    /**
     * 根据规则、函数或字段的操作数格式选择存放资源主键的属性。
     *
     * @param value 资源引用配置
     * @return 应读取的 ID 属性名
     */
    private static String idField(Map<?, ?> value) {
        return value.get("versionBindingId") != null ? "ruleId" : "FUNCTION".equals(value.get("kind"))
                || "FUNCTION".equals(value.get("refType")) ? "functionId" : value.containsKey("refId") ? "refId"
                : value.containsKey("varId") ? "varId" : "_varId";
    }

    /**
     * 解析固定版本引用，区分规则绑定与普通资源版本来源。
     *
     * @param value 引用节点
     * @return 固定版本选择，非固定策略返回 null
     */
    private static DependencyVersionSelection from(Map<?, ?> value) {
        if (!"FIXED".equals(value.get("versionMode"))) return null;
        boolean rule = value.get("versionBindingId") != null;
        String type = rule ? "RULE" : "FUNCTION".equals(value.get("kind")) ? "FUNCTION"
                : Objects.toString(value.get("refType"), Objects.toString(value.get("_refType"), "VARIABLE"));
        return new DependencyVersionSelection(type, id(value.get(idField(value))),
                rule ? "RULE_BINDING" : Objects.toString(value.get("versionSource"), "SNAPSHOT"),
                id(value.get(rule ? "versionBindingId" : "versionId")));
    }

    /**
     * 要求固定版本引用使用显式正整数主键。
     *
     * @param value 待检查的字段值
     * @return 合法的长整型 ID
     */
    private static Long id(Object value) {
        if (value == null || !String.valueOf(value).matches("[1-9][0-9]*")) throw new IllegalArgumentException("固定版本依赖缺少有效 ID");
        return Long.valueOf(String.valueOf(value));
    }
}
