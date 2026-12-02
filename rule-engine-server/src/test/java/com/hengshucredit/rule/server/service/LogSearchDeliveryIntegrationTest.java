package com.hengshucredit.rule.server.service;

import static org.junit.Assert.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hengshucredit.rule.server.search.ElasticLogClient;
import com.hengshucredit.rule.server.search.LogSearchDelivery;
import com.hengshucredit.rule.server.search.KibanaDiscoverSetup;
import com.hengshucredit.rule.server.search.LogSearchDocumentsTest;
import com.hengshucredit.rule.server.search.LogSearchPages;

import org.junit.Assume;
import org.junit.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.mock.env.MockEnvironment;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

/** Uses a private MySQL schema and a unique namespace on the local ES cluster. */
public class LogSearchDeliveryIntegrationTest {
    @Test(timeout = 120000)
    public void competingWritersRestoreOldRowsCompactAndReplaceExactlyOneLogicalFact()
            throws Exception {
        Assume.assumeTrue(Boolean.getBoolean("logSearch.integration"));
        URI endpoint = URI.create(System.getenv("RULE_SEARCH_URL"));
        assertTrue(java.net.InetAddress.getByName(endpoint.getHost()).isLoopbackAddress());
        String prefix = "ts-it-" + UUID.randomUUID().toString().replace("-", "");
        String user = System.getenv().getOrDefault("RULE_SEARCH_USERNAME", "");
        String password = System.getenv().getOrDefault("RULE_SEARCH_PASSWORD", "");
        String apiKey = System.getenv().getOrDefault("RULE_SEARCH_API_KEY", "");
        var search =
                new ElasticLogClient(new ObjectMapper(), endpoint, prefix, apiKey, user, password);
        var codec = LogSearchDocumentsTest.codec();
        try (var db = new BillingSummaryTestDatabase()) {
            RuleSetStatisticsIntegrationTest.createLogTables(db);
            String schema =
                    new ClassPathResource("sql/schema.sql")
                            .getContentAsString(StandardCharsets.UTF_8);
            for (String table : List.of("rule_runtime_call_log", "rule_experiment_execution_log",
                    "rule_experiment_execution_state", "rule_trace_registry")) {
                int start = schema.indexOf("CREATE TABLE IF NOT EXISTS `" + table + "`");
                db.jdbc.execute(schema.substring(start, schema.indexOf(';', start) + 1));
            }
            var logs = RuleSetStatisticsIntegrationTest.logs(db);
            var full = RuleSetStatisticsIntegrationTest.frame(7, "SET", 19, true, false);
            // Whitespace is part of the original audit body and must round-trip byte for byte.
            full = full + " ".repeat(8192);
            var log = RuleSetStatisticsIntegrationTest.log("elastic-retry", full);
            log.setSource("CLIENT_SERVER");
            log.setSuccess(1);
            log.setStartedAt(LocalDateTime.of(2026, 10, 11, 10, 0));
            log.setHistoryFields(
                    "{\"version\":1,\"fields\":{\"VARIABLE:4\":null,\"MODEL_OUTPUT:9\":0}}");
            logs.saveLogical(log);
            db.jdbc.update(
                    "INSERT INTO"
                        + " rule_runtime_call_log(module_type,action_type,raw_request_body,original_request_body,raw_response_body,original_response_body,create_time)"
                        + " VALUES('DATASOURCE','API_INVOKE',REPEAT('a',5000),REPEAT('A',5000),REPEAT('x',5000),REPEAT('x',5000),'2026-10-11"
                        + " 12:00:00')");
            var manager = new DataSourceTransactionManager(db.source);
            var kibana = new KibanaDiscoverSetup(new ObjectMapper(), new MockEnvironment());
            var a = new LogSearchDelivery(db.jdbc, manager, search, codec, kibana);
            var b = new LogSearchDelivery(db.jdbc, manager, search, codec, kibana);
            try {
                ReflectionTestUtils.setField(a, "compactLogs", true);
                ReflectionTestUtils.setField(b, "compactLogs", true);
                try (var owner = db.source.getConnection();
                        var take = owner.createStatement();
                        var locked = take.executeQuery("SELECT GET_LOCK(SHA2(CONCAT('tianshu.es.schema:',DATABASE()),256),0)")) {
                    assertTrue(locked.next());
                    assertEquals(1, locked.getInt(1));
                    a.schedule();
                    long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
                    while (!"WAITING_FOR_LOCK".equals(a.metrics().get("schemaStatus")) && System.nanoTime() < deadline)
                        Thread.sleep(20);
                    assertEquals("WAITING_FOR_LOCK", a.metrics().get("schemaStatus"));
                    assertEquals(false, a.metrics().get("schemaReady"));
                    assertEquals(Integer.valueOf(0), db.jdbc.queryForObject(
                            "SELECT SUM(es_attempts) FROM rule_runtime_call_log", Integer.class));
                }
                drain(db, a, b);
                assertTrue(Boolean.TRUE.equals(a.metrics().get("schemaReady")) || Boolean.TRUE.equals(b.metrics().get("schemaReady")));
                assertTrue(
                        db.jdbc.queryForObject(
                                "SELECT es_body_aliases=2 AND original_response_body IS NULL AND"
                                    + " original_request_body IS NOT NULL FROM"
                                    + " rule_runtime_call_log",
                                Boolean.class));
                var call =
                        db.jdbc.queryForObject(
                                "SELECT * FROM rule_runtime_call_log",
                                org.springframework.jdbc.core.BeanPropertyRowMapper.newInstance(
                                        com.hengshucredit.rule.model.entity.RuleRuntimeCallLog
                                                .class));
                assertEquals("x".repeat(5000), call.getOriginalResponseBody());
                assertEquals("A".repeat(5000), call.getOriginalRequestBody());
                call.setRawResponseBody(null);
                assertNull(call.getOriginalResponseBody());
                var ref = new ElasticLogClient.Ref(log.getId(), log.getCreateTime(), 1);
                String body = search.bodies(ElasticLogClient.EXECUTION, List.of(ref)).get(ref);
                assertEquals(
                        full, new ObjectMapper().readTree(body).path("value").path("traceInfo").textValue());
                assertEquals(
                        log.getHistoryFields(),
                        codec.open(
                                ElasticLogClient.HISTORY,
                                ref,
                                search.bodies(ElasticLogClient.HISTORY, List.of(ref)).get(ref),
                                String.class));
                assertTrue(
                        db.jdbc.queryForObject(
                                "SELECT trace_info IS NULL AND"
                                    + " OCTET_LENGTH(es_trace_archive)<OCTET_LENGTH(UNCOMPRESS(es_trace_archive))"
                                    + " FROM rule_execution_log",
                                Boolean.class));
                assertEquals(full, logs.getById(log.getId()).getTraceInfo());
                ReflectionTestUtils.setField(
                        logs, "searchPages", new LogSearchPages(search, codec, db.jdbc));
                assertEquals(full, logs.getById(log.getId()).getTraceInfo());
                var mysql = RuleSetStatisticsIntegrationTest.transactionalQuery(db, db.jdbc);
                var baseline = mysql.query(null, null, null, null, null);
                ReflectionTestUtils.setField(mysql, "search", search);
                var projected = mysql.query(null, null, null, null, null);
                assertEquals(baseline.get("overview"), projected.get("overview"));
                assertEquals(baseline.get("ruleSets"), projected.get("ruleSets"));
                var retry = RuleSetStatisticsIntegrationTest.log(log.getTraceId(), null);
                retry.setAttemptNo(2);
                retry.setSource("CLIENT_SERVER");
                retry.setSuccess(0);
                ReflectionTestUtils.setField(logs, "deferStatistics", true);
                logs.saveLogical(retry);
                assertNull(
                        "A pending failed retry cannot return the archived success",
                        logs.getById(log.getId()).getTraceInfo());
                logs.saveLogical(log); // delayed lower attempt must leave revision 2 current
                assertEquals(
                        0L,
                        db.jdbc
                                .queryForObject(
                                        "SELECT COUNT(*) FROM rule_execution_statistics_current",
                                        Long.class)
                                .longValue());
                var backfill = new RuleSetStatisticsBackfill(db.jdbc, manager);
                try {
                    assertEquals(1, backfill.processBatch());
                } finally {
                    backfill.close();
                }
                drain(db, a, b);
                var next = new ElasticLogClient.Ref(log.getId(), ref.time(), 3);
                assertFalse(
                        search.fields(ElasticLogClient.HISTORY, List.of(next), "eligible")
                                .get(next)
                                .get("eligible")
                                .asBoolean());
                assertTrue(search.bodies(ElasticLogClient.EXECUTION, List.of(ref)).isEmpty());
                assertEquals(
                        1L,
                        db.jdbc
                                .queryForObject(
                                        "SELECT COUNT(*) FROM rule_execution_log", Long.class)
                                .longValue());
                verifyHistoricOrderLinks(db, search, a, b, next);
            } finally {
                a.close();
                b.close();
                kibana.close();
            }
        } finally {
            var http = HttpClient.newHttpClient();
            for (var kind :
                    List.of(
                            ElasticLogClient.EXECUTION,
                            ElasticLogClient.CALL,
                            ElasticLogClient.STEPS,
                            ElasticLogClient.HISTORY)) {
                var name = prefix + "-" + kind + "-v1";
                for (var resource : List.of("/" + name + "-2026.10", "/_index_template/" + name)) {
                    var request = HttpRequest.newBuilder(endpoint.resolve(resource)).DELETE();
                    if (!apiKey.isEmpty()) request.header("Authorization", "ApiKey " + apiKey);
                    else if (!user.isEmpty())
                        request.header(
                                "Authorization",
                                "Basic "
                                        + Base64.getEncoder()
                                                .encodeToString(
                                                        (user + ":" + password)
                                                                .getBytes(StandardCharsets.UTF_8)));
                    var response =
                            http.send(request.build(), HttpResponse.BodyHandlers.discarding());
                    assertTrue(response.statusCode() == 200 || response.statusCode() == 404);
                }
            }
        }
    }

    private static void verifyHistoricOrderLinks(BillingSummaryTestDatabase db, ElasticLogClient search,
            LogSearchDelivery a, LogSearchDelivery b, ElasticLogClient.Ref previous) throws Exception {
        // Both documents have already been acknowledged by ES under their old revisions.
        db.jdbc.update("UPDATE rule_execution_log SET input_params=?,source='EXPERIMENT_LIVE',execution_project_id=17,"
                + " es_order_checked=0 WHERE id=?", "{\"request_id\":\"CREDIT-0007\"}", previous.id());
        db.jdbc.update("UPDATE rule_runtime_call_log SET trace_id='module-attempt',root_trace_id='elastic-retry',"
                + " rule_trace_id='nested-rule',project_id=17,call_id='first-call',request_id='provider-only'");
        db.jdbc.update("INSERT INTO rule_runtime_call_log (trace_id,root_trace_id,project_id,module_type,action_type,create_time)"
                + " VALUES ('other-module','elastic-retry',18,'DATABASE','QUERY',?)", previous.time());
        drain(db, a, b);
        var root = new ElasticLogClient.Ref(previous.id(), previous.time(), previous.revision() + 1);
        var call = new ElasticLogClient.Ref(1, previous.time(), 2);
        var execution = search.fields(ElasticLogClient.EXECUTION, List.of(root), "order_no,root_trace_id").get(root);
        assertEquals("CREDIT-0007", execution.path("order_no").get(0).asText());
        assertEquals("elastic-retry", execution.path("root_trace_id").asText());
        assertEquals("CREDIT-0007", search.fields(ElasticLogClient.CALL, List.of(call), "order_no")
                .get(call).path("order_no").get(0).asText());
        var foreign = new ElasticLogClient.Ref(2, previous.time(), 1);
        assertFalse(search.fields(ElasticLogClient.CALL, List.of(foreign), "order_no").get(foreign).has("order_no"));

        // A late experiment link and a late old-style call must both acquire the order fields.
        db.jdbc.update("INSERT INTO rule_trace_registry(trace_id,trace_type,scope_type,scope_code,project_id,resource_type,resource_id)"
                + " VALUES('exp-parent','EX','P','0017',17,'EXPERIMENT',1)");
        db.jdbc.update("INSERT INTO rule_experiment_execution_log (experiment_id,experiment_code,"
                + "experiment_trace_id,child_trace_id,request_key,stage) VALUES (1,'EXP','exp-parent','elastic-retry','EXT-7','PRODUCTION')");
        // Imported records reuse this exact child trace in another project. An orphan historical group
        // also shares it, but has no surviving admission or registry proof of its project.
        db.jdbc.update("INSERT INTO rule_execution_log (trace_id,rule_code,source,execution_project_id,input_params,rule_set_stats_version,create_time)"
                        + " VALUES ('elastic-retry','other-rule','EXPERIMENT_TEST',18,?,2,?)", "{\"request_id\":\"CREDIT-18\"}", previous.time());
        db.jdbc.update("INSERT INTO rule_experiment_execution_log (experiment_id,experiment_code,execution_project_id,"
                + "experiment_trace_id,child_trace_id,request_key,stage) VALUES (2,'OTHER',18,'exp-other','elastic-retry','EXT-18','TEST'),"
                + "(3,'ORPHAN',NULL,'exp-lost','elastic-retry','UNVERIFIED','TEST')");
        db.jdbc.update("INSERT INTO rule_runtime_call_log (trace_id,rule_trace_id,project_id,module_type,action_type,create_time)"
                + " VALUES ('late-module','elastic-retry',17,'DATASOURCE','API_ATTEMPT',?)", previous.time());
        drain(db, a, b);
        var linked = db.jdbc.query("SELECT id,create_time,es_revision FROM rule_runtime_call_log WHERE project_id=17 ORDER BY id",
                (rs,i) -> new ElasticLogClient.Ref(rs.getLong(1),rs.getObject(2,LocalDateTime.class),rs.getLong(3)));
        assertEquals(2, linked.size());
        var calls = search.fields(ElasticLogClient.CALL, linked, "order_no,experiment_trace_id,root_trace_id");
        for (var ref : linked) {
            assertEquals("[\"CREDIT-0007\",\"EXT-7\"]", calls.get(ref).path("order_no").toString());
            assertEquals("exp-parent", calls.get(ref).path("experiment_trace_id").get(0).asText());
            assertEquals("elastic-retry", calls.get(ref).path("root_trace_id").asText());
        }
        var otherRoot = db.jdbc.queryForObject("SELECT id,create_time,es_revision FROM rule_execution_log WHERE execution_project_id=18",
                (rs,i) -> new ElasticLogClient.Ref(rs.getLong(1),rs.getObject(2,LocalDateTime.class),rs.getLong(3)));
        var otherCall = db.jdbc.queryForObject("SELECT id,create_time,es_revision FROM rule_runtime_call_log WHERE project_id=18",
                (rs,i) -> new ElasticLogClient.Ref(rs.getLong(1),rs.getObject(2,LocalDateTime.class),rs.getLong(3)));
        var otherExecution = search.fields(ElasticLogClient.EXECUTION, List.of(otherRoot), "order_no,experiment_trace_id").get(otherRoot);
        var otherModule = search.fields(ElasticLogClient.CALL, List.of(otherCall), "order_no,experiment_trace_id").get(otherCall);
        for (var doc : List.of(otherExecution, otherModule)) {
            assertEquals("[\"CREDIT-18\",\"EXT-18\"]", doc.path("order_no").toString());
            assertEquals("[\"exp-other\"]", doc.path("experiment_trace_id").toString());
        }
        assertNull(db.jdbc.queryForObject("SELECT execution_project_id FROM rule_experiment_execution_log WHERE experiment_id=3", Long.class));

        db.jdbc.update("INSERT INTO rule_experiment_execution_log (experiment_id,experiment_code,execution_project_id,"
                + "experiment_trace_id,child_trace_id,request_key,stage) VALUES (4,'CONFLICT',18,'exp-conflict','elastic-retry','CONFLICT','TEST')");
        drain(db, a, b);
        var ambiguous = new ElasticLogClient.Ref(otherCall.id(), otherCall.time(), otherCall.revision() + 1);
        var doc = search.fields(ElasticLogClient.CALL, List.of(ambiguous), "order_no,experiment_trace_id").get(ambiguous);
        assertEquals("[\"CREDIT-18\"]", doc.path("order_no").toString());
        assertFalse(doc.has("experiment_trace_id"));
    }

    private static void drain(
            BillingSummaryTestDatabase db, LogSearchDelivery a, LogSearchDelivery b)
            throws Exception {
        long end = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(30);
        do {
            a.schedule();
            b.schedule();
            if (db.jdbc.queryForObject(
                            "SELECT (SELECT COUNT(*) FROM rule_execution_log WHERE es_due_at IS NOT"
                                    + " NULL)+(SELECT COUNT(*) FROM rule_runtime_call_log WHERE"
                                    + " es_due_at IS NOT NULL)+(SELECT COUNT(*) FROM rule_execution_log WHERE es_order_checked=0)"
                                    + "+(SELECT COUNT(*) FROM rule_experiment_execution_log WHERE es_order_checked=0)",
                            Long.class)
                    == 0) return;
            Thread.sleep(100);
        } while (System.nanoTime() < end);
        fail("未能确认检索投递");
    }
}
