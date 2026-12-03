package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.server.sql.TestSchemaTables;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.apache.ibatis.logging.nologging.NoLoggingImpl;
import org.apache.ibatis.executor.statement.StatementHandler;
import org.apache.ibatis.plugin.Interceptor;
import org.apache.ibatis.plugin.Intercepts;
import org.apache.ibatis.plugin.Invocation;
import org.apache.ibatis.plugin.Signature;
import org.junit.Assume;
import org.junit.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.ResolvableType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.sql.Statement;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.*;

/** 独有本机数据库中的合成容量数据，不是 UI 功能验收或业务初始化。 */
public class RuleLineageScaleIntegrationTest {
    @Intercepts(@Signature(type=StatementHandler.class, method="query", args={Statement.class, org.apache.ibatis.session.ResultHandler.class}))
    public static class CandidateReadCounter implements Interceptor {
        int queries, candidates;
        long jsonBytes;
        String plan;
        boolean measure;
        void start() { queries = 0; candidates = 0; jsonBytes = 0; plan = null; measure = true; }
        @Override public Object intercept(Invocation call) throws Throwable {
            if (!measure) return call.proceed();
            ++queries;
            var handler = (StatementHandler) call.getTarget();
            if (plan == null && handler.getBoundSql().getSql().contains("FROM rule_definition_content")) {
                var connection = ((Statement) call.getArgs()[0]).getConnection();
                try (var explain = connection.prepareStatement("EXPLAIN ANALYZE " + handler.getBoundSql().getSql())) {
                    handler.getParameterHandler().setParameters(explain);
                    try (var result = explain.executeQuery()) { result.next(); plan = result.getString(1); }
                }
            }
            Object value = call.proceed();
            if (value instanceof List<?> rows) for (Object row : rows) {
                String json = row instanceof com.hengshucredit.rule.model.entity.RuleDefinitionContent content ? content.getModelJson()
                        : row instanceof com.hengshucredit.rule.model.entity.RuleRevision revision ? revision.getModelJson()
                        : row instanceof com.hengshucredit.rule.model.entity.RulePublished published ? published.getModelJson()
                        : row instanceof com.hengshucredit.rule.model.entity.RuleDefinitionVersion version ? version.getModelJson() : null;
                if (json != null) { candidates++; jsonBytes += json.getBytes(StandardCharsets.UTF_8).length; }
            }
            return value;
        }
    }

    @Test(timeout = 180000)
    public void measuresOneTenAndFiftyThousandReferencesWithRealMappers() throws Exception {
        Assume.assumeTrue(Boolean.getBoolean("lineage.integration"));
        var admin = (DriverManagerDataSource) BillingSummaryCurrencyIntegrationTest.localDataSource();
        String database = "codex_lineage_" + UUID.randomUUID().toString().replace("-", "");
        JdbcTemplate adminJdbc = new JdbcTemplate(admin);
        adminJdbc.execute("CREATE DATABASE `" + database + "` CHARACTER SET utf8mb4");
        HikariConfig pool = new HikariConfig();
        String url = admin.getUrl(); int query = url.indexOf('?'); int slash = url.lastIndexOf('/', query);
        pool.setJdbcUrl(url.substring(0, slash + 1) + database + url.substring(query) + "&rewriteBatchedStatements=true");
        pool.setUsername(admin.getUsername()); pool.setPassword(admin.getPassword()); pool.setMaximumPoolSize(4);
        List<Map<String, Object>> measurements = new ArrayList<>();
        try (HikariDataSource source = new HikariDataSource(pool)) {
            JdbcTemplate jdbc = new JdbcTemplate(source);
            assertEquals(database, jdbc.queryForObject("SELECT DATABASE()", String.class));
            MybatisConfiguration configuration = new MybatisConfiguration();
            var reads = new CandidateReadCounter();
            configuration.addInterceptor(reads);
            configuration.setMapUnderscoreToCamelCase(true); configuration.setLogImpl(NoLoggingImpl.class);
            MybatisSqlSessionFactoryBean factory = new MybatisSqlSessionFactoryBean();
            factory.setDataSource(source); factory.setConfiguration(configuration); factory.setGlobalConfig(new GlobalConfig().setBanner(false));
            var sf = factory.getObject(); assertNotNull(sf);
            var sessions = new SqlSessionTemplate(sf);
            RuleLineageService service = new RuleLineageService();
            Set<String> tables = new LinkedHashSet<>();
            for (var field : RuleLineageService.class.getDeclaredFields()) {
                if (!BaseMapper.class.isAssignableFrom(field.getType())) continue;
                configuration.addMapper(field.getType());
                Class<?> entity = ResolvableType.forClass(field.getType()).as(BaseMapper.class).getGeneric(0).resolve();
                String table = TableInfoHelper.getTableInfo(entity).getTableName();
                tables.add(table);
                ReflectionTestUtils.setField(service, field.getName(), sessions.getMapper(field.getType()));
            }
            TestSchemaTables.create(jdbc, tables);
            jdbc.update("INSERT INTO rule_project(id,project_code,project_name) VALUES (1,'scale','scale'), (2,'other','other')");
            int previous = 0;
            for (int count : new int[]{1000, 10000, 50000}) {
                List<Integer> additions = java.util.stream.IntStream.rangeClosed(previous + 1, count).boxed().toList();
                jdbc.batchUpdate("INSERT INTO rule_variable(id,project_id,var_code,var_label,var_type) VALUES (?,1,?,?,'NUMBER')", additions, 1000,
                        (ps, id) -> { ps.setInt(1,id); ps.setString(2,"V" + id); ps.setString(3,"V" + id); });
                jdbc.batchUpdate("INSERT INTO rule_definition(id,project_id,rule_code,rule_name,model_type) VALUES (?,1,?,?,'SCRIPT')", additions, 1000,
                        (ps, id) -> { ps.setInt(1,id); ps.setString(2,"R" + id); ps.setString(3,"R" + id); });
                jdbc.batchUpdate("INSERT INTO rule_definition_input_field(definition_id,var_id,ref_type,field_name) VALUES (?,?,'VARIABLE',?)", additions, 1000,
                        (ps, id) -> { ps.setInt(1,id); ps.setInt(2,id); ps.setString(3,"V" + id); });
                List<Long> durations = new ArrayList<>();
                for (int sample = 0; sample < 12; sample++) {
                    long started = System.nanoTime();
                    Map<String,Object> result = service.graph("VARIABLE", 1L, "DOWNSTREAM", 1);
                    long elapsed = (System.nanoTime() - started) / 1_000_000;
                    List<?> nodes = (List<?>) result.get("nodes");
                    assertEquals(new LinkedHashSet<>(List.of("VARIABLE:1", "RULE:1")), nodes.stream()
                            .map(node -> ((Map<?,?>) node).get("id")).collect(java.util.stream.Collectors.toSet()));
                    assertEquals(1, ((List<?>) result.get("edges")).size());
                    if (sample >= 2) durations.add(elapsed);
                }
                durations.sort(Long::compare);
                long batchStarted = System.nanoTime();
                var consumers = service.directReferenceConsumers("VARIABLE", List.of(1L, (long) count));
                long batchMs = (System.nanoTime() - batchStarted) / 1_000_000;
                assertEquals("RULE:" + count, consumers.get((long) count).get(0).get("id"));
                assertEquals(1, consumers.get(1L).size());
                measurements.add(Map.of("variables", count, "rules", count, "references", count,
                        "samples", durations.size(), "medianMs", durations.get(5), "p95Ms", durations.get(9), "batchConsumersMs", batchMs));
                assertTrue("血缘 P95 超过本机 5 秒门限: " + measurements, durations.get(9) < 5000);
                previous = count;
            }
            measureRuleCandidates(jdbc, service, reads, measurements);
            // 规模夹具仍在独有测试库内；验证来源目录的真实 SQL 范围及超过 5000 项的完整性。
            List<Integer> sources = java.util.stream.IntStream.rangeClosed(1, 5001).boxed().toList();
            jdbc.batchUpdate("INSERT INTO rule_db_datasource(id,project_id,scope,datasource_code,datasource_name,jdbc_url,password) VALUES (?,1,'PROJECT',?,?,'jdbc:mysql://test.invalid/example','fixture-only')", sources, 1000,
                    (ps,id) -> { ps.setInt(1,id); ps.setString(2,"DB" + id); ps.setString(3,"DB" + id); });
            jdbc.update("INSERT INTO rule_db_datasource(id,project_id,scope,datasource_code,datasource_name,jdbc_url) VALUES (6001,0,'GLOBAL','GLOBAL','GLOBAL','jdbc:mysql://test.invalid/example'),(6002,2,'PROJECT','FOREIGN','FOREIGN','jdbc:mysql://test.invalid/example')");
            var catalog = new com.hengshucredit.rule.server.governance.VariableSourceReferenceValidator();
            for (var field : catalog.getClass().getDeclaredFields()) {
                if (BaseMapper.class.isAssignableFrom(field.getType())) ReflectionTestUtils.setField(catalog, field.getName(), sessions.getMapper(field.getType()));
            }
            long catalogStarted = System.nanoTime();
            var options = catalog.catalog("PROJECT", 1L).databaseOptions();
            assertEquals(5002, options.size());
            assertTrue(options.stream().anyMatch(option -> option.id().equals(5001L)));
            assertFalse(options.stream().anyMatch(option -> option.id().equals(6002L)));
            assertEquals(List.of(6001L), catalog.catalog("GLOBAL", 0L).databaseOptions().stream().map(com.hengshucredit.rule.server.governance.VariableSourceOption::id).toList());
            measurements.add(Map.of("catalogRows", options.size(), "catalogScopeValidated", true, "catalogMs", (System.nanoTime() - catalogStarted) / 1_000_000));
        } finally {
            if (!database.matches("codex_lineage_[a-f0-9]{32}")) throw new IllegalStateException("Invalid cleanup target");
            adminJdbc.execute("DROP DATABASE `" + database + "`");
        }
        String report = com.alibaba.fastjson.JSON.toJSONString(measurements, true);
        System.out.println("LINEAGE_SCALE " + report);
        if (System.getProperty("lineage.report") != null) Files.writeString(Path.of(System.getProperty("lineage.report")), report);
    }

    private static void measureRuleCandidates(JdbcTemplate jdbc, RuleLineageService service, CandidateReadCounter reads,
                                               List<Map<String,Object>> measurements) {
        var index = new RuleLineageReferenceIndex(jdbc, new org.springframework.jdbc.datasource.DataSourceTransactionManager(jdbc.getDataSource()));
        try {
            measureColdAndWarm(jdbc, service, reads, measurements, index);
        } finally { index.close(); }
    }

    private static void measureColdAndWarm(JdbcTemplate jdbc, RuleLineageService service, CandidateReadCounter reads,
                                    List<Map<String,Object>> measurements, RuleLineageReferenceIndex index) {
        int previous = 0;
        for (int count : new int[]{1000, 10000}) {
            var ids = java.util.stream.IntStream.rangeClosed(previous + 1, count).boxed().toList();
            jdbc.batchUpdate("INSERT INTO rule_definition_content(definition_id,model_json) VALUES (?,?)", ids, 500, (ps, id) -> {
                ps.setInt(1, id);
                String json = switch (id) {
                    case 2 -> "{\"kind\":\"RULE_CALL\",\"ruleId\":12}";
                    case 3 -> "{\"kind\":\"REFERENCE\",\"refType\":\"VARIABLE\",\"refId\":12}";
                    default -> com.alibaba.fastjson.JSON.toJSONString(Map.of("kind", "RULE_CALL", "ruleId", "12" + id,
                            "amount", 12, "note", "{\"unrelated\":\"12\"}", "padding", "a".repeat(256)));
                };
                ps.setString(2, json);
            });
            var baseline = jdbc.queryForMap("SELECT COUNT(*) AS rowsReturned, SUM(OCTET_LENGTH(model_json)) AS jsonBytes "
                    + "FROM rule_definition_content WHERE model_json LIKE '%12%' OR LOCATE(CHAR(92),model_json)>0");
            reads.start();
            assertEquals(List.of("RULE:2"), service.directReferenceConsumers("RULE", 12L).stream().map(row -> row.get("id")).toList());
            reads.measure = false;
            measurements.add(Map.of("coldDirectoryRows", count, "pending", count - previous, "candidateRows", reads.candidates,
                    "candidateJsonBytes", reads.jsonBytes, "mapperQueries", reads.queries, "contentQueryPlan", reads.plan));
            long start = System.nanoTime();
            int indexed = 0, batch;
            while ((batch = index.processBatch()) > 0) indexed += batch;
            assertEquals(count - previous, indexed);
            measurements.add(Map.of("backfilled", indexed, "milliseconds", (System.nanoTime() - start) / 1_000_000));
            for (String type : List.of("VARIABLE", "RULE")) {
                reads.start();
                var consumers = service.directReferenceConsumers(type, 12L);
                reads.measure = false;
                var idsFound = consumers.stream().map(row -> row.get("id")).collect(java.util.stream.Collectors.toSet());
                assertEquals("RULE".equals(type) ? Set.of("RULE:2") : Set.of("RULE:3", "RULE:12"), idsFound);
                assertEquals(count, ((Number) baseline.get("rowsReturned")).intValue());
                assertTrue("无关配置正文不得进入 Java：" + reads.candidates, reads.candidates <= 2);
                assertTrue(reads.jsonBytes < 200);
                assertNotNull(reads.plan);
                assertFalse("热查询不得扫描所有规则正文：" + reads.plan, reads.plan.contains("Table scan on rule_definition_content"));
                assertTrue(reads.plan, reads.plan.contains("idx_lineage_ref_ids"));
                measurements.add(Map.of("directories", count, "lookup", type + ":12", "previousCandidates", baseline,
                        "mapperQueries", reads.queries, "candidateRows", reads.candidates, "candidateJsonBytes", reads.jsonBytes,
                        "contentQueryPlan", reads.plan));
            }
            previous = count;
        }
        String wide = "9223372036854775806";
        jdbc.update("INSERT INTO rule_definition(id,project_id,rule_code,rule_name,model_type) VALUES (?,1,'WIDE','宽 ID','SCRIPT')", Long.valueOf(wide));
        var oldTime = jdbc.queryForObject("SELECT update_time FROM rule_definition_content WHERE definition_id=2", java.sql.Timestamp.class);
        jdbc.update("UPDATE rule_definition_content SET model_json=?,update_time=update_time WHERE definition_id=2",
                "{\"kind\":\"RULE_CALL\",\"ruleId\":\"" + wide + "\"}");
        assertEquals("相同更新时间的旧包覆盖仍须标脏", Integer.valueOf(1),
                jdbc.queryForObject("SELECT lineage_index_pending FROM rule_definition_content WHERE definition_id=2", Integer.class));
        assertTrue(service.directReferenceConsumers("RULE",12L).isEmpty());
        assertEquals(List.of("RULE:2"), service.directReferenceConsumers("RULE",Long.valueOf(wide)).stream().map(row -> row.get("id")).toList());
        var transaction = new org.springframework.transaction.support.TransactionTemplate(new org.springframework.jdbc.datasource.DataSourceTransactionManager(jdbc.getDataSource()));
        transaction.executeWithoutResult(status -> {
            jdbc.update("UPDATE rule_definition_content SET model_json=? WHERE definition_id=2", "{\"kind\":\"RULE_CALL\",\"ruleId\":12}");
            assertEquals(0, java.util.concurrent.CompletableFuture.supplyAsync(index::processBatch).join().intValue());
            status.setRollbackOnly();
        });
        assertEquals(1, index.processBatch());
        assertEquals(oldTime, jdbc.queryForObject("SELECT update_time FROM rule_definition_content WHERE definition_id=2", java.sql.Timestamp.class));
        assertEquals(1L, jdbc.queryForObject("SELECT COUNT(*) FROM rule_definition_content WHERE definition_id=2 AND lineage_index_pending=0 "
                + "AND JSON_OVERLAPS(lineage_ref_ids,JSON_ARRAY(CAST(? AS SIGNED)))", Long.class, wide).longValue());
        assertTrue(service.directReferenceConsumers("RULE",12L).isEmpty());
        assertEquals(List.of("RULE:2"), service.directReferenceConsumers("RULE",Long.valueOf(wide)).stream().map(row -> row.get("id")).toList());
    }
}
