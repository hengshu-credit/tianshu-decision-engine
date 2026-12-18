package com.hengshucredit.rule.server.transfer;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.hengshucredit.rule.model.entity.GovernedResource;
import com.hengshucredit.rule.model.entity.GovernedResourceVersion;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.artifact.Sha256Digests;
import com.hengshucredit.rule.server.governance.GovernedResourceAdapterRegistry;
import com.hengshucredit.rule.server.mapper.GovernedResourceMapper;
import com.hengshucredit.rule.server.mapper.GovernedResourceVersionMapper;
import org.junit.BeforeClass;
import org.junit.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

/** 使用合成 ZIP 和实际迁移服务，在持久层边界计数，批量查询刻意逆序返回。 */
public class TransferScaleTest {
    @BeforeClass public static void metadata() { OfflineProjectBindingTest.metadata(); }

    @Test public void importLooksUpEachTargetScopeOnceAndRetainsExactIdentity() {
        var fixture = new OfflineProjectBindingTest.Fixture();
        var catalog = new Catalog(160);
        catalog.install(fixture.service);
        var inputs = new ArrayList<TransferBundle.Resource>();
        for (int i = 1; i <= 160; i++) {
            inputs.add(new TransferBundle.Resource("VARIABLE:" + i,
                    Map.of("projectId", 7, "varCode", "v" + i, "varType", "STRING"), List.of(), List.of()));
        }
        var bytes = new TransferBundleCodec().encode(new TransferBundle(List.of("VARIABLE:1"), inputs, List.of()));
        var options = new TransferImportOptions(42L, "PROJECT", "REUSE", "REUSE", "", false, null, null, Map.of());
        var result = fixture.service.apply(bytes, options, "tester");
        var ids = (Map<?, ?>) result.get("resourceIdMapping");
        for (int i = 1; i <= 160; i++) assertEquals(10000L + i, ids.get("VARIABLE:" + i));
        assertTrue(fixture.drafts.isEmpty());
        assertEquals("同一范围不应为每项重新扫描", 1, catalog.pointers);
        assertTrue("版本查询应分批读取", catalog.reads < 10);
        catalog.rows.clear();
        fixture.service.apply(bytes, options, "tester");
        assertEquals("下次导入必须重新读取目标", 160, fixture.drafts.size());
        assertEquals("本批新建不同编码无需重复查全表", 2, catalog.pointers);
    }

    @Test public void exportBatchesProductionVersionsAcrossLargeCollections() {
        for (int size : List.of(354, 708, 1062)) {
            var catalog = new Catalog(size);
            var service = catalog.exporter();
            var decoded = new TransferBundleCodec().decode(service.export(catalog.roots)).bundle();
            assertEquals(size, decoded.resources().size());
            for (int i = 1; i <= size; i++) {
                var item = decoded.resources().get(i - 1);
                assertEquals("VARIABLE:" + (10000L + i), item.key());
                assertEquals("v" + i, item.configuration().get("varCode"));
            }
            assertTrue("生产指针查询数 " + catalog.pointers, catalog.pointers <= (size + 127) / 128);
            assertTrue("版本查询数 " + catalog.reads, catalog.reads <= (size + 127) / 128);
        }
    }

    @Test public void repeatedCodesObserveNewAndRenamedVersionsOnlyInTheRightProject() {
        var fixture = new OfflineProjectBindingTest.Fixture();
        var catalog = new Catalog(2);
        catalog.rows.get(1).setProjectId(99L);
        catalog.version(2, 20002L, "v1");
        catalog.install(fixture.service);
        var snapshots = new TransferSnapshots(
                (GovernedResourceMapper) ReflectionTestUtils.getField(fixture.service, "governedResourceMapper"),
                (GovernedResourceVersionMapper) ReflectionTestUtils.getField(fixture.service, "governedResourceVersionMapper"));
        assertEquals(Long.valueOf(10001L), snapshots.variable(42L, "v1").resource().getResourceId());
        assertEquals(Long.valueOf(10002L), snapshots.variable(99L, "v1").resource().getResourceId());
        assertNull(snapshots.variable(42L, "V1"));
        catalog.version(1, 20003L, "V1");
        catalog.rows.get(0).setEffectiveVersionId(20003L);
        snapshots.variableWritten(42L, "V1", 10001L);
        assertNull(snapshots.variable(42L, "v1"));
        assertEquals(Long.valueOf(20003L), snapshots.variable(42L, "V1").version().getId());
        assertEquals(Long.valueOf(20002L), snapshots.variable(99L, "v1").version().getId());

        var inserted = new GovernedResource();
        inserted.setResourceType("VARIABLE");
        inserted.setProjectId(42L);
        inserted.setResourceId(10003L);
        inserted.setEffectiveVersionId(20004L);
        catalog.rows.add(inserted);
        catalog.version(3, 20004L, "other");
        snapshots.variableWritten(42L, "other", null);
        assertEquals(Long.valueOf(10003L), snapshots.variable(42L, "other").resource().getResourceId());
    }

    @Test public void bulkExportStillChecksOwnerDigestAndExplicitVersions() {
        var catalog = new Catalog(4);
        var service = catalog.exporter();
        var extra = catalog.version(1, 90001L, "fixed");
        catalog.roots.set(0, new TransferRootRequest("VARIABLE", 10001L, "FIXED", extra.getId()));
        var result = new TransferBundleCodec().decode(service.export(catalog.roots)).bundle();
        assertEquals("fixed", result.resources().get(0).configuration().get("varCode"));
        extra.setResourceId(10002L);
        assertThrows(IllegalArgumentException.class, () -> service.export(catalog.roots));
        extra.setResourceId(10001L);
        catalog.versions.get(20003L).setSnapshotJson("{}");
        assertThrows(IllegalArgumentException.class, () -> service.export(catalog.roots));
    }

    private static final class Catalog {
        final List<TransferRootRequest> roots = new ArrayList<>();
        final List<GovernedResource> rows = new ArrayList<>();
        final Map<Long, GovernedResourceVersion> versions = new HashMap<>();
        int pointers;
        int reads;

        Catalog(int count) {
            for (int i = 1; i <= count; i++) {
                var row = new GovernedResource();
                row.setResourceType("VARIABLE");
                row.setResourceId(10000L + i);
                row.setProjectId(42L);
                row.setEffectiveStatus("ACTIVE");
                row.setEffectiveVersionId(20000L + i);
                rows.add(row);
                roots.add(new TransferRootRequest("VARIABLE", row.getResourceId()));
                version(i, row.getEffectiveVersionId(), "v" + i);
            }
        }

        GovernedResourceVersion version(int index, long id, String code) {
            var v = new GovernedResourceVersion();
            v.setId(id);
            v.setResourceType("VARIABLE");
            v.setResourceId(10000L + index);
            v.setEffectiveStatus("ACTIVE");
            v.setSnapshotJson(CanonicalJson.write(Map.of("varCode", code, "varType", "STRING", "projectId", 42)));
            v.setSnapshotDigest(Sha256Digests.text(v.getSnapshotJson()));
            versions.put(id, v);
            return v;
        }

        OfflineResourceTransferService exporter() {
            var service = new OfflineResourceTransferService();
            var adapter = new OfflineResourceTransferServiceTest.StubAdapter("VARIABLE", Map.of(), List.of());
            ReflectionTestUtils.setField(service, "adapterRegistry", new GovernedResourceAdapterRegistry(List.of(adapter)));
            install(service);
            return service;
        }

        void install(Object service) {
            var loader = getClass().getClassLoader();
            ReflectionTestUtils.setField(service, "governedResourceMapper", Proxy.newProxyInstance(loader,
                    new Class<?>[]{GovernedResourceMapper.class}, (p, m, args) -> {
                        pointers++;
                        var query = (LambdaQueryWrapper<?>) args[0];
                        query.getSqlSegment();
                        var values = query.getParamNameValuePairs().values();
                        var matches = rows.stream().filter(r -> values.contains(r.getResourceType())
                                && (values.contains(r.getProjectId()) || values.contains(r.getResourceId()))).toList();
                        return "selectOne".equals(m.getName()) ? matches.get(0) : matches;
                    }));
            ReflectionTestUtils.setField(service, "governedResourceVersionMapper", Proxy.newProxyInstance(loader,
                    new Class<?>[]{GovernedResourceVersionMapper.class}, (p, m, args) -> {
                        reads++;
                        if ("selectById".equals(m.getName())) return versions.get(args[0]);
                        if (!"selectByIds".equals(m.getName())) throw new AssertionError(m.getName());
                        var values = new ArrayList<GovernedResourceVersion>();
                        for (Object id : (Collection<?>) args[0]) if (versions.containsKey(id)) values.add(versions.get(id));
                        Collections.reverse(values);
                        return values;
                    }));
        }
    }
}
