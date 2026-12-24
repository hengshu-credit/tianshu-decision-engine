package com.hengshucredit.rule.server.service;

import com.alibaba.fastjson.JSON;
import com.hengshucredit.rule.server.governance.SourceVersions;
import java.util.*;

/** 数字 ID 表示跟随最新版，指定业务版本的校验规则携带独立选择信息。 */
public final class ValidationBindings {
    private ValidationBindings() {}

    public static List<Object> read(Object raw) {
        if (raw == null || raw instanceof String text && text.isBlank()) return List.of();
        Object value = raw instanceof String text ? JSON.parse(text) : raw;
        if (!(value instanceof List<?> array)) throw new IllegalArgumentException("字段校验规则 ID 必须是数组");
        var byId = new LinkedHashMap<Long,Object>();
        for (Object item : array) {
            Long id = id(item);
            if (item instanceof Map<?,?> row) {
                if (!"FIELD_VALIDATION".equals(row.get("refType")) || SourceVersions.anchor(
                        Map.of(SourceVersions.KEY, List.of(row)), "FIELD_VALIDATION", id) == null)
                    throw new IllegalArgumentException("字段校验版本必须属于所选规则");
            }
            Object normalized = item instanceof Map<?,?> ? item : id;
            Object prior = byId.putIfAbsent(id, normalized);
            if (prior != null && !Objects.equals(prior, normalized)) throw new IllegalArgumentException("字段重复选择校验规则");
        }
        return List.copyOf(byId.values());
    }

    static Long id(Object item) {
        return SourceVersions.positiveId(item instanceof Map<?,?> row ? row.get("refId") : item);
    }

    public static List<Long> ids(Object raw) {
        return read(raw).stream().map(ValidationBindings::id).toList();
    }
}
