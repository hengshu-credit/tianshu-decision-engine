package com.hengshucredit.rule.server.ruletest;

import com.hengshucredit.rule.model.dto.RuleTestExecutionSource;
import com.hengshucredit.rule.model.dto.RuleTraceFrame;
import com.hengshucredit.rule.server.service.RuleScriptPreparationService;
import com.hengshucredit.rule.server.service.RuleTestExpectationService;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.Assert.*;

/** 使用控制台的离线字段校验和执行器逐笔核对导入的样例，不产生生产调用或回归证据。 */
public final class CreditOfflineCaseAssertions {
    private CreditOfflineCaseAssertions() {}

    public static void verify(ApplicationContext context) {
        context.getBean(RuleScriptPreparationService.class).warmupPublishedRules();
        var data = context.getBean(TestRunDataService.class);
        var engine = context.getBean(TestRunEngine.class);
        var expectations = context.getBean(RuleTestExpectationService.class);
        var source = new RuleTestExecutionSource();
        source.setSourceType("LATEST");
        var cases = context.getBean(JdbcTemplate.class).query("""
                SELECT d.project_id,d.id AS rule_id,d.rule_code,s.id,s.scenario_name,s.request_json,
                       s.expectation_json,s.response_json
                FROM rule_api_doc_scenario s JOIN rule_definition d ON d.id=s.definition_id
                WHERE s.status=1 ORDER BY s.id
                """, (rs, index) -> {
            String name = rs.getString("scenario_name");
            String label = rs.getString("rule_code") + " / " + name;
            var input = expectations.requestParams(rs.getString("request_json"));
            input.putIfAbsent("trace_id", UUID.randomUUID().toString());
            input.putIfAbsent("create_time", "2026-06-15 12:00:00");
            var request = new TestRunRequest("RULE", rs.getLong("rule_id"), rs.getLong("project_id"),
                    source, null, "OFFLINE", false, List.of(input), null);
            var schema = data.schema(request);
            data.validate(request, schema);
            var command = new TestRunController.Execute(request, null, false,
                    rs.getString("expectation_json"), rs.getString("response_json"), rs.getLong("id"));
            var run = engine.execute(request, schema, input, command);
            assertTrue(label + " " + run.execution().getErrorMessage(), run.execution().isSuccess());
            assertEquals(label + " " + run.validation().getDiffs(), "PASSED", run.validation().getStatus());
            assertNull(label, run.reportId());
            var root = (RuleTraceFrame) run.execution().getTraces().get(0);
            String code = name.split(" ")[1];
            if ("CREDIT_ADMISSION".equals(root.getRuleCode()) && "PASS".equals(code)) {
                assertEquals(label, List.of("JCZR", "NBQZ", "WBQZ", "DT_SCORE", "SFDT", "SFSR",
                        "SFMX", "ZXZR", "EDSX", "EDQS", "LLDJ"),
                        root.getChildren().stream().map(RuleTraceFrame::getRuleCode).toList());
            }
            if ("RULE_SET".equals(root.getModelType()) || "CREDIT_ADMISSION".equals(root.getRuleCode())) {
                // 仅校验拒绝结果会漏掉因前置字段缺失而提前拒绝的情况。
                String expected = switch (code) {
                    case "PASS" -> null;
                    case "EARLY" -> "JCR0002";
                    case "LATE" -> "ZX0001";
                    case "QN0001-DB" -> "QN0001";
                    default -> code;
                };
                var hits = new ArrayList<String>();
                collectHits(root, hits);
                assertEquals(label, expected == null ? List.of() : List.of(expected), hits);
            }
            return label;
        });
        assertEquals(115, cases.size());
    }

    private static void collectHits(RuleTraceFrame frame, List<String> hits) {
        for (var event : frame.getEvents()) {
            if (event instanceof Map<?, ?> item && "RULE_SET_ITEM".equals(item.get("type"))
                    && Boolean.TRUE.equals(item.get("hit"))) hits.add((String) item.get("ruleCode"));
        }
        frame.getChildren().forEach(child -> collectHits(child, hits));
    }
}
