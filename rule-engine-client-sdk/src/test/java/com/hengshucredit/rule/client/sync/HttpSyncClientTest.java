package com.hengshucredit.rule.client.sync;

import com.alibaba.fastjson.JSON;
import com.hengshucredit.rule.client.cache.CachedRule;
import org.junit.Test;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;

public class HttpSyncClientTest {

    @Test(timeout = 10000)
    public void readsStatusAndResultOnSeparateConnectionsForNonPersistentHttp10() throws Exception {
        var worker = Executors.newSingleThreadExecutor();
        try (var listener = new ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"))) {
            listener.setSoTimeout(3000);
            var exchange = worker.submit(() -> {
                for (String suffix : new String[]{"", "/result"}) {
                    try (var socket = listener.accept()) {
                        socket.setSoTimeout(3000);
                        var input = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
                        assertEquals("GET /api/rule/runtime/executions/order-1" + suffix + " HTTP/1.1", input.readLine());
                        String header;
                        while ((header = input.readLine()) != null && !header.isEmpty()) { /* consume request headers */ }
                        byte[] body = "{\"code\":\"000000\",\"message\":\"成功\",\"success\":true,\"data\":{\"traceId\":\"order-1\"}}"
                                .getBytes(StandardCharsets.UTF_8);
                        var output = socket.getOutputStream();
                        output.write(("HTTP/1.0 200 OK\r\nContent-Length: " + body.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                        output.write(body);
                        output.flush();
                        // 没有协商 keep-alive。延迟服务端关闭，使错误复用可以稳定复现。
                        assertEquals(-1, input.read());
                    }
                }
                return true;
            });
            var client = new HttpSyncClient("http://127.0.0.1:" + listener.getLocalPort(), 3000);
            assertEquals("order-1", client.readOrder("order-1", false).getString("traceId"));
            assertEquals("order-1", client.readOrder("order-1", true).getString("traceId"));
            exchange.get(4, TimeUnit.SECONDS);
        } finally {
            worker.shutdownNow();
        }
    }

    @Test
    public void mapsRootOutputScriptNamesFromSyncPayload() throws Exception {
        HttpSyncClient client = new HttpSyncClient("http://localhost:8080", 1000);
        Method method = HttpSyncClient.class.getDeclaredMethod(
                "toCachedRule", com.alibaba.fastjson.JSONObject.class);
        method.setAccessible(true);

        CachedRule rule = (CachedRule) method.invoke(client, JSON.parseObject("{"
                + "\"ruleCode\":\"ROOT\"," 
                + "\"revisionId\":22,"
                + "\"artifactDigest\":\"artifact-digest\","
                + "\"outputScriptNames\":[\"decision\",\"notAssigned\"]"
                + "}"));

        assertEquals(Arrays.asList("decision", "notAssigned"), rule.getOutputScriptNames());
        assertEquals(Long.valueOf(22L), rule.getRevisionId());
        assertEquals("artifact-digest", rule.getArtifactDigest());
    }
}
