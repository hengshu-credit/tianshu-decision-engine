package com.hengshucredit.rule.client.cache;

import com.alibaba.fastjson.JSON;
import com.hengshucredit.rule.client.sync.HttpSyncClient;
import com.hengshucredit.rule.core.engine.QLExpressEngine;
import com.sun.net.httpserver.HttpServer;
import org.junit.Assume;
import org.junit.Test;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

public class SnapshotPreparationBenchmarkTest {
    @Test
    public void measureFullHttpSnapshotsAtCapacityTen() throws Exception {
        Assume.assumeTrue(Boolean.getBoolean("sdk.snapshot.benchmark"));
        var engine = new QLExpressEngine();
        var prepares = new AtomicInteger();
        // 此独立 runner 不执行其他脚本，新 PreparedScript 对象对应一次成功的实际解析。
        Set<QLExpressEngine.PreparedScript> compiled = Collections.newSetFromMap(new IdentityHashMap<>());
        var cache = new L1MemoryCache(10, rule -> {
            prepares.incrementAndGet();
            var script = engine.prepare(rule.getCompiledScript());
            compiled.add(script);
            rule.setPreparedScript(script);
        });
        var payload = new AtomicReference<byte[]>();
        var sentBytes = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/rule/sync/all", exchange -> {
            byte[] bytes = payload.get();
            exchange.sendResponseHeaders(200, bytes.length);
            try (var body = exchange.getResponseBody()) { body.write(bytes); }
            sentBytes.addAndGet(bytes.length);
        });
        server.start();
        try {
            var http = new HttpSyncClient("http://127.0.0.1:" + server.getAddress().getPort(), 5000);
            var rows = new ArrayList<CachedRule>();
            for (int i = 0; i < 1000; i++) rows.add(rule(i, 1, i));
            var lock = L1MemoryCache.class.getDeclaredField("cacheLock");
            lock.setAccessible(true);
            int[] expected = {10, 0, 2};
            for (int step = 0; step < expected.length; step++) {
                if (step == 2) {
                    rows.set(0, rule(1000, 1, 1000));
                    rows.set(1, rule(1, 2, 1001));
                }
                byte[] body = JSON.toJSONBytes(Map.of("code", "000000", "message", "成功", "success", true, "data", rows));
                payload.set(body);
                int before = prepares.get(), beforeCompile = compiled.size();
                var rules = http.fetchAll();
                assertNotNull(rules);
                long heldNanos;
                synchronized (lock.get(cache)) {
                    long start = System.nanoTime();
                    cache.replaceSnapshot(rules);
                    heldNanos = System.nanoTime() - start;
                }
                System.out.printf("SDK_SNAPSHOT phase=%d responseBytes=%d prepares=%d compiles=%d lockUs=%d%n",
                        step, body.length, prepares.get() - before, compiled.size() - beforeCompile, heldNanos / 1000);
                assertEquals(expected[step], prepares.get() - before);
                assertEquals(expected[step], compiled.size() - beforeCompile);
                assertEquals(10, cache.size());
            }
            assertTrue(sentBytes.get() > 0);
            assertNull(cache.get("R0"));
            assertEquals(1001, engine.execute(cache.get("R1").getPreparedScript(), Map.of(), false).getResult());
            var fixed = rule(1, 1, 1);
            fixed.setFixedVersion(true);
            fixed.setVersionBindingId(81L);
            cache.replaceSnapshot(List.of(rows.get(1), fixed));
            assertEquals(1, engine.execute(cache.getById(2L, 81L).getPreparedScript(), Map.of(), false).getResult());
            assertEquals(1001, engine.execute(cache.getById(2L, null).getPreparedScript(), Map.of(), false).getResult());
        } finally { server.stop(0); }
    }

    private CachedRule rule(int index, int version, int value) {
        var rule = new CachedRule();
        rule.setDefinitionId((long) index + 1);
        rule.setRuleCode("R" + index);
        rule.setVersion(version);
        rule.setArtifactDigest("artifact-" + index + "-" + version);
        rule.setCompiledScript("return " + value + ";");
        return rule;
    }
}
