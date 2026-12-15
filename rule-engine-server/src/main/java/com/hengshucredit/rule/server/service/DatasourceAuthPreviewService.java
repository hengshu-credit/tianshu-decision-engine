package com.hengshucredit.rule.server.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.hengshucredit.rule.model.entity.GovernanceDependencySnapshot;
import com.hengshucredit.rule.model.entity.GovernedResourceVersion;
import com.hengshucredit.rule.model.entity.RuleExternalDatasource;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.governance.GovernanceSecretCodec;
import com.hengshucredit.rule.server.governance.ResourceSnapshot;
import com.hengshucredit.rule.server.mapper.GovernanceDependencySnapshotMapper;
import com.hengshucredit.rule.server.mapper.GovernedResourceVersionMapper;
import com.hengshucredit.rule.server.mapper.RuleExternalDatasourceMapper;
import com.hengshucredit.rule.server.security.ConsoleResourceAccess;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** 只读取接口当时直接依赖的数据源修订。没有依赖记录时明确标记为当前配置，不请求供应商。 */
@Service
public class DatasourceAuthPreviewService {
    @Resource private ConsoleResourceAccess access;
    @Resource private RuleExternalDatasourceMapper datasources;
    @Resource private GovernanceDependencySnapshotMapper dependencies;
    @Resource private GovernedResourceVersionMapper versions;
    @Resource private GovernanceSecretCodec secrets;

    public Map<String, Object> preview(Long id, Long apiVersionId, Long requestId) {
        access.require("EXTERNAL_DATASOURCE", id, "view");
        if (apiVersionId != null && requestId != null) throw new IllegalArgumentException("只能选择一个接口版本或审批单");
        var link = apiVersionId == null && requestId == null ? null : dependency(id, apiVersionId, requestId);
        if (link == null) {
            RuleExternalDatasource row = datasources.selectById(id);
            if (row == null || Integer.valueOf(-1).equals(row.getStatus())) return null;
            return describe(id, null, row.getDatasourceName(), row.getDatasourceCode(), row.getBaseUrl(),
                    row.getAuthType(), row.getTokenCacheSeconds(), row.getAuthConfig());
        }
        // 新建接口在预检时尚无生产 ID，发布时依赖行只回填版本 ID。
        if (link.getSourceResourceId() != null && link.getSourceResourceId() > 0) {
            access.require("EXTERNAL_API", link.getSourceResourceId(), "view");
        } else {
            access.requireGovernancePermission(link.getRequestId(), "datasource:view");
        }
        if (link.getTargetVersionId() == null || !"RESOLVED".equals(link.getResolutionStatus())) return null;
        var version = versions.selectById(link.getTargetVersionId());
        if (version == null || !"EXTERNAL_DATASOURCE".equals(version.getResourceType())
                || !id.equals(version.getResourceId())
                || (link.getTargetDigest() != null && !link.getTargetDigest().equals(version.getSnapshotDigest()))) return null;
        var snapshot = secrets.restore(new ResourceSnapshot(version.getSnapshotJson(), version.getEffectiveStatus(),
                version.getSecretPayloadCiphertext(), version.getSecretDigest()));
        return describe(id, version, snapshot.get("datasourceName"), snapshot.get("datasourceCode"), snapshot.get("baseUrl"),
                snapshot.get("authType"), snapshot.get("tokenCacheSeconds"), snapshot.get("authConfig"));
    }

    private GovernanceDependencySnapshot dependency(Long id, Long versionId, Long requestId) {
        return dependencies.selectOne(new LambdaQueryWrapper<GovernanceDependencySnapshot>()
                .eq(versionId != null, GovernanceDependencySnapshot::getVersionId, versionId)
                .eq(requestId != null, GovernanceDependencySnapshot::getRequestId, requestId)
                .eq(GovernanceDependencySnapshot::getSourceResourceType, "EXTERNAL_API")
                .eq(GovernanceDependencySnapshot::getReferencePath, "$.datasourceId")
                .eq(GovernanceDependencySnapshot::getTargetResourceType, "EXTERNAL_DATASOURCE")
                .eq(GovernanceDependencySnapshot::getTargetResourceId, id));
    }

    // 仅允许协议字段、参数名和取值类型进入预览。任意字面量、脚本、响应样例和密钥均不出服务端。
    private static Map<String, Object> describe(Long id, GovernedResourceVersion version, Object name, Object code,
                                                 Object baseUrl, Object type, Object seconds, Object raw) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("datasourceId", id.toString());
        result.put("source", version == null ? "CURRENT" : "DEPENDENCY");
        if (version != null) {
            result.put("versionNo", version.getDisplayVersion());
            result.put("revisionNo", version.getVersionNo());
        }
        result.put("datasourceName", text(name));
        result.put("datasourceCode", text(code));
        result.put("baseUrl", publicUrl(baseUrl));
        result.put("authType", text(type).isBlank() ? "NONE" : text(type));
        if (seconds instanceof Number) result.put("tokenCacheSeconds", seconds);
        if ("NONE".equals(result.get("authType"))) return result;
        Map<?, ?> config;
        try {
            config = raw instanceof Map<?, ?> map ? map : text(raw).isBlank() ? Map.of() : CanonicalJson.readMap(text(raw));
            if (config == null) config = Map.of();
        } catch (IllegalArgumentException invalid) {
            result.put("invalid", true);
            return result;
        }
        result.put("configured", !config.isEmpty());
        result.put("nullPolicy", text(config.get("nullPolicy")));
        var inputs = new ArrayList<Map<String, String>>();
        switch (String.valueOf(result.get("authType"))) {
            case "BASIC" -> {
                input(inputs, "username", config.get("username"));
                input(inputs, "password", config.get("password"));
            }
            case "BEARER" -> input(inputs, "token", config.get("token"));
            case "API_KEY" -> {
                result.put("location", text(config.get("location")));
                result.put("name", text(config.get("name")));
                input(inputs, "value", config.get("value"));
            }
            case "TOKEN_API", "OAUTH2" -> {
                result.put("tokenUrl", publicUrl(config.get("tokenUrl")));
                for (String key : List.of("method", "contentType", "tokenPath", "expiresInPath", "tokenPlacement", "tokenHeaderName")) {
                    if (config.containsKey(key)) result.put(key, text(config.get(key)));
                }
                if (!config.containsKey("contentType")) result.put("contentType", text(config.get("content_type")));
                String prefix = text(config.get("tokenPrefix"));
                result.put("tokenPrefix", prefix.isEmpty() || prefix.matches("(?i)(Bearer|Basic|Token) *") ? prefix : "••••••");
                result.put("hasScript", !text(config.get("tokenResponseScript")).isBlank());
                result.put("hasSample", config.get("responseSample") != null);
                for (String key : List.of("headers", "body")) {
                    if (config.get(key) != null) input(inputs, key, config.get(key));
                }
                if (config.get("scriptVariables") instanceof List<?> rows) {
                    for (Object row : rows) if (row instanceof Map<?, ?> item) {
                        input(inputs, "scriptVariables." + text(item.get("name")), item.get("value"));
                    }
                }
            }
            default -> { /* 自定义配置的内容无法判定为公开字段。 */ }
        }
        result.put("inputs", inputs);
        return result;
    }

    private static void input(List<Map<String, String>> rows, String path, Object value) {
        if (value instanceof Map<?, ?> map && !(map.get("kind") instanceof String)) {
            map.forEach((key, child) -> input(rows, path + "." + key, child));
            return;
        }
        Map<String, String> row = new LinkedHashMap<>();
        row.put("path", path);
        String kind = value instanceof Map<?, ?> map ? text(map.get("kind")) : "";
        row.put("kind", Set.of("LITERAL", "REFERENCE", "FUNCTION", "PATH", "OPERATION", "ACCESS", "CAST", "ARRAY").contains(kind)
                ? kind : value == null || "".equals(value) ? "EMPTY" : "PROTECTED");
        if ("REFERENCE".equals(kind) && value instanceof Map<?, ?> map && map.get("refType") instanceof String refType
                && Objects.toString(map.get("refId"), "").matches("[0-9]+")) {
            row.put("refType", refType);
            row.put("refId", map.get("refId").toString());
        }
        rows.add(row);
    }

    private static String text(Object value) { return value instanceof String string ? string : ""; }

    private static String publicUrl(Object raw) {
        return text(raw).split("[?#]", 2)[0].replaceFirst("^(\\w+:)?//[^/]*@", "$1//");
    }
}
