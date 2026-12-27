package com.hengshucredit.rule.server.service.python;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.hengshucredit.rule.model.entity.GovernedResource;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.governance.ApprovalApplyContext;
import com.hengshucredit.rule.server.governance.GovernanceApprovalService;
import com.hengshucredit.rule.server.governance.GovernanceImpactService;
import com.hengshucredit.rule.server.governance.GovernedResourceAdapter;
import com.hengshucredit.rule.server.governance.ResourceSnapshot;
import com.hengshucredit.rule.server.security.ConsoleAccessDeniedException;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import org.junit.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.Assert.*;

public class PythonEnvironmentRegistryTest {
    @Test public void deleteOnlySelectedVersionAndIgnoreStaleCatalogUntilExplicitRebuild() throws Exception {
        var db = new JdbcTemplate(new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", ""));
        try {
            String sql = new ClassPathResource("sql/schema.sql").getContentAsString(StandardCharsets.UTF_8);
            for (String table : List.of("governed_resource","rule_python_environment_version")) {
                String create = sql.substring(sql.indexOf("CREATE TABLE IF NOT EXISTS `" + table + "`"));
                db.execute(create.substring(0,create.indexOf("ENGINE=InnoDB")));
            }
            db.execute("CREATE TABLE rule_model_version(python_environment_version_key CHAR(64))");
            var registry = new PythonEnvironmentRegistry(db, new ConsoleProjectAccess(), "");
            var service = new GovernanceApprovalService() {
                @Override protected GovernedResourceAdapter requireAdapter(String type) { return registry; }
                @Override protected GovernedResource findResource(String type, Long id) {
                    var resource = new GovernedResource();
                    resource.setResourceId(id);
                    resource.setEffectiveStatus(db.queryForObject("SELECT effective_status FROM governed_resource WHERE resource_id=?", String.class, id));
                    return resource;
                }
                @Override protected void persistResource(GovernedResource resource) {
                    db.update("UPDATE governed_resource SET effective_status=? WHERE resource_id=?", resource.getEffectiveStatus(), resource.getResourceId());
                }
            };
            ReflectionTestUtils.setField(service, "impactService", new GovernanceImpactService(null));
            String key = "1".repeat(64);
            var catalog = new JSONArray();
            for (String id : List.of(key, "2".repeat(64))) {
                var row = new JSONObject();
                row.put("id", id); row.put("name", "CPU"); row.put("envDigest", "a".repeat(64));
                row.put("baseProfileDigest", "b".repeat(64)); row.put("catalogRevision", 2L);
                catalog.add(row);
            }
            var first = registry.observe(null, catalog, true).getJSONObject(0);
            long id = first.getLongValue("resourceId");
            var snapshot = registry.loadEffective(id);
            db.update("INSERT INTO rule_model_version VALUES (?)", key);
            assertTrue(assertThrows(IllegalArgumentException.class, () -> service.deleteResource("PYTHON_ENVIRONMENT", id, "owner"))
                    .getMessage().contains("模型"));
            db.update("DELETE FROM rule_model_version");
            assertTrue(service.deleteResource("PYTHON_ENVIRONMENT", id, "owner").deleted());
            assertThrows(IllegalArgumentException.class, () -> registry.requireVisible(key));
            assertThrows(IllegalArgumentException.class, () -> registry.normalizeDraft(snapshot));
            for (long stale : List.of(2L, 1L, 0L)) {
                catalog.getJSONObject(0).put("catalogRevision", stale);
                var visible = registry.observe(17L, catalog, true);
                assertEquals(1, visible.size());
                assertEquals("2".repeat(64), visible.getJSONObject(0).getString("id"));
            }
            catalog.getJSONObject(0).put("catalogRevision", 3L);
            var rebuilt = registry.observe(null, catalog, true);
            assertEquals(2, rebuilt.size());
            assertEquals("BUILT", rebuilt.getJSONObject(0).getString("state"));
            assertEquals(snapshot.snapshotJson(), registry.loadEffective(id).snapshotJson());
            assertThrows(IllegalArgumentException.class, () -> registry.requireActive(null, key));
            registry.apply(new ApprovalApplyContext(1L,id,1,"CREATE",snapshot,"reviewer",null));
            assertThrows(IllegalArgumentException.class, () -> registry.apply(new ApprovalApplyContext(2L,id,2,"DELETE",snapshot,"reviewer",null)));
            registry.apply(new ApprovalApplyContext(2L,id,2,"DISABLE",snapshot,"reviewer",null));
            assertEquals("DELETED", registry.apply(new ApprovalApplyContext(3L,id,3,"DELETE",snapshot,"reviewer",null)).effectiveStatus());
            db.update("UPDATE governed_resource SET effective_status='DELETED',effective_version_id=33,effective_version_no=3 WHERE resource_id=?", id);
            assertEquals(1, registry.observe(null, catalog, true).size());
            catalog.getJSONObject(0).put("catalogRevision", 4L);
            assertEquals("BUILT", registry.observe(null, catalog, true).getJSONObject(0).getString("state"));
            assertNull(db.queryForObject("SELECT effective_version_id FROM governed_resource WHERE resource_id=?", Long.class, id));
            assertTrue(service.deleteResource("PYTHON_ENVIRONMENT", id, "owner").deleted());
        } finally { db.execute("DROP ALL OBJECTS"); }
    }

    @Test public void immutableBuildNeedsApprovalAndRetirementOnlyRevokesNewBindings() throws Exception {
        var db = new JdbcTemplate(new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", ""));
        try {
            String sql=new ClassPathResource("sql/schema.sql").getContentAsString(StandardCharsets.UTF_8);
            for (String table : List.of("governed_resource","rule_python_environment_version")) {
                String create=sql.substring(sql.indexOf("CREATE TABLE IF NOT EXISTS `" + table + "`"));
                db.execute(create.substring(0,create.indexOf("ENGINE=InnoDB")));
            }
            String key = "3".repeat(64);
            var registry = new PythonEnvironmentRegistry(db,new ConsoleProjectAccess(),"");
            JSONObject manifest=new JSONObject();
            manifest.put("id",key); manifest.put("name","risk"); manifest.put("projectId",7);
            manifest.put("envDigest","a".repeat(64)); manifest.put("baseProfileDigest","b".repeat(64));
            manifest.put("requirements",List.of()); manifest.put("dependencies",List.of("numpy==2.1.0"));
            JSONArray catalog = new JSONArray(); catalog.add(manifest);
            assertTrue(registry.observe(7L,catalog,false).isEmpty());
            var item=registry.observe(7L,catalog,true).getJSONObject(0);
            assertEquals("BUILT",item.getString("state"));
            long id=item.getLongValue("resourceId");
            assertThrows(IllegalArgumentException.class,()->registry.requireActive(7L,key));
            var snapshot=registry.loadEffective(id);
            var forged=JSON.parseObject(snapshot.snapshotJson()); forged.put("projectId",8L);
            assertThrows(IllegalArgumentException.class,()->registry.normalizeDraft(ResourceSnapshot.ofJson(CanonicalJson.write(forged))));
            assertThrows(IllegalArgumentException.class,()->registry.apply(new ApprovalApplyContext(19L,id+1,1,"CREATE",snapshot,"reviewer",null)));
            registry.apply(new ApprovalApplyContext(19L,id,1,"CREATE",snapshot,"reviewer",null));
            assertEquals(id,registry.observe(7L,catalog,false).getJSONObject(0).getLongValue("resourceId"));
            registry.requireActive(7L,key);
            assertThrows(IllegalArgumentException.class,()->registry.requireActive(8L,key));
            String env = manifest.getString("envDigest"), base = manifest.getString("baseProfileDigest");
            assertEquals(key, registry.transferEnvironment(7L, "4".repeat(64), env, base));
            assertThrows(IllegalArgumentException.class, () -> registry.transferEnvironment(8L, key, env, base));
            assertThrows(IllegalArgumentException.class, () -> registry.transferEnvironment(7L, key, env, "c".repeat(64)));
            var access = new ConsoleProjectAccess() {
                boolean allowed = true;
                @Override public Scope current() { return new Scope(9L, Set.of(7L), allowed ? Set.of("model:view") : Set.of()); }
            };
            var transfer = new PythonEnvironmentRegistry(db, access, "");
            assertEquals("ACTIVE", transfer.transferCatalog(7L, catalog).get(0).getString("state"));
            transfer.lockTransferEnvironment(7L, key, env, base);
            assertThrows(IllegalArgumentException.class, () -> transfer.lockTransferEnvironment(7L, key, "c".repeat(64), base));
            access.allowed = false;
            assertTrue(transfer.transferCatalog(7L, catalog).isEmpty());
            assertThrows(ConsoleAccessDeniedException.class, () -> transfer.lockTransferEnvironment(7L, key, env, base));
            access.allowed = true;
            db.update("UPDATE governed_resource SET effective_status='DELETED' WHERE resource_id=?", id);
            assertTrue(transfer.transferCatalog(7L, catalog).isEmpty());
            assertThrows(IllegalArgumentException.class, () -> transfer.transferEnvironment(7L, key, env, base));
            assertThrows(IllegalArgumentException.class, () -> transfer.lockTransferEnvironment(7L, key, env, base));
            db.update("UPDATE governed_resource SET effective_status='ACTIVE' WHERE resource_id=?", id);
            registry.apply(new ApprovalApplyContext(20L,id,2,"DISABLE",snapshot,"reviewer",null));
            assertThrows(IllegalArgumentException.class, () -> transfer.lockTransferEnvironment(7L, key, env, base));
            assertTrue(registry.observe(7L,catalog,false).isEmpty());
            assertEquals("RETIRED",registry.observe(7L,catalog,true).getJSONObject(0).getString("state"));
            assertEquals(snapshot.snapshotJson(),registry.loadEffective(id).snapshotJson());
            assertThrows(IllegalArgumentException.class,()->registry.requireActive(7L,key));
            assertThrows(IllegalArgumentException.class, () -> registry.transferEnvironment(7L, key, env, base));
        } finally { db.execute("DROP ALL OBJECTS"); }
    }
}
