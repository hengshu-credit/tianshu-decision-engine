package com.hengshucredit.rule.server.sql;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;

/** 从正式 schema 建立用例所需的表及其外键父表，保留约束与生成列表达式。 */
public final class TestSchemaTables {
    private static final Pattern TABLE = Pattern.compile(
            "(?ms)^CREATE TABLE IF NOT EXISTS `(\\w+)` \\(.*?^\\) ENGINE=InnoDB.*?;");
    private static final Pattern PARENT = Pattern.compile("REFERENCES `(\\w+)`");

    private TestSchemaTables() {}

    public static void create(JdbcTemplate jdbc, Collection<String> tables) throws IOException {
        String schema = new ClassPathResource("sql/schema.sql").getContentAsString(StandardCharsets.UTF_8);
        Map<String, String> definitions = new HashMap<>();
        var matcher = TABLE.matcher(schema);
        while (matcher.find()) definitions.put(matcher.group(1), matcher.group());
        boolean h2 = Boolean.TRUE.equals(jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<Boolean>)
                connection -> "H2".equals(connection.getMetaData().getDatabaseProductName())));
        Set<String> visited = new HashSet<>();
        for (String table : tables) create(jdbc, table, definitions, visited, h2);
    }

    private static void create(JdbcTemplate jdbc, String table, Map<String, String> definitions,
                               Set<String> visited, boolean h2) {
        if (!visited.add(table)) return;
        String ddl = definitions.get(table);
        if (ddl == null) throw new IllegalArgumentException("schema.sql 缺少测试表 " + table);
        var parents = PARENT.matcher(ddl);
        while (parents.find()) create(jdbc, parents.group(1), definitions, visited, h2);
        if (h2) {
            if ("rule_model_version".equals(table)) {
                // 建表时 H2 会解析生成列函数；保留正式的 JSON 路径、格式判断和生成列索引。
                jdbc.execute("CREATE ALIAS IF NOT EXISTS JSON_EXTRACT DETERMINISTIC FOR 'com.hengshucredit.rule.server.sql.TestSchemaTables.jsonExtract'");
                jdbc.execute("CREATE ALIAS IF NOT EXISTS JSON_UNQUOTE DETERMINISTIC FOR 'com.hengshucredit.rule.server.sql.TestSchemaTables.jsonUnquote'");
            }
            // H2 的索引名库内唯一，生成列使用 AS (...)，模型编码范围表达式用 CASEWHEN。
            ddl = ddl.replaceFirst("(?s)\\) ENGINE=.*", ")")
                    // H2 没有 MySQL JSON 多值索引；方言测试保持新行待解析，回填与执行计划由 MySQL 用例核对。
                    .replaceAll("(?m)^\\s*KEY `idx_lineage_ref_ids`[^\\r\\n]*\\R", "")
                    .replaceAll("(?m)^\\s*`lineage_index_pending`[^\\r\\n]*", "  `lineage_index_pending` TINYINT DEFAULT 1,")
                    .replace(") STORED COMMENT", ") COMMENT")
                    .replace("AS (IF(", "AS (CASEWHEN(")
                    .replace(" CHARACTER SET utf8mb4 COLLATE utf8mb4_bin", "")
                    .replaceAll("(?i)(\\b(?:KEY|INDEX)\\s+`)([^`]+)(`)", "$1" + table + "_$2$3");
            if (table.equals("rule_external_api_config") || table.equals("rule_external_datasource") || table.equals("rule_project_auth")) {
                // 凭据持久化的 H2 夹具按文本往返 JSON，MySQL 集成用例覆盖原生 JSON。
                ddl = ddl.replaceAll("(?i)(`\\s+)JSON\\b", "$1LONGTEXT");
            }
        }
        jdbc.execute(ddl);
    }

    public static String jsonExtract(String json, String path) {
        if (json == null || path == null || !path.startsWith("$.")) return null;
        Object value = com.alibaba.fastjson.JSON.parse(json);
        for (String key : path.substring(2).split("\\.")) {
            if (!(value instanceof Map<?,?> object) || !object.containsKey(key)) return null;
            value = object.get(key);
        }
        return com.hengshucredit.rule.server.artifact.CanonicalJson.write(value);
    }

    public static String jsonUnquote(String value) {
        return value != null && value.startsWith("\"") ? com.alibaba.fastjson.JSON.parseObject(value,String.class) : value;
    }
}
