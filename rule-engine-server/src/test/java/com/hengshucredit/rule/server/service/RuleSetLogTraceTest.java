package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.server.security.ConsoleDataPermissionHandler;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import org.junit.Assume;
import org.junit.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.hengshucredit.rule.server.service.RuleSetStatisticsIntegrationTest.*;
import static org.junit.Assert.*;

public class RuleSetLogTraceTest {
    private static final String TRACE = """
            [{"schemaVersion":2,"traceKind":"RULE","ruleId":1,"modelType":"FLOW","ruleName":"授信",
              "status":"SUCCESS","durationMs":18,"children":[
                {"modelType":"RULE_SET","site":"node-a","ruleId":10,"ruleName":"准入","ruleCode":"SET",
                 "revisionId":23,"status":"SUCCESS","durationMs":4,"events":[
                    {"type":"RULE_SET_ITEM","ruleCode":"AGE","ruleName":"年龄","evaluated":true,"hit":true},
                    {"type":"RULE_SET_SUMMARY","evaluated":true,"hit":true}]},
                {"modelType":"RULE_SET","site":"node-a","ruleId":10,"ruleName":"准入","ruleCode":"SET",
                 "revisionId":23,"status":"SUCCESS","durationMs":6,"events":[
                    {"type":"RULE_SET_ITEM","ruleCode":"AGE","ruleName":"年龄","evaluated":true,"hit":false}]},
                {"modelType":"RULE_SET","site":"node-b","ruleId":11,"ruleName":"准入","ruleCode":"SET",
                 "revisionId":24,"status":"SUCCESS","durationMs":1,"events":[
                    {"type":"RULE_SET_ITEM","ruleCode":"AGE","ruleName":"年龄","evaluated":true,"hit":true}]}]}]
            """;

    private static Map<?,?> row(Object value, String key, int index) {
        return (Map<?,?>)((List<?>)((Map<?,?>)value).get(key)).get(index);
    }

    @Test
    public void oneRootTwoCallsAndSameNameSiblingKeepDistinctIdentities() {
        var trace = new RuleSetLogTrace("ID:10", null, null);
        trace.add(TRACE, "FLOW", true, 18L);
        var data = trace.snapshot();
        assertEquals(1, ((Map<?,?>)data.get("root")).get("executions"));
        var root = row(data, "rootPaths", 0);
        var first = row(root, "children", 0);
        assertEquals(true, first.get("focused"));
        assertEquals(2, first.get("calls"));
        assertEquals(1, first.get("rootCount"));
        assertEquals(5d, first.get("avgMs"));
        assertNull(row(root, "children", 1).get("focused"));
        var detail = row(first, "children", 0);
        assertEquals(1, detail.get("hit"));
        assertEquals(1, detail.get("miss"));
        assertNull(detail.get("focused"));
    }

    @Test
    public void oldFramesUseStoredKeysAndReportMissingEvidence() {
        var trace = new RuleSetLogTrace("ID:10", RuleSetTraceSummary.itemKey("A-1", null), "RS-A");
        trace.add(frame(10,"RS-A",0,true,false),"RULE_SET",true,0L);
        trace.add(null, "RULE_SET",false,null);
        trace.add("invalid", "RULE_SET",false,null);
        trace.add("{\"truncated\":true}", "RULE_SET",false,null);
        var data = trace.snapshot();
        var first = row(data,"rootPaths",0);
        assertEquals(true, row(first,"children",0).get("focused"));
        assertNull(first.get("focused"));
        assertEquals(0d, first.get("avgMs"));
        assertEquals(Map.of("ready",1,"noTrace",1,"invalid",1,"truncated",1,"pending",0), data.get("coverage"));
    }

    @Test
    public void selectedGroupMatchesTheScopedLogicalLogsAndArchivedTrace() throws Exception {
        Assume.assumeTrue(Boolean.getBoolean("ruleSetStatistics.integration"));
        try (var db = new BillingSummaryTestDatabase()) {
            createLogTables(db);
            var service = logs(db);
            var first = log("visible", TRACE);
            first.setSuccess(1);
            first.setExecuteTimeMs(18L);
            service.saveLogical(first);
            service.saveLogical(log("invisible", TRACE));
            service.saveLogical(log("other-project", TRACE));
            db.jdbc.update("UPDATE rule_execution_log SET actor_user_id=8,execution_project_id=9,es_trace_archive=COMPRESS(trace_info),trace_info=NULL WHERE trace_id='visible'");
            db.jdbc.update("UPDATE rule_execution_log SET actor_user_id=7,execution_project_id=9 WHERE trace_id='invisible'");
            db.jdbc.update("UPDATE rule_execution_log SET actor_user_id=8,execution_project_id=10 WHERE trace_id='other-project'");
            var query = new RuleSetStatisticsQuery(db.jdbc);
            var policy = new ConsoleDataPermissionHandler(new ConsoleProjectAccess() {
                @Override public Scope current() { return new Scope(8L, Set.of(9L), Set.of("log:view"),false,false,Map.of()); }
            });
            ReflectionTestUtils.setField(query,"consoleDataScope",policy);
            var time = LocalDateTime.of(2026,10,11,12,0);
            var listed = (List<?>) query.query("stats",List.of("stats-project"),"SET",time,time).get("ruleSets");
            var group = listed.stream().map(Map.class::cast).filter(r -> "ID:10".equals(r.get("traceKey"))).findFirst().orElseThrow();
            assertEquals(2L, group.get("evaluationCount"));
            var item = row(group,"items",0);
            assertEquals(RuleSetTraceSummary.itemKey("AGE","年龄"),item.get("itemKey"));
            for (String key : new String[]{null, (String)item.get("itemKey")}) {
                var data = query.trace("stats", List.of("stats-project"),"SET",time,time,"ID:10",key);
                assertEquals(1, ((Map<?,?>)data.get("root")).get("executions"));
                var scoped = row(row(data,"rootPaths",0),"children",0);
                assertEquals(true,(key==null ? scoped : row(scoped,"children",0)).get("focused"));
                assertEquals(2, scoped.get("calls"));
                var activity = new com.fasterxml.jackson.databind.ObjectMapper().valueToTree(data.get("activity"));
                var timeline = activity.path(scoped.get("pathId").toString());
                assertEquals(1, timeline.path("recent").size());
                assertEquals(2, timeline.at("/recent/0/calls").asInt());
                assertEquals(1, timeline.at("/trend/2026-10-11 12:00/roots").asInt());
                var detail = activity.path(row(scoped,"children",0).get("pathId").toString());
                assertEquals(2,detail.at("/recent/0/evaluated").asInt());
                assertEquals(1,detail.at("/recent/0/hit").asInt());
                assertFalse(timeline.at("/recent/0/id").asText().isBlank());
            }
            assertEquals(List.of(), query.trace("other",null,null,null,null,"ID:10",null).get("rootPaths"));
            assertEquals(List.of(), query.trace(null,List.of(),null,null,null,"ID:10",null).get("rootPaths"));
            assertEquals(List.of(), query.trace(null,null,"set",null,null,"ID:10",null).get("rootPaths"));
            assertEquals(List.of(), query.trace(null,null,null,time.plusSeconds(1),null,"ID:10",null).get("rootPaths"));
            assertEquals(List.of(), query.trace(null,null,null,null,null,"ID:10","absent").get("rootPaths"));
        }
    }
}
