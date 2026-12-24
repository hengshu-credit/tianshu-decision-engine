package com.hengshucredit.rule.server.governance;

import com.alibaba.fastjson.JSON;
import java.util.*;

/** 来源 ID 是关联主键。版本选择独立保存，名单等多选项分别按 ID 解析。 */
public final class SourceVersions {
    public static final String KEY = "sourceVersions";
    private static final Set<String> TYPES = Set.of("EXTERNAL_API", "EXTERNAL_DATASOURCE", "DATABASE", "SFTP", "LIST_LIBRARY", "FIELD_VALIDATION");
    private SourceVersions() {}

    public static boolean supports(String type) { return type != null && TYPES.contains(type); }

    public static Long anchor(Map<?, ?> config, String type, Long id) {
        if (config == null || config.get(KEY) == null) return null;
        if (!(config.get(KEY) instanceof List<?> choices)) throw new IllegalArgumentException("来源版本必须为数组");
        Long selected = null;
        for (var raw : choices) {
            if (!(raw instanceof Map<?, ?> row) || !supports(Objects.toString(row.get("refType"), null)))
                throw new IllegalArgumentException("来源版本类型不正确");
            if (!type.equals(row.get("refType")) || !String.valueOf(id).equals(String.valueOf(row.get("refId")))) continue;
            if (selected != null) throw new IllegalArgumentException("同一来源只能指定一个业务版本");
            if (!"FIXED".equals(row.get("versionMode")) || !"BUSINESS_VERSION".equals(row.get("versionSource")))
                throw new IllegalArgumentException("来源只允许最新版或指定业务版本");
            selected = positiveId(row.get("versionId"));
        }
        return selected;
    }

    public static Map<?, ?> apiConfig(String json) {
        return json == null || !json.contains(KEY) ? Map.of() : JSON.parseObject(json);
    }

    static DependencyVersionSelection selection(Map<String, Object> owner, String type, Long id) {
        if (!supports(type)) return null;
        Map<?,?> config = owner;
        if ("EXTERNAL_DATASOURCE".equals(type) && owner.get("executionConfig") != null) {
            var execution = owner.get("executionConfig");
            config = execution instanceof Map<?,?> map ? map : apiConfig(String.valueOf(execution));
        }
        Long version = anchor(config, type, id);
        return version == null ? null : new DependencyVersionSelection(type, id, "BUSINESS_VERSION", version);
    }

    static void validate(Map<?, ?> owner) {
        if (!(owner.get(KEY) instanceof List<?> choices)) {
            if (owner.get(KEY) != null) throw new IllegalArgumentException("来源版本必须为数组");
            return;
        }
        for (var raw : choices) {
            if (!(raw instanceof Map<?,?> row)) throw new IllegalArgumentException("来源版本格式不正确");
            String type = Objects.toString(row.get("refType"), "");
            Long id = positiveId(row.get("refId"));
            anchor(owner, type, id);
            Object ids = switch (type) {
                case "EXTERNAL_API" -> owner.get("apiConfigId");
                case "DATABASE" -> owner.containsKey("dbDatasourceId") ? owner.get("dbDatasourceId") : owner.get("datasourceId");
                case "SFTP" -> owner.get("sftpDatasourceId");
                case "LIST_LIBRARY" -> owner.get("listIds");
                case "FIELD_VALIDATION" -> owner.get("validationRuleIds");
                case "EXTERNAL_DATASOURCE" -> id; // 所属数据源在接口外层校验
                default -> null;
            };
            boolean matches = ids instanceof Collection<?> list ? list.stream().anyMatch(item -> id.toString().equals(String.valueOf(item)))
                    : id.toString().equals(String.valueOf(ids));
            if (!matches) throw new IllegalArgumentException("所选版本不属于当前来源：" + type + "#" + id);
        }
    }

    public static Long positiveId(Object raw) {
        if (!String.valueOf(raw).matches("[1-9][0-9]*")) throw new IllegalArgumentException("来源版本缺少有效标识");
        return Long.valueOf(String.valueOf(raw));
    }
}
