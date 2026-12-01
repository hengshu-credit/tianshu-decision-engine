package com.hengshucredit.rule.server.transfer;

import com.hengshucredit.rule.server.artifact.CanonicalJson;
import java.util.List;
import java.util.Map;
import org.junit.BeforeClass;
import org.junit.Test;
import static org.junit.Assert.*;

public class OfflineOverwriteSelectionTest {
    private final TransferImportOptions options = new TransferImportOptions(null, "GLOBAL", "REUSE", "OVERWRITE", "", false, null, null, Map.of());

    @BeforeClass public static void metadata() { OfflineProjectBindingTest.metadata(); }

    private static TransferBundle.Resource function(long id, String code, String body) {
        return new TransferBundle.Resource("FUNCTION:" + id, Map.of("funcCode", code, "implScript", body), List.of(), List.of());
    }

    private static byte[] bundle() {
        var changed = function(1, "score", "return 2");
        var consumer = new TransferBundle.Resource("FUNCTION:2", Map.of("funcCode", "consume", "functionId", 1),
                List.of(new TransferBundle.Reference("/functionId", changed.key(), null)), List.of());
        var same = function(3, "same", "return 0");
        var created = function(4, "newFn", "return 3");
        return new TransferBundleCodec().encode(new TransferBundle(List.of(consumer.key(),same.key(),created.key()),
                List.of(consumer, changed, same, created), List.of()));
    }

    private OfflineProjectBindingTest.Fixture fixture() {
        var db = new OfflineProjectBindingTest.Fixture();
        db.seed("FUNCTION", 55L, 0L, function(1, "score", "return 1").configuration());
        db.seed("FUNCTION", 66L, 0L, function(3, "same", "return 0").configuration());
        return db;
    }

    private TransferOverwriteCandidate only(OfflineProjectBindingTest.Fixture db, byte[] bytes) {
        var list = (List<?>)db.previewService.preview(bytes, options).get("overwriteCandidates");
        assertEquals(1, list.size());
        var item = (TransferOverwriteCandidate)list.get(0);
        assertEquals("FUNCTION:1", item.sourceKey());
        assertEquals("FUNCTION:55", item.targetKey());
        assertEquals(Long.valueOf(0L), item.targetProjectId());
        assertEquals(List.of("implScript"), item.changedFields());
        assertFalse(CanonicalJson.write(item).contains("return 1"));
        return item;
    }

    @Test public void emptySelectionSkipsOnlyTheCandidateAndItsConsumerWhileEqualAndNewResourcesProceed() {
        var db = fixture();
        byte[] bytes = bundle();
        only(db, bytes);
        var result = db.service.apply(bytes, options.withOverwriteSelection(Map.of()), "operator");
        var rows = (List<?>)result.get("resources");
        var statuses = new java.util.HashMap<String,Object>();
        for (Object raw : rows) {
            var row = (Map<?,?>)raw;
            statuses.put((String)row.get("sourceKey"), row.get("status"));
        }
        assertEquals(Map.of("FUNCTION:1","SKIPPED","FUNCTION:2","SKIPPED","FUNCTION:3","REUSED","FUNCTION:4","CREATED"), statuses);
        assertEquals(Map.of("FUNCTION:3", 66L, "FUNCTION:4", 200L), result.get("resourceIdMapping"));
        assertEquals(1, db.drafts.size());
    }

    @Test public void checkedCandidateOverwritesOnlyItsRealTargetAndDownstreamUsesPreservedId() {
        var db = fixture();
        byte[] bytes = bundle();
        var item = only(db, bytes);
        db.service.apply(bytes, options.withOverwriteSelection(Map.of(item.sourceKey(),item.token())), "operator");
        assertEquals(Long.valueOf(55), db.drafts.get(0).getResourceId());
        var consumer = db.drafts.stream().map(draft -> CanonicalJson.readMap(draft.getSnapshotJson()))
                .filter(config -> "consume".equals(config.get("funcCode"))).findFirst().orElseThrow();
        assertEquals(55, consumer.get("functionId"));
    }

    @Test public void fabricatedEntryOrChangedTargetRejectsTheWholeRequestBeforeWrites() {
        var db = fixture();
        byte[] bytes = bundle();
        var item = only(db, bytes);
        for (var forged : List.of(Map.of("FUNCTION:4", item.token()), Map.of(item.sourceKey(),"wrong"))) {
            assertThrows(IllegalArgumentException.class, () -> db.service.apply(bytes, options.withOverwriteSelection(forged), "operator"));
        }
        db.versions.get(55L).setSnapshotJson(CanonicalJson.write(function(1, "score", "changed again").configuration()));
        assertThrows(IllegalArgumentException.class, () -> db.service.apply(bytes, options.withOverwriteSelection(Map.of(item.sourceKey(),item.token())), "operator"));
        assertTrue(db.drafts.isEmpty());
    }

    @Test public void suffixPolicyReusesAnIdenticalVariableAndItsRemappedConsumer() {
        var db = new OfflineProjectBindingTest.Fixture();
        var variable = new TransferBundle.Resource("VARIABLE:1",Map.of("varCode","score","varType","NUMBER"),List.of(),List.of());
        var consumer = new TransferBundle.Resource("FUNCTION:2",Map.of("funcCode","rate","varId",1),
                List.of(new TransferBundle.Reference("/varId","VARIABLE:1",null)),List.of());
        db.seed("VARIABLE",8L,0L,variable.configuration());
        db.seed("FUNCTION",9L,0L,Map.of("funcCode","rate","varId",8));
        var bytes = new TransferBundleCodec().encode(new TransferBundle(List.of(consumer.key()),List.of(variable,consumer),List.of()));
        var suffix = new TransferImportOptions(null,"GLOBAL","SUFFIX","SUFFIX","_imported",false,null,null,Map.of()).withOverwriteSelection(Map.of());
        var preview = db.previewService.preview(bytes,suffix);
        assertEquals(List.of(),preview.get("overwriteCandidates"));
        assertTrue(((List<?>)preview.get("resources")).stream().allMatch(row -> Boolean.TRUE.equals(((Map<?,?>)row).get("reused"))));
        var result = db.service.apply(bytes,suffix,"operator");
        assertEquals(Map.of("VARIABLE:1",8L,"FUNCTION:2",9L),result.get("resourceIdMapping"));
        assertTrue(db.drafts.isEmpty());
    }

    @Test public void explicitConnectionCredentialsCompareTheirActualEffectiveDigest() {
        var properties = new com.hengshucredit.rule.server.auth.ProjectAuthProperties();
        properties.setActiveKeyId("test");
        properties.setMasterKeys(Map.of("test","test-only-credential-comparison-material"));
        var secrets = new com.hengshucredit.rule.server.governance.GovernanceSecretCodec(new com.hengshucredit.rule.server.auth.CredentialCipher(properties));
        var adapterType = com.hengshucredit.rule.server.governance.GovernedResourceAdapter.class;
        var adapter = adapterType.cast(java.lang.reflect.Proxy.newProxyInstance(adapterType.getClassLoader(), new Class<?>[]{adapterType},
                (proxy, method, args) -> switch (method.getName()) {
                    case "resourceType" -> "DATABASE";
                    case "normalizeDraft" -> secrets.normalize((com.hengshucredit.rule.server.governance.ResourceSnapshot)args[0], java.util.Set.of("password"));
                    default -> throw new AssertionError(method.getName());
                }));
        var registry = new com.hengshucredit.rule.server.governance.GovernedResourceAdapterRegistry(List.of(adapter));
        var config = Map.<String,Object>of("datasourceCode","db","password","test-only-value");
        var stored = secrets.normalize(com.hengshucredit.rule.server.governance.ResourceSnapshot.ofJson(CanonicalJson.write(config)), java.util.Set.of("password"));
        var target = CanonicalJson.readMap(stored.snapshotJson());
        assertEquals("IDENTICAL",TransferResourceComparison.importConflict(TransferResourceType.DATABASE,config,target,stored,registry,null));
        assertEquals("ENVIRONMENT_REVIEW_REQUIRED",TransferResourceComparison.importConflict(TransferResourceType.DATABASE,target,target,stored,registry,null));
        for (var changed : List.of(Map.<String,Object>of("datasourceCode","db","password","other"), Map.<String,Object>of("datasourceCode","db","clearCredentials",List.of("password")))) {
            assertEquals("ENVIRONMENT_REVIEW_REQUIRED", TransferResourceComparison.importConflict(TransferResourceType.DATABASE,changed,target,stored,registry,null));
        }
    }

    @Test public void contextAndFixedVersionDependenciesPropagateButProjectOwnershipDoesNot() {
        var candidate = new TransferOverwriteCandidate("RULE:4","RULE:6","RULE","r",9L,List.of("content"),"token");
        var project = new TransferOverwriteCandidate("PROJECT:3","PROJECT:9","PROJECT","p",9L,List.of("auth"),"token2");
        var variable = new TransferBundle.Resource("VARIABLE:2",Map.of(), List.of(),List.of(),List.of(),
                List.of(Map.of("contextDefinitionId",4)));
        var rule = new TransferBundle.Resource("RULE:12",Map.of(), List.of(),List.of(),
                List.of(Map.of("ownerId",2,"refType","VARIABLE")),List.of());
        var standalone = new TransferBundle.Resource("FUNCTION:1", Map.of("projectId",3),
                List.of(new TransferBundle.Reference("/projectId","PROJECT:3",null)), List.of());
        var skipped = TransferOverwriteCandidate.skipped(List.of(rule, standalone, variable), List.of(candidate,project), Map.of(),true);
        assertEquals(java.util.Set.of("RULE:4","PROJECT:3","VARIABLE:2","RULE:12"),skipped.keySet());
    }
}
