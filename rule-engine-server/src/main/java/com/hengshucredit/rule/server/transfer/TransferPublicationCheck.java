package com.hengshucredit.rule.server.transfer;

import java.util.*;

/** 在创建审批方案和执行前，按成员检查实际发布集合及其包内上游。不改变用户选择的交付方式。 */
final class TransferPublicationCheck {
    private TransferPublicationCheck() {}

    /** 核对当前鉴权方式实际使用的字段。只返回配置项名称，绝不返回原值。 */
    static List<String> missingAuthentication(TransferResourceType type, Map<String,Object> restored) {
        boolean api = type==TransferResourceType.EXTERNAL_API;
        if (!api && type!=TransferResourceType.EXTERNAL_DATASOURCE) return List.of();
        String mode = Objects.toString(restored.get(api ? "authMode" : "authType"),"NONE").toUpperCase(Locale.ROOT);
        var fields = switch (mode) {
            case "BASIC" -> List.of("username","password");
            case "BEARER" -> List.of("token");
            case "API_KEY" -> List.of("name","value");
            case "TOKEN_API","OAUTH2" -> List.of("tokenUrl");
            default -> List.<String>of();
        };
        if (fields.isEmpty()) return List.of();
        try {
            var raw = restored.get(api ? "authApiConfig" : "authConfig");
            var config = raw instanceof Map<?,?> map ? map : com.hengshucredit.rule.server.artifact.CanonicalJson.readMap(Objects.toString(raw,"{}"));
            for (String field : fields) {
                Object operand = config.get(field);
                if (operand instanceof Map<?,?> expression && "LITERAL".equals(expression.get("kind")))
                    operand = expression.get("value");
                if (operand==null || operand.toString().isBlank()) return List.of("鉴权配置中的 "+field);
            }
            com.hengshucredit.rule.server.service.ExternalApiAuthConfig.validate(
                    com.hengshucredit.rule.server.artifact.CanonicalJson.write(config),null);
            return List.of();
        } catch (RuntimeException invalid) {
            return List.of("有效的 "+mode+" 鉴权配置");
        }
    }

    static void check(Object resources, TransferImportOptions options, boolean submitting) {
        boolean explicit = options.decisions()!=null && options.decisions().rows()!=null;
        if (!explicit && !submitting || !(resources instanceof List<?> rows)) return;
        Map<String,TransferImportDecisions.Row> choices = new HashMap<>();
        if (explicit) for (var choice : options.decisions().rows()) choices.put(choice.key(),choice);
        Map<String,Map<?,?>> indexed = new LinkedHashMap<>();
        var required = new LinkedHashSet<String>();
        var queue = new ArrayDeque<String>();
        for (Object raw : rows) {
            if (!(raw instanceof Map<?,?> row) || !(row.get("key") instanceof String key)
                    || "SKIP".equals(row.get("selectedAction"))) continue;
            indexed.put(key,row);
            var choice = choices.get(key);
            boolean publish = choice == null ? !explicit && (!key.startsWith("RULE:") || Boolean.TRUE.equals(options.publishRules()))
                    : "REUSE".equals(choice.action()) ? choice.latest() : !"DRAFT".equals(choice.delivery());
            if (publish && required.add(key)) queue.add(key);
        }
        while (!queue.isEmpty()) {
            var row = indexed.get(queue.removeFirst());
            if (row==null || Boolean.TRUE.equals(row.get("reused"))) continue;
            if (row.get("dependencyKeys") instanceof Collection<?> dependencies)
                for (Object key : dependencies)
                    if (key instanceof String dependency && required.add(dependency)) queue.add(dependency);
        }
        for (var entry : indexed.entrySet()) {
            String key = entry.getKey();
            var row = entry.getValue();
            if (!required.contains(key) || !(row.get("credentialMissing") instanceof List<?> missing)) continue;
            var choice = choices.get(key);
            String problem;
            if (!missing.isEmpty()) {
                problem = "缺少" + String.join("、",missing.stream().map(String::valueOf).toList()) + "，请补填目标环境配置后重新提交";
            } else if (choice!=null && !"PUBLISH".equals(choice.delivery()) && !"REUSE".equals(choice.action())
                    && !Boolean.TRUE.equals(row.get("reused")) && (row.get("targetId")==null || Boolean.TRUE.equals(row.get("draftOnlyTarget")))) {
                problem = "上游连接尚未发布，请为它选择发布独立版，或将下游改为草稿";
            } else continue;
            String code = Objects.toString(row.get("resourceCode"),key);
            String message = code+"（"+key+"）"+problem;
            if (choice==null) throw new IllegalArgumentException(message);
            throw TransferPlanIssue.resource(choice,Map.of("resourceCode",code),
                    missing.isEmpty() ? "delivery" : "credentials",message);
        }
    }
}
