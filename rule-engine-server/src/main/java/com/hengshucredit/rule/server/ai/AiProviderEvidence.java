package com.hengshucredit.rule.server.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hengshucredit.rule.model.entity.RuleRuntimeCallLog;

import java.io.IOException;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

import static com.hengshucredit.rule.server.ai.EngineGuide.JSON;

/** 限于已授权的外数调用。只公开短业务码与布尔标志，不公开请求、原报文、URL 或供应商自由文本。 */
final class AiProviderEvidence {
    private static final Set<String> ACTIONS = Set.of("API_INVOKE","API_WORKFLOW_STEP","API_ATTEMPT",
            "API_DRAFT_INVOKE","API_DRAFT_ATTEMPT");
    private static final Pattern CODE = Pattern.compile("(?:[A-Z][A-Z0-9_]{1,63}|[0-9]{1,6})");
    private static final Pattern PRIVATE = Pattern.compile("TOKEN|BEARER|COOKIE|PASSWORD|SECRET|PRIVATE_KEY|API_KEY|[0-9]{8}");

    private AiProviderEvidence() {}

    static ObjectNode extract(RuleRuntimeCallLog log) {
        var result=JSON.createObjectNode();
        if (!"DATASOURCE".equals(log.getModuleType()) || log.getActionType()==null
                || !ACTIONS.contains(log.getActionType())) return result;
        for (String raw : new String[]{log.getRawResponseBody(),log.getOriginalResponseBody(),log.getResponseBody()}) {
            if (raw==null || raw.isBlank() || raw.length()>1_000_000) continue;
            try {
                var root=JSON.readTree(raw);
                if (root==null) continue;
                for (String path: List.of("", "/rawResponse", "/originalResponse", "/response/body", "/body", "/data", "/error")) {
                    JsonNode item=root.at(path);
                    if (item.isTextual() && item.asText().stripLeading().startsWith("{")) item=JSON.readTree(item.asText());
                    if (item==null || !item.isObject()) continue;
                    code(result,"code",item.path("code"));
                    code(result,"reason",item.path("reason"));
                    code(result,"errorCode",item.path("errorCode"));
                    if (!result.has("billable") && item.path("billable").isBoolean()) result.set("billable",item.get("billable"));
                }
            } catch (IOException ignored) { /* 截断或非 JSON 不从文字猜结论。 */ }
            if (result.has("reason") || result.has("errorCode")) break;
        }
        String reason=result.path("reason").asText(result.path("errorCode").asText(""));
        String hint=switch(reason.isEmpty() ? result.path("code").asText() : reason) {
            case "AUTHORIZATION_SFTP_FILE_MISSING" -> "授权书未找到。核对申请的 authorization_path、机构上传目录和上传完成后的文件名";
            case "GUARANTEE_SFTP_FILE_MISSING" -> "担保材料未找到。核对 guarantee_path、机构上传目录和文件发布状态";
            case "AUTHORIZATION_SFTP_READ_FAILED","GUARANTEE_SFTP_READ_FAILED" -> "读取材料失败，核对 SFTP 身份、目录权限和服务可用性";
            default -> "";
        };
        if (!hint.isEmpty()) result.put("next",hint+"。先核对原流水及幂等状态，不自动重放");
        return result;
    }

    private static void code(ObjectNode out, String key, JsonNode value) {
        if (out.has(key) || !(value.isTextual() || value.isIntegralNumber())) return;
        String code=value.asText();
        if (CODE.matcher(code).matches() && !PRIVATE.matcher(code).find()) out.put(key,code);
    }
}
