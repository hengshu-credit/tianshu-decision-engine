package com.hengshucredit.rule.server.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hengshucredit.rule.server.security.ConsoleAccessDeniedException;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** 部署方登记的共享模型和工具，个人配置独立保存。 */
@Component
public final class AiCatalog {
    private static final Set<String> EFFORTS = Set.of("off", "minimal", "low", "medium", "high", "xhigh", "max");
    private static final List<String> DEEPSEEK_EFFORTS = List.of("off", "low", "high", "max");

    public record Model(String id, String model, String baseUrl, String api, String keyEnv, int maxTokens,
                        String provider, List<String> reasoningEfforts, String defaultEffort, String thinkingFormat) {
        private boolean deepSeek() {
            return "api.deepseek.com".equalsIgnoreCase(java.net.URI.create(baseUrl).getHost());
        }

        String format() {
            if (!"openai-completions".equals(api)) return null;
            return thinkingFormat != null ? thinkingFormat : deepSeek() ? "deepseek" : "openai";
        }

        ModelOption option() {
            String group = provider;
            if (group == null || group.isBlank()) {
                group = switch (java.net.URI.create(baseUrl).getHost()) {
                    case "api.deepseek.com" -> "DeepSeek";
                    case "api.openai.com" -> "OpenAI";
                    case "api.anthropic.com" -> "Anthropic";
                    default -> id;
                };
            }
            List<String> levels = reasoningEfforts;
            if (levels == null) {
                boolean known = deepSeek() && (model.startsWith("deepseek-v4") || model.equals("deepseek-flash"));
                levels = known ? DEEPSEEK_EFFORTS : List.of();
            }
            String initial = defaultEffort;
            if (initial == null && !levels.isEmpty()) {
                initial = levels.contains("high") ? "high" : levels.get(0);
            }
            return new ModelOption(id, model, group.strip(), levels, initial);
        }
    }
    public record Tool(String id, String url, String tool, String permission, List<Long> users,
                       String tokenEnv, boolean oauth, boolean readOnly, Long projectId) {}
    public record Workspace(Set<Long> browserUsers, Set<String> browserOrigins, Set<Long> terminalUsers) {}
    public record Config(List<Model> models, List<Tool> tools, Workspace workspace) {}
    public record Capabilities(Set<String> browserOrigins, boolean terminal) {
        Set<String> browserOrigins(Boolean externalNetwork) {
            if (externalNetwork == null || externalNetwork) return browserOrigins == null ? Set.of() : browserOrigins;
            return localOrigins(browserOrigins);
        }

        @com.fasterxml.jackson.annotation.JsonProperty
        public Set<String> localBrowserOrigins() { return localOrigins(browserOrigins); }

        @com.fasterxml.jackson.annotation.JsonProperty
        public Set<String> externalBrowserOrigins() {
            if (browserOrigins == null) return Set.of();
            return browserOrigins.stream().filter(origin -> !isLocalOrigin(origin)).collect(java.util.stream.Collectors.toUnmodifiableSet());
        }

        @com.fasterxml.jackson.annotation.JsonProperty
        public boolean externalNetwork() { return !externalBrowserOrigins().isEmpty(); }

        void require(String kind, String mode) {
            require(kind, mode, null);
        }

        void require(String kind, String mode, Boolean externalNetwork) {
            Set<String> origins = browserOrigins(externalNetwork);
            boolean allowed = "terminal".equals(kind) && terminal
                    || "browser".equals(kind) && !origins.isEmpty()
                    || "auto".equals(kind) && "danger-full-access".equals(mode)
                    && (terminal || !origins.isEmpty());
            boolean browserRead = "browser".equals(kind) && "read-only".equals(mode) && !origins.isEmpty();
            if (!("workspace-write".equals(mode) || "danger-full-access".equals(mode) || browserRead) || !allowed)
                throw new ConsoleAccessDeniedException("当前账户或授权模式不允许使用此工具");
        }
    }
    public record ToolOption(String id, String tool, String url, boolean oauth) {}
    /** 老版控制台只识别 models 中的连接 ID。展示元数据不能包含服务地址及凭据。 */
    public record ModelOption(String id, String name, String provider, List<String> efforts, String defaultEffort) {}
    public record Options(List<String> models, List<ModelOption> modelOptions, List<ToolOption> tools,
                          boolean sftpRead, boolean sftpWrite, boolean sftpExternalRead, Capabilities workspace) {
        @com.fasterxml.jackson.annotation.JsonProperty
        public boolean historyEnabled() { return true; }
        @com.fasterxml.jackson.annotation.JsonProperty
        public boolean extensionsEnabled() { return true; }
    }
    public record ModelAccess(String id, String model, String baseUrl, String api, int maxTokens, String token,
                              List<String> efforts, String reasoningEffort, String thinkingFormat) {}
    public record ToolAccess(String id, String url, String tool, String token, Long projectId, Long accountId) {
        /** 受信参数由服务端最后写入，浏览器与模型均不能指定其他账户或切换已绑定项目。 */
        public java.util.Map<String, Object> arguments(java.util.Map<String, Object> input) {
            var args = new java.util.LinkedHashMap<String, Object>();
            if (input != null) args.putAll(input);
            if (projectId != null) args.put("projectId", projectId.toString());
            if (accountId != null || args.containsKey("accountId")) {
                if (accountId == null) throw new ConsoleAccessDeniedException("未授权的账户参数");
                args.put("accountId", accountId.toString());
            }
            return args;
        }
    }
    private final Environment environment;
    private final Config config;

    public AiCatalog(Environment environment, @Value("${TIANSHU_AI_CONFIG:}") String path) throws IOException {
        this.environment = environment;
        this.config = path.isBlank() ? new Config(List.of(),List.of(),null) : new ObjectMapper().readValue(Path.of(path).toFile(), Config.class);
        if (config.workspace() != null && config.workspace().browserOrigins() != null) {
            for (String origin : config.workspace().browserOrigins()) {
                var uri = java.net.URI.create(origin);
                if (uri.getHost() == null || uri.getRawUserInfo() != null || !origin.equals(uri.getScheme() + "://" + uri.getRawAuthority())
                        || !("https".equals(uri.getScheme()) || ("http".equals(uri.getScheme())
                        && Set.of("127.0.0.1", "localhost").contains(uri.getHost()))))
                    throw new IllegalArgumentException("服务器浏览器仅允许完整 HTTPS 来源或本机测试来源，不含路径和凭据");
            }
        }
        if (config.models() == null || config.tools() == null) throw new IllegalArgumentException("AI 配置须提供 models 和 tools 列表");
        var ids = new java.util.HashSet<String>();
        for (var m : config.models()) {
            check(m.id(),m.baseUrl(),ids);
            if (m.model()==null || m.model().isBlank() || !Set.of("openai-completions","openai-responses","anthropic-messages").contains(m.api()))
                throw new IllegalArgumentException("AI 模型配置错误");
            var option = m.option();
            var levels = option.efforts();
            if (m.thinkingFormat() != null && (!"openai-completions".equals(m.api())
                    || !Set.of("openai", "deepseek").contains(m.thinkingFormat()))) {
                throw new IllegalArgumentException("模型思考协议配置错误：" + m.id());
            }
            if (levels.stream().anyMatch(level -> level == null || !EFFORTS.contains(level))
                    || new HashSet<>(levels).size() != levels.size() || levels.equals(List.of("off"))
                    || (option.defaultEffort() != null && !levels.contains(option.defaultEffort()))
                    || ((m.deepSeek() || "deepseek".equals(m.format())) && !DEEPSEEK_EFFORTS.containsAll(levels))) {
                throw new IllegalArgumentException("模型思考强度配置错误：" + m.id());
            }
        }
        for (var t : config.tools()) {
            check(t.id(),t.url(),ids);
            if (!t.readOnly() || t.users()==null || t.tool()==null || t.tool().isBlank()
                    || !Set.of("rule:view","model:view","variable:view","log:view","billing:view","datasource:view").contains(t.permission())
                    || (t.oauth() && t.tokenEnv()!=null))
                throw new IllegalArgumentException("MCP 仅支持已批准、限定账户与对应查看权限的只读工具");
        }
    }

    private static void check(String id, String url, Set<String> ids) {
        var uri = java.net.URI.create(url);
        if (id==null || !id.matches("[a-zA-Z0-9_.-]{1,64}") || !ids.add(id)
                || uri.getHost()==null || uri.getUserInfo()!=null || uri.getQuery()!=null || uri.getFragment()!=null
                || !("https".equals(uri.getScheme()) || ("http".equals(uri.getScheme()) && Set.of("127.0.0.1","localhost").contains(uri.getHost()))))
            throw new IllegalArgumentException("AI 连接名称或服务地址无效");
    }

    private static boolean isLocalOrigin(String origin) {
        try {
            var host = java.net.URI.create(origin).getHost();
            return host != null && Set.of("localhost", "127.0.0.1", "::1").contains(host.toLowerCase(java.util.Locale.ROOT));
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private static Set<String> localOrigins(Set<String> origins) {
        if (origins == null) return Set.of();
        return origins.stream().filter(AiCatalog::isLocalOrigin).collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    private boolean allowed(Tool tool, ConsoleProjectAccess.Scope scope) {
        if (scope==null || scope.userId()==null || !scope.globalCan(AiController.USE)
                || !tool.users().contains(scope.userId())) return false;
        if (tool.projectId() != null) return scope.allowsProject(tool.projectId()) && scope.can(tool.permission(), tool.projectId());
        return scope.allProjectPermission(tool.permission()) && scope.globalCan(tool.permission());
    }

    Capabilities capabilities(ConsoleProjectAccess.Scope scope) {
        var policy = config.workspace();
        if (policy == null || scope == null || scope.userId() == null || !scope.globalCan(AiController.USE))
            return new Capabilities(Set.of(), false);
        boolean browser = policy.browserUsers() != null && policy.browserUsers().contains(scope.userId());
        return new Capabilities(browser && policy.browserOrigins() != null ? Set.copyOf(policy.browserOrigins()) : Set.of(),
                policy.terminalUsers() != null && policy.terminalUsers().contains(scope.userId()));
    }

    public Options options(ConsoleProjectAccess.Scope scope, boolean read, boolean write) {
        var models = config.models().stream().filter(m -> m.keyEnv() == null || m.keyEnv().isBlank()
                || !environment.getProperty(m.keyEnv(), "").isBlank()).map(Model::option).toList();
        return new Options(models.stream().map(ModelOption::id).toList(), models,
                config.tools().stream().filter(t->allowed(t,scope)).map(t->new ToolOption(t.id(),t.tool(),t.oauth()?t.url():null,t.oauth())).toList(),
                read, write, scope != null && scope.can("sftp:view") && scope.can("sftp:download"), capabilities(scope));
    }

    public ModelAccess model(String id) {
        return model(id, null);
    }

    public ModelAccess model(String id, String reasoningEffort) {
        var m=config.models().stream().filter(row->row.id().equals(id)).findFirst()
                .orElseThrow(()->new IllegalArgumentException("请先配置和选择可用的 AI 模型"));
        var option = m.option();
        String selected = reasoningEffort == null ? option.defaultEffort() : reasoningEffort;
        if (selected != null && !option.efforts().contains(selected))
            throw new IllegalArgumentException("当前模型不支持所选思考强度，请刷新后重试");
        return new ModelAccess(m.id(),m.model(),m.baseUrl(),m.api(),m.maxTokens(),credential(m.keyEnv()),
                option.efforts(), selected, m.format());
    }

    private String credential(String key) {
        if (key==null || key.isBlank()) return "";
        String value=environment.getProperty(key);
        if (value==null || value.isBlank()) throw new IllegalArgumentException("请联系管理员补齐 AI 连接凭据");
        return value;
    }

    public ToolAccess tool(String id, String oauth, ConsoleProjectAccess.Scope scope) {
        if (id==null || id.isBlank()) return null;
        var t=config.tools().stream().filter(row->row.id().equals(id)&&allowed(row,scope)).findFirst()
                .orElseThrow(()->new ConsoleAccessDeniedException("未获授权的 MCP 工具"));
        if (t.oauth() && (oauth==null || oauth.isBlank())) throw new ConsoleAccessDeniedException("请先完成 MCP 授权");
        boolean bindAccount = t.projectId()!=null || Set.of("log:view","billing:view").contains(t.permission());
        return new ToolAccess(t.id(),t.url(),t.tool(),t.oauth()?oauth:credential(t.tokenEnv()),t.projectId(),
                bindAccount ? scope.userId() : null);
    }
}
