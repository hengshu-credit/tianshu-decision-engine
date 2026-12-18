package com.hengshucredit.rule.server.transfer;

import com.hengshucredit.rule.server.artifact.Sha256Digests;
import com.hengshucredit.rule.server.mapper.GovernedResourceVersionMapper;
import org.junit.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

public class TransferWorkloadTest {
    @Test public void previewScansEachTargetScopeOnceAndRefreshesBetweenRequests() {
        OfflineProjectBindingTest.metadata();
        var fixture = new OfflineProjectBindingTest.Fixture();
        var reads = new AtomicInteger();
        var queries = new AtomicInteger();
        var mapper = GovernedResourceVersionMapper.class;
        ReflectionTestUtils.setField(fixture.previewService, "governedResourceVersionMapper",
                Proxy.newProxyInstance(mapper.getClassLoader(), new Class<?>[]{mapper}, (proxy, method, args) -> {
                    queries.incrementAndGet();
                    if ("selectByIds".equals(method.getName())) {
                        var ids = (java.util.Collection<?>) args[0];
                        reads.addAndGet(ids.size());
                        return ids.stream().map(fixture.versions::get).toList();
                    }
                    reads.incrementAndGet();
                    return fixture.versions.get(args[0]);
                }));
        var resources = new ArrayList<TransferBundle.Resource>();
        int count = 128;
        for (int i = 1; i <= count; i++) {
            fixture.seed("VARIABLE", 1000L + i, 42L, Map.of("varCode", "var" + i, "varType", "STRING"));
            resources.add(new TransferBundle.Resource("VARIABLE:" + i,
                    Map.of("varCode", "Var" + i, "varType", "STRING", "projectId", 7L), List.of(), List.of()));
        }
        var bytes = new TransferBundleCodec().encode(new TransferBundle(List.of("VARIABLE:1"), resources, List.of()));
        var options = new TransferImportOptions(42L, "PROJECT", "REUSE", "SUFFIX", "_copy", false, null, null, Map.of());
        assertEquals(0, fixture.previewService.preview(bytes, options).get("conflictCount"));
        assertEquals("编码大小写不同的候选只需检查一次", count, reads.get());
        assertEquals("同一批候选应一次读取", 1, queries.get());
        fixture.seed("VARIABLE", 2000L, 42L, Map.of("varCode", "Var3", "varType", "STRING"));
        var conflicts = (List<?>) fixture.previewService.preview(bytes, options).get("conflicts");
        assertEquals(1, conflicts.size());
        assertEquals("VARIABLE:2000", ((TransferConflict) conflicts.get(0)).existingResourceKey());
    }

    @Test public void fileDigestIncludesCentralDirectoryAndTrailingBytesAndModelStaysReadable() throws Exception {
        byte[] weights = new byte[256 * 1024];
        new java.util.Random(42).nextBytes(weights);
        var model = new TransferBundle.Resource("MODEL:1",
                Map.of("modelContent", Base64.getEncoder().encodeToString(weights)), List.of(), List.of());
        var bundle = new TransferBundle(List.of(model.key()), List.of(model), List.of());
        var codec = new TransferBundleCodec();
        var file = Files.createTempFile("transfer-digest-", ".zip");
        try {
            codec.encodeTo(bundle, Map.of(), Files.newOutputStream(file));
            assertArrayEquals(codec.encode(bundle), Files.readAllBytes(file));
            var decoded = codec.decodeDeferred(file);
            assertEquals(Sha256Digests.bytes(Files.readAllBytes(file)), decoded.packageDigest());
            assertArrayEquals(weights, decoded.modelFiles().get(model.key()).getContent());
            Files.write(file, new byte[128 * 1024], java.nio.file.StandardOpenOption.APPEND);
            assertEquals(Sha256Digests.bytes(Files.readAllBytes(file)), codec.decodeDeferred(file).packageDigest());
        } finally {
            Files.deleteIfExists(file);
        }
    }
}
