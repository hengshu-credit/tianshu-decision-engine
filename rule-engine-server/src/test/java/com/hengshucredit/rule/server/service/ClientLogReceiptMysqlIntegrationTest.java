package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.core.trace.TraceIdGenerator;
import com.hengshucredit.rule.model.PlatformCode;
import com.hengshucredit.rule.model.dto.ClientLogReceipt;
import com.hengshucredit.rule.model.entity.RuleExecutionLog;
import com.hengshucredit.rule.server.auth.ProjectAuthContext;
import com.hengshucredit.rule.server.controller.sync.LogReportController;
import org.junit.Assume;
import org.junit.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

import static org.junit.Assert.*;

public class ClientLogReceiptMysqlIntegrationTest {
    @Test(timeout = 180000)
    public void retryChargesOnlyThe49AcceptedTraces() throws Exception {
        Assume.assumeTrue(Boolean.getBoolean("clientLogReceipt.integration"));
        ExampleDataImportIntegrationTest.withIsolatedEngine((app, db) -> {
            db.update("INSERT INTO rule_project(id, project_code, project_name, trace_scope_code) VALUES(1,'RCPT','回执验收','0001')");
            db.update("INSERT INTO rule_definition(id,project_id,project_code,rule_code,rule_name,scope,model_type,status)"
                    + " VALUES(11,1,'RCPT','R','计费规则','PROJECT','SCRIPT',1)");
            db.update("INSERT INTO rule_billing_config(project_id,scope,billing_code,billing_name,billing_target,target_ref_id,unit_price)"
                    + " VALUES(1,'PROJECT','RCPT_FEE','回执计费','ENGINE',11,0.20)");
            var controller = app.getBean(LogReportController.class);
            var request = new MockHttpServletRequest();
            ProjectAuthContext.direct(1L, "RCPT", null, null, "BASIC").attach(request);
            var logs = new ArrayList<RuleExecutionLog>();
            var accepted = new HashSet<String>();
            for (int i = 0; i < 50; i++) {
                var log = new RuleExecutionLog();
                log.setTraceId(TraceIdGenerator.generate("QL", "P", "0001"));
                log.setRuleCode(i == 17 ? "GONE" : "R");
                log.setModelType("SCRIPT");
                log.setSuccess(1);
                log.setExecuteTimeMs(5L);
                logs.add(log);
                if (i != 17) accepted.add(log.getTraceId());
            }
            for (int delivery = 1; delivery <= 2; delivery++) {
                var result = controller.reportWithReceipt(logs, request);
                assertEquals(PlatformCode.SUCCESS.code(), result.getCode());
                assertEquals(List.of(new ClientLogReceipt.Rejection(17, PlatformCode.fromHttpStatus(403).code())),
                        result.getData().rejected());
                for (String select : List.of("SELECT trace_id FROM rule_execution_log", "SELECT trace_id FROM rule_trace_registry",
                        "SELECT root_trace_id FROM rule_billing_record")) {
                    var ids = db.queryForList(select, String.class);
                    assertEquals(49, ids.size());
                    assertEquals(accepted, new HashSet<>(ids));
                }
                BigDecimal total = db.queryForObject("SELECT SUM(amount) FROM rule_billing_record", BigDecimal.class);
                assertEquals(0, new BigDecimal("9.80").compareTo(total));
                System.out.printf("MYSQL_LOG_RECEIPT delivery=%d valid=%d logs=49 traces=49 bills=49 total=%s%n",
                        delivery, accepted.size(), total);
            }
        });
    }
}
