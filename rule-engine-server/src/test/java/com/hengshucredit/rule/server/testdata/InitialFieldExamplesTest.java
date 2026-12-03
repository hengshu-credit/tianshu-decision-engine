package com.hengshucredit.rule.server.testdata;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.regex.Pattern;
import org.junit.Test;
import org.springframework.core.io.ClassPathResource;

import static org.junit.Assert.*;

public class InitialFieldExamplesTest {
    @Test public void catalogCoversEachSeedFieldExactlyOnceWithItsDeclaredTypeAndSource() throws Exception {
        String sql = resource("sql/initial-data.sql");
        Map<String,String> expected = new HashMap<>();
        var variables = Pattern.compile("SELECT 1,0,'GLOBAL','([^']+)','[^']+','[^']+','([^']+)','([^']+)'").matcher(sql);
        while (variables.find()) expected.put(variables.group(1), variables.group(2) + "/" + variables.group(3));
        var fields = Pattern.compile("SELECT 0, 'GLOBAL', o.id, '([^']+)', '[^']+', '[^']+', '([^']+)'[^;]+?o.object_code = '([^']+)'").matcher(sql);
        while (fields.find()) expected.put(fields.group(3) + "." + fields.group(1), fields.group(2) + "/INPUT");
        assertFalse(expected.isEmpty());
        Map<String,String> catalog = new HashMap<>();
        var businessKeys = new HashSet<String>();
        for (var entry : MockRule.parse(resource("mock/initial-field-examples.json"))) {
            String key = entry.get("key").asText();
            String type = entry.get("type").asText();
            String source = entry.path("source").asText("INPUT");
            for (var target : entry.get("targets")) {
                assertNull("重复的字段 " + target, catalog.put(target.asText(), type + "/" + source));
            }
            if (entry.has("generator")) {
                assertTrue("重复的业务规则 " + key, businessKeys.add(key));
                var rule = new MockRule(1L, entry.get("name").asText(), MockRule.group(type), "",
                        entry.get("generator").asText(), entry.get("config").toString(), true);
                rule.validate();
                assertTrue(key, MockRule.compatible(rule.valueType(), rule.sample()));
            }
        }
        assertEquals(expected, catalog);
    }

    private static String resource(String path) throws Exception {
        return new ClassPathResource(path).getContentAsString(StandardCharsets.UTF_8);
    }
}
