package com.hengshucredit.rule.server.testdata;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import org.springframework.core.io.ClassPathResource;

/** 只为启动目录中的内置字段补齐尚未配置的测试示例。调用方持有本库初始化锁。 */
public final class InitialFieldExamples {
    /** 仅在系统初始数据准备阶段调用静态补齐方法。 */
    private InitialFieldExamples() {}

    // 目录中的编码只用于识别系统预置项，持久化关联始终使用本库规则 ID。
    private static final String MAPPING = """
            JOIN JSON_TABLE(?, '$[*]' COLUMNS (
              seed_key VARCHAR(32) PATH '$.key', field_type VARCHAR(24) PATH '$.type',
              field_source VARCHAR(16) PATH '$.source' DEFAULT '"INPUT"' ON EMPTY,
              NESTED PATH '$.targets[*]' COLUMNS (target VARCHAR(256) PATH '$')
            )) m ON """;
    private static final String RULE_JOIN = """
             LEFT JOIN rule_mock_rule r ON r.seed_key=CAST(m.seed_key AS BINARY) AND r.project_id IS NULL
                AND r.value_type=CAST(IF(m.field_type='ENUM','STRING',m.field_type) AS BINARY)
            """;
    private static final String MISSING = """
             AND f.scope='GLOBAL' AND f.project_id=0 AND f.status=1
             AND COALESCE(OCTET_LENGTH(f.example_mode),0)=0 AND COALESCE(OCTET_LENGTH(f.example_value),0)=0
             AND f.mock_rule_id IS NULL AND f.example_case_binding IS NULL
             AND (r.id IS NOT NULL OR m.seed_key='enum') AND binding.id IS NULL
            """;
    // 全局字段可以在不同项目复用。已有任一项目的自动匹配时，保留按项目选择规则的行为。
    private static final String KEEP_NAMED_RULES = """
             AND NOT EXISTS (SELECT 1 FROM JSON_TABLE(?, '$[*]' COLUMNS (
                  kind VARCHAR(24) PATH '$.type', alias_name VARCHAR(512) PATH '$.alias'
                )) n WHERE (n.kind=CAST(IF(m.field_type='ENUM','STRING',m.field_type) AS BINARY)
                  AND n.alias_name COLLATE utf8mb4_unicode_ci IN ('*',f.var_code,f.var_label,f.script_name,m.target%s))
                %s)
            """;
    private static final String VARIABLES = "UPDATE rule_variable f " + MAPPING + """
             f.var_code=CAST(m.target AS BINARY)
             AND f.var_type=CAST(m.field_type AS BINARY) AND f.var_source=CAST(m.field_source AS BINARY)
            """ + RULE_JOIN + """
             LEFT JOIN rule_mock_field_binding binding ON binding.variable_id=f.id
             SET f.example_mode=IF(m.seed_key='enum','AUTO','RULE'), f.mock_rule_id=r.id
             WHERE f.built_in=1 AND f.system_constant=0 AND COALESCE(OCTET_LENGTH(f.default_value),0)=0
            """ + MISSING + KEEP_NAMED_RULES.formatted("", "");
    private static final String FIELDS = """
            UPDATE rule_data_object_field f JOIN rule_data_object o ON o.id=f.object_id
            """ + MAPPING + """
             CONCAT(o.object_code,'.',f.var_code)=CAST(m.target AS BINARY) AND f.var_type=CAST(m.field_type AS BINARY)
            """ + RULE_JOIN + """
             LEFT JOIN rule_mock_field_binding binding ON binding.field_id=f.id
             LEFT JOIN rule_mock_field_binding parent_binding ON parent_binding.object_id=o.id
             LEFT JOIN rule_data_object_field_option opt ON f.var_type='ENUM' AND opt.field_id=f.id
             SET f.example_mode=IF(m.seed_key='enum' OR opt.id IS NOT NULL,'AUTO','RULE'),
                 f.mock_rule_id=IF(opt.id IS NULL,r.id,NULL)
             WHERE o.built_in=1 AND o.status=1 AND o.project_id=0 AND o.scope='GLOBAL'
               AND o.object_type='INPUT' AND o.parent_object_id IS NULL AND o.source_type='JSON'
               AND (o.example_mode IS NULL OR o.example_mode='AUTO') AND o.mock_rule_id IS NULL
               AND COALESCE(OCTET_LENGTH(o.example_value),0)=0 AND o.example_case_binding IS NULL
               AND parent_binding.id IS NULL AND f.parent_field_id IS NULL
               AND f.ref_variable_id IS NULL AND f.ref_object_id IS NULL
            """ + MISSING + KEEP_NAMED_RULES.formatted(",CONCAT(o.script_name,'.',f.script_name)",
                    "OR (n.kind='OBJECT' AND n.alias_name COLLATE utf8mb4_unicode_ci IN ('*',o.object_code,o.script_name,o.object_label))");

    /**
     * 检测到全局内置变量或对象后，补齐缺失的生成规则及字段示例，保留已配置项。
     *
     * @param db 已持有本库初始化锁的数据库连接
     * @return 实际更新的变量和对象字段总数
     * @throws SQLException 读取或补齐默认字段样例失败
     * @throws IOException 读取或补齐默认字段样例失败
     */
    public static int fillMissing(Connection db) throws SQLException, IOException {
        try (var statement = db.createStatement(); var result = statement.executeQuery("""
                SELECT EXISTS(SELECT 1 FROM rule_variable WHERE scope='GLOBAL' AND project_id=0 AND built_in=1)
                    OR EXISTS(SELECT 1 FROM rule_data_object WHERE scope='GLOBAL' AND project_id=0 AND built_in=1)
                """)) {
            result.next();
            if (!result.getBoolean(1)) return 0;
        }
        String mapping = new ClassPathResource("mock/initial-field-examples.json").getContentAsString(StandardCharsets.UTF_8);
        try (var insert = db.prepareStatement("""
                INSERT INTO rule_mock_rule(seed_key,name,value_type,match_names,generator,config_json)
                SELECT ?,?,?,'',?,? WHERE NOT EXISTS (SELECT 1 FROM rule_mock_rule WHERE seed_key=?)
                """)) {
            for (var entry : MockRule.parse(mapping)) {
                if (!entry.has("generator")) continue;
                String key = entry.get("key").asText();
                insert.setString(1, key);
                insert.setString(2, entry.get("name").asText());
                insert.setString(3, MockRule.group(entry.get("type").asText()));
                insert.setString(4, entry.get("generator").asText());
                insert.setString(5, entry.get("config").toString());
                insert.setString(6, key);
                insert.addBatch();
            }
            insert.executeBatch();
        }
        try (var variables = db.prepareStatement(VARIABLES); var fields = db.prepareStatement(FIELDS)) {
            String aliases = automaticRuleNames(db);
            variables.setString(1, mapping);
            variables.setString(2, aliases);
            fields.setString(1, mapping);
            fields.setString(2, aliases);
            return variables.executeUpdate() + fields.executeUpdate();
        }
    }

    /**
     * 收集现有按名称自动匹配的配置，初始化时避免覆盖其匹配结果。
     *
     * @param db 已持有本库初始化锁的数据库连接
     * @return 由类型和匹配别名组成的 JSON 数组文本
     * @throws SQLException 读取或补齐默认字段样例失败
     */
    private static String automaticRuleNames(Connection db) throws SQLException {
        var aliases = MockRule.JSON.createArrayNode();
        try (var statement = db.createStatement(); var rows = statement.executeQuery(
                "SELECT DISTINCT value_type,match_names FROM rule_mock_rule WHERE match_names<>''")) {
            while (rows.next()) {
                String type = rows.getString(1);
                String names = rows.getString(2);
                MockRule.matchKeys(names).filter(alias -> !"*".equals(alias) || "*".equals(names)).forEach(alias ->
                        aliases.addObject().put("type", type).put("alias", alias));
            }
        }
        return aliases.toString();
    }
}
