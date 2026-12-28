package com.hengshucredit.rule.client.sync;

import com.alibaba.fastjson.JSON;
import org.junit.Test;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;

public class HttpSyncReconnectTest {

    @Test(timeout = 20000)
    public void reusesConnectionWithinSyncButReleasesItBeforeNextHeartbeat() throws Exception {
        var worker = Executors.newSingleThreadExecutor();
        try (var listener = new ServerSocket(0, 3, InetAddress.getByName("127.0.0.1"))) {
            listener.setSoTimeout(4000);
            var exchange = worker.submit(() -> {
                try (var socket = listener.accept()) {
                    socket.setSoTimeout(10000);
                    var input = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
                    for (String path : java.util.List.of("functions/all", "all")) {
                        assertEquals("GET /api/rule/sync/" + path + " HTTP/1.1", input.readLine());
                        String header;
                        while ((header = input.readLine()) != null && !header.isEmpty()) { /* read headers */ }
                        byte[] body = JSON.toJSONBytes(com.hengshucredit.rule.model.ApiResponse.ok(java.util.List.of()));
                        var output = socket.getOutputStream();
                        output.write(("HTTP/1.1 200 OK\r\nConnection: keep-alive\r\nContent-Length: "
                                + body.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                        output.write(body);
                        output.flush();
                    }
                    // 服务端不主动断开，确认客户端主动回收，避免连接寿命与五分钟心跳竞争。
                    return input.read();
                }
            });
            var client = new HttpSyncClient("http://127.0.0.1:" + listener.getLocalPort(), 3000);
            assertEquals(java.util.List.of(), client.fetchFunctionsAll());
            assertEquals(java.util.List.of(), client.fetchAll());
            assertEquals(Integer.valueOf(-1), exchange.get(12, TimeUnit.SECONDS));
        } finally {
            worker.shutdownNow();
        }
    }

    @Test(timeout = 10000)
    public void retriesDisconnectedFunctionGetOnceWithFreshAuthentication() throws Exception {
        var worker = Executors.newSingleThreadExecutor();
        try (var listener = new ServerSocket(0, 3, InetAddress.getByName("127.0.0.1"))) {
            listener.setSoTimeout(3000);
            var signatures = new java.util.concurrent.atomic.AtomicInteger();
            var authenticator = new com.hengshucredit.rule.client.auth.ClientRequestAuthenticator("http://localhost", 3000, null) {
                @Override public okhttp3.Request authenticate(okhttp3.Request request) {
                    return request.newBuilder().header("X-Test-Nonce", "" + signatures.incrementAndGet()).build();
                }
            };
            var exchange = worker.submit(() -> {
                for (int attempt = 1; attempt <= 2; attempt++) {
                    try (var socket = listener.accept()) {
                        socket.setSoTimeout(3000);
                        var input = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
                        assertEquals("GET /api/rule/sync/functions/all HTTP/1.1", input.readLine());
                        String header, nonce = null;
                        while ((header = input.readLine()) != null && !header.isEmpty()) {
                            if (header.startsWith("X-Test-Nonce: ")) nonce = header.substring("X-Test-Nonce: ".length());
                        }
                        assertEquals(String.valueOf(attempt), nonce);
                        if (attempt == 1) continue; // 第一次读完请求即断开，不返回响应头。
                        byte[] body = JSON.toJSONBytes(com.hengshucredit.rule.model.ApiResponse.ok(
                                java.util.List.of(java.util.Map.of("funcCode", "getScore"))));
                        var output = socket.getOutputStream();
                        output.write(("HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: " + body.length + "\r\n\r\n")
                                .getBytes(StandardCharsets.US_ASCII));
                        output.write(body);
                        output.flush();
                    }
                }
                return true;
            });
            var client = new HttpSyncClient("http://127.0.0.1:" + listener.getLocalPort(), 3000, authenticator);
            var functions = client.fetchFunctionsAll();
            assertEquals(2, signatures.get());
            assertEquals("getScore", functions.get(0).getString("funcCode"));
            exchange.get(4, TimeUnit.SECONDS);
        } finally {
            worker.shutdownNow();
        }
    }

    @Test(timeout = 10000)
    public void persistentDisconnectIsBoundedAndExecutionPostIsNeverReplayed() throws Exception {
        var worker = Executors.newSingleThreadExecutor();
        try (var listener = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            listener.setSoTimeout(3000);
            var requests = new java.util.concurrent.CopyOnWriteArrayList<String>();
            var exchange = worker.submit(() -> {
                while (!listener.isClosed()) {
                    try (var socket = listener.accept()) {
                        socket.setSoTimeout(3000);
                        var input = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
                        requests.add(input.readLine());
                        String header;
                        while ((header = input.readLine()) != null && !header.isEmpty()) { /* read headers */ }
                    } catch (java.net.SocketException e) {
                        if (!listener.isClosed()) throw e;
                    }
                }
                return true;
            });
            var client = new HttpSyncClient("http://127.0.0.1:" + listener.getLocalPort(), 2000);
            org.junit.Assert.assertNull(client.fetchFunctions(7));
            org.junit.Assert.assertThrows(com.hengshucredit.rule.client.http.RuleHttpException.class,
                    () -> client.executeRule("RISK", java.util.Map.of(), "test"));
            listener.close();
            exchange.get(4, TimeUnit.SECONDS);
            assertEquals(java.util.List.of("GET /api/rule/sync/functions/7 HTTP/1.1",
                    "GET /api/rule/sync/functions/7 HTTP/1.1", "POST /api/rule/sync/execute/RISK HTTP/1.1"), requests);
        } finally {
            worker.shutdownNow();
        }
    }
}
