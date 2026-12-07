package com.hengshucredit.rule.server.service.python;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.governance.ApprovalApplyContext;
import com.hengshucredit.rule.server.governance.ResourceSnapshot;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import org.junit.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import static org.junit.Assert.*;

public class PythonEnvironmentRegistryTest {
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
            registry.apply(new ApprovalApplyContext(20L,id,2,"DISABLE",snapshot,"reviewer",null));
            assertTrue(registry.observe(7L,catalog,false).isEmpty());
            assertEquals("RETIRED",registry.observe(7L,catalog,true).getJSONObject(0).getString("state"));
            assertEquals(snapshot.snapshotJson(),registry.loadEffective(id).snapshotJson());
            assertThrows(IllegalArgumentException.class,()->registry.requireActive(7L,key));
            assertThrows(IllegalArgumentException.class, () -> registry.transferEnvironment(7L, key, env, base));
        } finally { db.execute("DROP ALL OBJECTS"); }
    }
}
