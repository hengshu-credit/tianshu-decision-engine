package com.hengshucredit.rule.server.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.http.ClassicHttpRequest;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.io.entity.ByteArrayEntity;
import org.apache.hc.core5.util.Timeout;

import java.io.IOException;
import java.net.*;
import java.util.*;

/** 个人供应商使用独立的出站通道。目录和 DSH 推理使用同一地址策略，绝不借用系统供应商密钥。 */
final class AiProviderHttp implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final HttpServer server;
    private final String prefix = "/" + UUID.randomUUID();
    private final String base;
    private final String api;
    private volatile String token;

    static boolean external(InetAddress address) {
        if (address.isSiteLocalAddress() || address.isAnyLocalAddress() || address.isLinkLocalAddress()
                || address.isLoopbackAddress() || address.isMulticastAddress()) return false;
        byte[] bytes = address.getAddress();
        int a = bytes[0] & 255, b = bytes[1] & 255;
        if (bytes.length == 16) return (a & 0xe0) == 0x20 && !(a == 32 && (b == 2 ||
                (b == 1 && ((bytes[2] & 255) < 2 || (bytes[2] == 13 && (bytes[3] & 255) == 184)))));
        return a != 0 && a < 224 && !(a == 100 && b >= 64 && b < 128)
                && !(a == 192 && b == 0) && !(a == 198 && (b == 18 || b == 19))
                && !"168.63.129.16".equals(address.getHostAddress());
    }

    static String baseUrl(String value) {
        URI uri;
        try { uri = URI.create(value == null ? "" : value.strip()); }
        catch (IllegalArgumentException e) { throw new IllegalArgumentException("请填写完整的模型基础地址"); }
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null
                || uri.getPort() == 0 || uri.getPort() > 65535 || uri.getRawQuery() != null || uri.getRawFragment() != null
                || !uri.getRawPath().matches("[a-zA-Z0-9._~/-]*") || uri.getRawPath().contains("..")
                || uri.getPath().matches(".*/(chat/completions|messages|models|responses)/*"))
            throw new IllegalArgumentException("请输入 HTTPS 基础地址，不要包含凭据、参数或具体接口路径");
        return uri.toASCIIString().replaceFirst("/+$", "");
    }

    // 直接把核验过的解析结果交给连接池，连接时不进行第二次域名解析。
    private static CloseableHttpClient client(String base, int timeout) throws IOException {
        String host = URI.create(baseUrl(base)).getHost();
        InetAddress[] addresses = InetAddress.getAllByName(host);
        for (var address : addresses) if (!external(address))
            throw new IOException("个人模型只支持公网 HTTPS，内网服务请由部署方配置");
        DnsResolver resolver = new DnsResolver() {
            public InetAddress[] resolve(String name) throws UnknownHostException {
                if (!host.equalsIgnoreCase(name)) throw new UnknownHostException();
                return addresses.clone();
            }
            public String resolveCanonicalHostname(String name) { return host; }
        };
        var config = ConnectionConfig.custom().setConnectTimeout(Timeout.ofSeconds(8))
                .setSocketTimeout(Timeout.ofSeconds(timeout)).build();
        return HttpClients.custom().disableRedirectHandling().disableCookieManagement().disableAutomaticRetries()
                .setConnectionManager(PoolingHttpClientConnectionManagerBuilder.create()
                        .setDefaultConnectionConfig(config).setDnsResolver(resolver).build()).build();
    }

    private static void auth(ClassicHttpRequest req, String api, String token) {
        if ("anthropic-messages".equals(api)) {
            req.setHeader("anthropic-version", "2023-06-01");
            if (!token.isBlank()) req.setHeader("x-api-key", token);
        } else if (!token.isBlank()) req.setHeader("Authorization", "Bearer " + token);
    }

    static List<String> discover(String base, String api, String token) {
        try (var http = client(base, 15)) {
            var req = new HttpGet(base + "/models");
            auth(req, api, token);
            return http.execute(req, response -> {
                if (response.getCode() != 200 || response.getEntity() == null)
                    throw new IllegalArgumentException("模型目录返回 HTTP " + response.getCode() + "，请检查地址和密钥");
                var bytes = response.getEntity().getContent().readNBytes(2097153);
                if (bytes.length > 2097152) throw new IOException();
                var result = new LinkedHashSet<String>();
                for (var row : JSON.readTree(bytes).path("data")) {
                    String name = row.path("id").asText("");
                    if (AiLibrary.validModel(name)) result.add(name);
                    if (result.size() >= 2000) break;
                }
                if (result.isEmpty()) throw new IllegalArgumentException("未找到模型，可手动添加模型 ID");
                return List.copyOf(result);
            });
        } catch (IOException e) {
            throw new IllegalArgumentException("无法读取公网模型目录，请检查地址、网络或手动添加模型 ID");
        }
    }

    // 每个 DSH 会话只接收本机随机路径上的固定推理请求。实际凭据不会交给 SDK。
    AiProviderHttp(AiCatalog.ModelAccess model) throws IOException {
        base = baseUrl(model.baseUrl());
        api = model.api();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 4);
        server.createContext(prefix, this::forward);
        server.start();
    }

    AiCatalog.ModelAccess bind(AiCatalog.ModelAccess model) {
        if (!base.equals(model.baseUrl()) || !api.equals(model.api())) throw new IllegalArgumentException("模型连接已变化");
        token = model.token();
        // Anthropic SDK 自己追加 /v1/messages，OpenAI 两个协议只追加资源路径。
        String local = "http://127.0.0.1:" + server.getAddress().getPort() + prefix
                + ("anthropic-messages".equals(api) ? "" : "/v1");
        return new AiCatalog.ModelAccess(model.id(),model.model(),local,api,model.maxTokens(),"personal",
                model.efforts(),model.reasoningEffort(),model.thinkingFormat());
    }

    private void forward(HttpExchange request) throws IOException {
        String path = switch (api) {
            case "anthropic-messages" -> "/messages";
            case "openai-responses" -> "/responses";
            default -> "/chat/completions";
        };
        try {
            if (!"POST".equals(request.getRequestMethod()) || !request.getRequestURI().getPath().equals(prefix + "/v1" + path)
                    || request.getRequestHeaders().containsKey("Origin")) {
                request.sendResponseHeaders(403, -1);
                return;
            }
            byte[] body = request.getRequestBody().readNBytes(16 * 1024 * 1024 + 1);
            if (body.length > 16 * 1024 * 1024) { request.sendResponseHeaders(413, -1); return; }
            try (var http = client(base, 120)) {
                boolean anthropic="anthropic-messages".equals(api);
                String beta=anthropic && "beta=true".equals(request.getRequestURI().getRawQuery()) ? "?beta=true" : "";
                var req = new HttpPost(base + path + beta);
                String features=request.getRequestHeaders().getFirst("anthropic-beta");
                if (anthropic && features!=null) req.setHeader("anthropic-beta",features);
                req.setEntity(new ByteArrayEntity(body, ContentType.APPLICATION_JSON));
                req.setHeader("Accept", "application/json, text/event-stream");
                auth(req, api, token);
                http.execute(req, res -> {
                    if (res.getCode() != 200 || res.getEntity() == null) throw new IOException();
                    String type = res.getEntity().getContentType();
                    request.getResponseHeaders().set("Content-Type",
                            type != null && type.contains("text/event-stream") ? "text/event-stream" : "application/json");
                    request.sendResponseHeaders(200, 0);
                    var stream = res.getEntity().getContent();
                    var out = request.getResponseBody();
                    byte[] buffer = new byte[8192];
                    int size = 0;
                    for (int n; (n = stream.read(buffer)) >= 0;) {
                        if ((size += n) > 16 * 1024 * 1024) throw new IOException();
                        out.write(buffer,0,n);
                        out.flush();
                    }
                    return true;
                });
            }
        } catch (IOException | RuntimeException failure) {
            if (request.getResponseCode() < 0) request.sendResponseHeaders(502, -1);
        } finally { request.close(); }
    }

    @Override public void close() { server.stop(0); token = ""; }
}
