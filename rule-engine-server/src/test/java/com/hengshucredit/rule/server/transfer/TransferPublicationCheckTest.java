package com.hengshucredit.rule.server.transfer;

import java.util.List;
import java.util.Map;
import org.junit.Test;
import static org.junit.Assert.*;

public class TransferPublicationCheckTest {
    private TransferImportDecisions.Row choice(String key,String delivery) {
        return new TransferImportDecisions.Row("A",key,null,"FILES","文件服务",null,false,"NEW_VERSION",delivery,
                null,null,Map.of(),Map.of(),Map.of());
    }

    private TransferImportOptions options(TransferImportDecisions.Row... rows) {
        return new TransferImportOptions(10L,"PROJECT","REUSE","REUSE","",false,null,null,Map.of())
                .withDecisions(new TransferImportDecisions(Map.of(),null,List.of(rows)));
    }

    @Test public void partialBindingBlocksTheEntirePublicationUntilRechecked() {
        var selection = options(choice("DATABASE:4","PUBLISH"),choice("SFTP:2","PUBLISH"));
        var db = Map.of("key","DATABASE:4","credentialMissing",List.of());
        var sftp = Map.of("key","SFTP:2","resourceCode","FILES","installationBound",true,
                "credentialMissing",List.of("可信主机指纹"));
        var problem = assertThrows(TransferPlanIssue.class,()->TransferPublicationCheck.check(List.of(db,sftp),selection,false));
        assertEquals("A|SFTP:2",problem.issue().get("rowId"));
        assertEquals("credentials",problem.issue().get("field"));
        assertTrue(problem.getMessage().contains("可信主机指纹"));
        assertThrows(TransferPlanIssue.class,()->TransferPublicationCheck.check(List.of(db,sftp),selection,true));
        TransferPublicationCheck.check(List.of(db,Map.of("key","SFTP:2","credentialMissing",List.of())),selection,true);
        assertEquals("PUBLISH",selection.decision("SFTP:2").delivery());
    }

    @Test public void ruleCannotPublishWithAnUnreleasedConnectionHiddenByADraftSelection() {
        var scope = options(choice("RULE:1","PUBLISH"),choice("VARIABLE:3","DRAFT"),choice("SFTP:2","DRAFT"));
        var rule = Map.of("key","RULE:1","dependencyKeys",List.of("VARIABLE:3"));
        var variable = Map.of("key","VARIABLE:3","dependencyKeys",List.of("SFTP:2"));
        var connection = Map.of("key","SFTP:2","credentialMissing",List.of("SFTP 密码或私钥"));
        var missing = assertThrows(TransferPlanIssue.class,
                ()->TransferPublicationCheck.check(List.of(connection,variable,rule),scope,false));
        assertEquals("A|SFTP:2",missing.issue().get("rowId"));
        var ready = Map.of("key","SFTP:2","credentialMissing",List.of());
        var blocked = assertThrows(TransferPlanIssue.class,
                ()->TransferPublicationCheck.check(List.of(ready,variable,rule),scope,false));
        assertEquals("delivery",blocked.issue().get("field"));
        TransferPublicationCheck.check(List.of(connection),options(choice("SFTP:2","DRAFT")),true);
        TransferPublicationCheck.check(List.of(variable,rule,Map.of("key","SFTP:2","credentialMissing",List.of(),"reused",true)),scope,true);
    }

    @Test public void emptyAndIncompleteAuthObjectsDoNotCountAsCredentials() {
        var type = TransferResourceType.EXTERNAL_DATASOURCE;
        assertFalse(TransferPublicationCheck.missingAuthentication(type,Map.of("authType","BEARER","authConfig",Map.of("nullPolicy","FAIL"))).isEmpty());
        var complete = Map.of("token", Map.of("kind","LITERAL","value","fixture"));
        assertTrue(TransferPublicationCheck.missingAuthentication(type,Map.of("authType","BEARER","authConfig",complete)).isEmpty());
        assertTrue(TransferPublicationCheck.missingAuthentication(TransferResourceType.EXTERNAL_API,Map.of("authMode","INHERIT")).isEmpty());
        assertFalse(TransferPublicationCheck.missingAuthentication(TransferResourceType.EXTERNAL_API,Map.of("authMode","BASIC","authApiConfig",complete)).isEmpty());
    }

    @Test public void legacyPreviewRemainsReadableButSubmissionWithMissingConfigurationIsBlocked() {
        var legacy = new TransferImportOptions(10L,"PROJECT","REUSE","REUSE","",false,null,null,Map.of());
        var rows = List.of(Map.of("key","DATABASE:1","credentialMissing",List.of("数据库密码")));
        TransferPublicationCheck.check(rows,legacy,false);
        assertThrows(IllegalArgumentException.class,()->TransferPublicationCheck.check(rows,legacy,true));
    }
}
