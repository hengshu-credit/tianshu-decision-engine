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

public final class SupplierHttp {
    private static final int LIMIT = 256 * 1024;

    private SupplierHttp() {}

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

    public static boolean equal(String a, String b) {
        return a != null
                && b != null
                && MessageDigest.isEqual(
                        a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    public static String basicUser(HttpExchange x, String user, String secret) {
        String expected =
                "Basic "
                        + Base64.getEncoder()
                                .encodeToString(
                                        (user + ":" + secret).getBytes(StandardCharsets.UTF_8));
        return equal(expected, x.getRequestHeaders().getFirst("Authorization")) ? user : null;
    }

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
