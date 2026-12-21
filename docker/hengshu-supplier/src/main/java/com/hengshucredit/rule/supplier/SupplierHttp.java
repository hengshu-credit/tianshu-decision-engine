package com.hengshucredit.rule.supplier;

import com.fasterxml.jackson.core.type.TypeReference;
import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 供应商接口共用的 HTTP 编解码与认证辅助方法，统一请求大小限制、JSON 检查和禁止缓存的响应头。
 */
public final class SupplierHttp {
    private static final int LIMIT = 256 * 1024;

    /**
     * 限制实例化，模拟供应商的 HTTP 接口复用静态编解码逻辑。
     */
    private SupplierHttp() {}

    /** 只记录注册路由，查询参数、认证和业务报文不进入服务日志。 */
    static void register(com.sun.net.httpserver.HttpServer server, String route,
                         com.sun.net.httpserver.HttpHandler handler) {
        server.createContext(route, exchange -> {
            String request = exchange.getRequestHeaders().getFirst("X-Tianshu-Request-Id");
            String parent = exchange.getRequestHeaders().getFirst("X-Tianshu-Parent-Span");
            long start = System.nanoTime();
            try {
                handler.handle(exchange);
            } finally {
                if (request != null && request.matches("[a-f0-9]{32}")) {
                    var event = new LinkedHashMap<String, Object>();
                    event.put("event_type", "http_in");
                    event.put("request_id", request);
                    event.put("span_id", java.util.UUID.randomUUID().toString().replace("-", ""));
                    if (parent != null && parent.matches("[a-f0-9]{32}")) event.put("parent_span_id", parent);
                    event.put("url_path", route);
                    event.put("http_method", exchange.getRequestMethod());
                    event.put("status_code", exchange.getResponseCode() < 0 ? 500 : exchange.getResponseCode());
                    event.put("elapsed_ms", (System.nanoTime()-start)/1_000_000);
                    try {
                        System.out.println("TIANSHU_EVENT " + LOG_JSON.writeValueAsString(event));
                    } catch (com.fasterxml.jackson.core.JsonProcessingException ignored) {
                        System.err.println("TIANSHU_EVENT_FORMAT_ERROR");
                    }
                }
            }
        });
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper LOG_JSON =
            new com.fasterxml.jackson.databind.ObjectMapper();

    /**
     * 限量读取请求正文，按单一 JSON 对象解析并拒绝重复键和多余内容。
     *
     * @param exchange 当前HTTP请求与响应上下文
     * @param context 供应商服务运行上下文
     * @return 已解析的业务字段
     * @throws IOException 无法读取请求体
     */
    public static Map<String, Object> body(HttpExchange exchange, SupplierContext context)
            throws IOException {
        byte[] bytes = exchange.getRequestBody().readNBytes(LIMIT + 1);
        if (bytes.length > LIMIT) throw new IllegalArgumentException("BODY_TOO_LARGE");
        try {
            Map<String, Object> result =
                    context.json()
                            .readerFor(new TypeReference<Map<String, Object>>() {})
                            .with(
                                    com.fasterxml.jackson.databind.DeserializationFeature
                                            .FAIL_ON_TRAILING_TOKENS)
                            .with(
                                    com.fasterxml.jackson.core.JsonParser.Feature
                                            .STRICT_DUPLICATE_DETECTION)
                            .readValue(bytes);
            if (result == null) throw new IllegalArgumentException("INVALID_JSON");
            return result;
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            throw new IllegalArgumentException("INVALID_JSON");
        }
    }

    /**
     * 按 UTF-8 JSON 返回数据并设置禁止缓存，完成后关闭输出流。
     *
     * @param exchange 当前HTTP请求与响应上下文
     * @param context 供应商服务运行上下文
     * @param status 本次HTTP响应状态码
     * @param data 准备返回的业务字段
     * @throws IOException 响应编码或写入失败
     */
    public static void send(
            HttpExchange exchange, SupplierContext context, int status, Map<String, ?> data)
            throws IOException {
        byte[] bytes = context.json().writeValueAsBytes(data);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=UTF-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(status, bytes.length);
        try (var out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    /**
     * 对两个非空文本的 UTF-8 字节进行等值检查。
     *
     * @param a 收到的值
     * @param b 预期值
     * @return 两侧都存在且内容一致时为 true
     */
    public static boolean equal(String a, String b) {
        return a != null
                && b != null
                && MessageDigest.isEqual(
                        a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 将当前机构的预期 Basic 凭据与请求头比对。
     *
     * @param x 当前HTTP请求与响应上下文
     * @param user 预期的接入账号
     * @param secret 该账号的认证口令
     * @return 校验通过的用户名，失败时为 null
     */
    public static String basicUser(HttpExchange x, String user, String secret) {
        String expected =
                "Basic "
                        + Base64.getEncoder()
                                .encodeToString(
                                        (user + ":" + secret).getBytes(StandardCharsets.UTF_8));
        return equal(expected, x.getRequestHeaders().getFirst("Authorization")) ? user : null;
    }

    /**
     * 按 UTF-8 解析并解码查询参数，拒绝重复键和缺少等号的参数。
     *
     * @param x 当前HTTP请求与响应上下文
     * @return 按请求顺序排列的查询字段，无查询串时为空
     */
    public static Map<String, String> query(HttpExchange x) {
        Map<String, String> result = new LinkedHashMap<>();
        String raw = x.getRequestURI().getRawQuery();
        if (raw == null || raw.isBlank()) return result;
        for (String item : raw.split("&")) {
            String[] pair = item.split("=", 2);
            String name = URLDecoder.decode(pair[0], StandardCharsets.UTF_8);
            if (pair.length != 2
                    || result.putIfAbsent(name, URLDecoder.decode(pair[1], StandardCharsets.UTF_8))
                            != null) throw new IllegalArgumentException("INVALID_QUERY");
        }
        return result;
    }
}
