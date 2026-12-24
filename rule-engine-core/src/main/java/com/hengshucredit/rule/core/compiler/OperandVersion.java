package com.hengshucredit.rule.core.compiler;

import com.alibaba.fastjson.JSONObject;
import java.util.Set;

/**
 * 统一解析表达式的版本策略，校验固定版本适用的节点类型和版本主键。
 */
public final class OperandVersion {
    /**
     * 限制实例化，各类操作数共用版本策略校验。
     */
    private OperandVersion() { }

    /**
     * 解析引用、路径或函数的固定版本选择。缺省策略按最新版处理。
     *
     * @param operand 含 versionMode 和可选 versionId 的操作数
     * @return 正数版本 ID，最新版返回 null
     * @throws IllegalArgumentException 策略未知、节点类型不支持或版本 ID 无效
     */
    public static Long fixedVersionId(JSONObject operand) {
        String mode = operand.getString("versionMode");
        if (mode == null || mode.isBlank() || "LATEST".equals(mode)) return null;
        if (!"FIXED".equals(mode)) throw new IllegalArgumentException("未知字段版本策略：" + mode);
        if (operand.getString("kind") == null || !Set.of("REFERENCE", "PATH", "FUNCTION").contains(operand.getString("kind")))
            throw new IllegalArgumentException("当前表达式节点不支持固定版本");
        Object value = operand.get("versionId");
        if (value == null || !String.valueOf(value).matches("[1-9][0-9]*")) throw new IllegalArgumentException("请选择有效的固定版本");
        try { return Long.valueOf(String.valueOf(value)); }
        catch (NumberFormatException error) { throw new IllegalArgumentException("版本 ID 超出有效范围", error); }
    }
}
