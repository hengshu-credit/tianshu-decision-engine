package com.hengshucredit.rule.server.audit;

import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * 根据控制台路径定位操作页面，只保留资源和版本等允许的身份参数，排除测试输入、脚本及凭据。
 *
 * @param module 页面所属的审计模块
 * @param resourceType 从路由识别的资源类型
 * @param resourceId 路径中对应的资源主键，列表页可为空
 * @param label 资源名称不可用时的页面说明
 */
public record ConsoleOperationPage(String module, String resourceType, String resourceId, String label) {
    private static final Set<String> IDS = Set.of("projectId", "ruleId", "definitionId", "sourceId", "versionId", "revisionId");
    private static final Map<String, String> MODULE_NAMES = Map.ofEntries(
            Map.entry("system", "系统配置"),
            Map.entry("project", "项目"), Map.entry("rule", "规则"), Map.entry("variable", "变量"),
            Map.entry("list", "名单"), Map.entry("model", "模型"), Map.entry("function", "函数"),
            Map.entry("database", "数据库"), Map.entry("datasource", "外数"), Map.entry("experiment", "分流实验"),
            Map.entry("billing", "账单"), Map.entry("approval", "审批"), Map.entry("transfer", "迁移"),
            Map.entry("log", "执行日志"), Map.entry("lineage", "血缘"), Map.entry("account", "账户"), Map.entry("dashboard", "看板"));

    /**
     * 校验本地相对路径，重新编码允许的查询参数并限制最终长度。
     *
     * @param value 前端提供的原始页面地址
     * @return 至多 512 个字符的安全页面路径，非法路径返回 null
     */
    public static String sanitize(String value) {
        if (value == null || !value.startsWith("/") || value.startsWith("//") || value.length() > 4096) return null;
        try {
            URI uri = URI.create(value);
            String path = uri.getRawPath();
            if (path == null || path.length() > 380 || path.matches(".*(?i:%0a|%0d|%00).*")) return null;
            StringBuilder result = new StringBuilder(path);
            for (var entry : parameters(value).entrySet()) {
                String pair = (result.indexOf("?") < 0 ? "?" : "&") + entry.getKey() + "=" + URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8);
                if (result.length() + pair.length() <= 512) result.append(pair);
            }
            return result.toString();
        } catch (IllegalArgumentException invalid) { return null; }
    }

    /**
     * 解析查询串，只接受允许的标识、版本、来源类型和焦点参数。
     *
     * @param value 可能带查询串的页面路径
     * @return 按原顺序收集的安全参数，解析失败时返回空映射
     */
    public static Map<String, String> parameters(String value) {
        Map<String, String> selected = new LinkedHashMap<>();
        if (value == null) return selected;
        try {
            String query = URI.create(value).getRawQuery();
            if (query == null) return selected;
            for (String pair : query.split("&")) {
                String[] parts = pair.split("=", 2);
                if (parts.length != 2) continue;
                String key = URLDecoder.decode(parts[0], StandardCharsets.UTF_8), text = URLDecoder.decode(parts[1], StandardCharsets.UTF_8);
                boolean allowed = IDS.contains(key) && text.matches("[0-9]{1,19}")
                        || "version".equals(key) && text.matches("[0-9]{1,10}")
                        || "sourceType".equals(key) && Set.of("REVISION", "VERSION", "WORKSPACE").contains(text)
                        || "focus".equals(key) && text.matches("[A-Za-z][A-Za-z0-9_-]{0,31}");
                if (allowed) selected.put(key, text);
            }
        } catch (IllegalArgumentException ignored) { selected.clear(); }
        return selected;
    }

    /**
     * 根据清理后的路由和允许的身份参数确定页面模块及对应对象。
     *
     * @param value 控制台页面路径，可含查询串
     * @return 识别出的页面定位信息，不支持的页面返回 null
     */
    public static ConsoleOperationPage resolve(String value) {
        String safe = sanitize(value);
        if (safe == null) return null;
        String[] parts = safe.split("\\?", 2)[0].substring(1).split("/");
        String section = parts[0];
        Map<String, String> query = parameters(safe);
        if ("designer".equals(section) && parts.length >= 3) {
            String label = switch (parts[1]) {
                case "table" -> "决策表设计页";
                case "tree" -> "决策树设计页";
                case "flow" -> "决策流设计页";
                case "ruleset" -> "规则集设计页";
                case "cross" -> "交叉表设计页";
                case "score" -> "评分卡设计页";
                case "cross-adv" -> "复杂交叉表设计页";
                case "score-adv" -> "复杂评分卡设计页";
                case "script" -> "QL脚本设计页";
                case "expression" -> "表达式设计页";
                default -> null;
            };
            return label == null ? null : new ConsoleOperationPage("rule", "RULE", id(parts[2]), label);
        }
        if ("test".equals(section)) return new ConsoleOperationPage("rule", "RULE", id(query.getOrDefault("definitionId", query.get("ruleId"))), "规则调试页");
        if ("ai".equals(section)) {
            return parts.length == 1 ? new ConsoleOperationPage("ai", null, null, "AI 工作台") : null;
        }
        if ("ledger".equals(section)) {
            String projectId = id(query.get("projectId"));
            String entryType = projectId == null ? "LEDGER_PAGE" : "LEDGER_PROJECT";
            if (parts.length == 1) return new ConsoleOperationPage("ledger", entryType, projectId, "台账记录页");
            if (!"articles".equals(parts[1])) return null;
            if (parts.length == 3 && "new".equals(parts[2])) return new ConsoleOperationPage("ledger", entryType, projectId, "新建台账文章页");
            String articleId = parts.length >= 3 ? id(parts[2]) : null;
            if (articleId == null) return null;
            if (parts.length == 3) return new ConsoleOperationPage("ledger", "LEDGER_ARTICLE", articleId, "台账文章详情页");
            return parts.length == 4 && "edit".equals(parts[3])
                    ? new ConsoleOperationPage("ledger", "LEDGER_ARTICLE", articleId, "编辑台账文章页") : null;
        }
        if ("sftp".equals(section)) {
            String label = parts.length == 1 ? "SFTP数据源配置页"
                    : parts.length == 2 && "logs".equals(parts[1]) ? "SFTP查询日志页" : null;
            return label == null ? null : new ConsoleOperationPage("sftp", "SFTP", null, label);
        }
        String name = MODULE_NAMES.get(section);
        if (name == null) return null;
        String module = "variable".equals(section) ? "field" : section;
        String type = switch (section) {
            case "system" -> "SYSTEM_SETTING";
            case "project" -> "PROJECT";
            case "rule" -> "RULE";
            case "list" -> "LIST_LIBRARY";
            case "model" -> "MODEL";
            case "database" -> "DATABASE";
            case "experiment" -> "EXPERIMENT";
            case "approval" -> "APPROVAL_REQUEST";
            case "datasource" -> parts.length > 1 && "api".equals(parts[1]) ? "EXTERNAL_API" : "EXTERNAL_DATASOURCE";
            default -> null;
        };
        String targetId = parts.length > 1 ? id(parts[parts.length - 1]) : null;
        String label = name + (targetId == null ? "管理页" : "详情页");
        if ("datasource".equals(section) && parts.length > 1) label = ("api".equals(parts[1]) ? "外数 API" : "外数数据源") + "详情页";
        if (parts.length > 1 && "new".equals(parts[parts.length - 1])) label = "新建" + name + "页";
        if ("dashboard".equals(section)) label = parts.length > 1 ? "看板设置页" : "数据看板";
        return new ConsoleOperationPage(module, type, targetId, label);
    }

    /**
     * 筛选页面路径中的资源主键文本，拒绝零值和前导零。
     *
     * @param value 路径分段或查询参数中的标识
     * @return 合法的正整数字符串，无效时为 null
     */
    private static String id(String value) { return value != null && value.matches("[1-9][0-9]{0,18}") ? value : null; }
}
