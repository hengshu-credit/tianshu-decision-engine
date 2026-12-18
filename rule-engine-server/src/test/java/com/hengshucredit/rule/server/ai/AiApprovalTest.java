package com.hengshucredit.rule.server.ai;

import com.hengshucredit.rule.model.entity.GovernanceApprovalRequest;
import com.hengshucredit.rule.server.governance.GovernanceRequestView;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.Assert.*;

public class AiApprovalTest {
    private final LocalDateTime now=LocalDateTime.now();
    private GovernanceApprovalRequest sample() {
        var r=new GovernanceApprovalRequest();
        r.setId(1L); r.setProjectId(11L);r.setResourceId(7L);r.setResourceType("VARIABLE");
        r.setAction("CREATE");r.setStatus("PENDING");r.setSnapshotDigest("digest");
        r.setApplicant("other");r.setSubmitTime(now.plusSeconds(1));
        r.setSubmittedSnapshotJson("{\"varSource\":\"INPUT\",\"projectId\":11,\"scope\":\"PROJECT\"}");
        r.setValidationReportJson("{\"valid\":true,\"warnings\":[],\"errors\":[]}");
        return r;
    }
    @Test public void onlySingleRequestPreviewAndDecisionAreExposed() {
        var routes = java.util.Arrays.stream(AiApprovalController.class.getDeclaredMethods())
                .map(method -> org.springframework.core.annotation.AnnotatedElementUtils.findMergedAnnotation(
                        method, org.springframework.web.bind.annotation.RequestMapping.class))
                .filter(java.util.Objects::nonNull)
                .map(route -> route.method()[0] + " " + route.value()[0])
                .sorted().toList();
        assertEquals(List.of("GET /{id}", "POST /decide"),routes);
    }
    @Test public void stampsRejectIncompleteSubmissionsAndBindTheTarget() {
        var r=sample();
        var before=AiApprovalController.stamp(GovernanceRequestView.from(r));
        r.setProjectId(12L);
        assertNotEquals(before,AiApprovalController.stamp(GovernanceRequestView.from(r)));
        r=sample();r.setResourceId(8L);
        assertNotEquals(before,AiApprovalController.stamp(GovernanceRequestView.from(r)));
        r=sample();r.setPublishMode("OVERWRITE");
        assertNotEquals(before,AiApprovalController.stamp(GovernanceRequestView.from(r)));
        var missing=sample();
        missing.setSnapshotDigest(" ");
        assertThrows(IllegalArgumentException.class,()->AiApprovalController.stamp(GovernanceRequestView.from(missing)));
        missing.setSnapshotDigest("digest");
        missing.setSubmitTime(null);
        assertThrows(IllegalArgumentException.class,()->AiApprovalController.stamp(GovernanceRequestView.from(missing)));
    }
    @Test public void stampsBindSubmissionAndDependencies() {
        var r=sample();
        var before=AiApprovalController.stamp(GovernanceRequestView.from(r));
        r.setDependencyDigest("new");
        assertNotEquals(before,AiApprovalController.stamp(GovernanceRequestView.from(r)));
        r.setDependencyDigest(null);r.setSubmitTime(now.plusSeconds(2));
        assertNotEquals(before,AiApprovalController.stamp(GovernanceRequestView.from(r)));
        r.setStatus("APPROVED");
        assertThrows(IllegalArgumentException.class,()->AiApprovalController.stamp(GovernanceRequestView.from(r)));
    }
    @Test public void xlsxPreservesCaseAndRejectsFormulas() throws Exception {
        try(var book=new XSSFWorkbook()){
            var sheet=book.createSheet();
            sheet.createRow(0).createCell(0).setCellValue("fieldName");
            var cell=sheet.createRow(1).createCell(0);
            cell.setCellValue("Age_USD");
            var out=new ByteArrayOutputStream();
            book.write(out);
            assertEquals("Age_USD",AiFieldSheet.rows(out.toByteArray()).get(1).get(0));
            cell.setCellFormula("1+1");
            out.reset();book.write(out);
            assertThrows(IllegalArgumentException.class,()->AiFieldSheet.rows(out.toByteArray()));
        }
    }
}
