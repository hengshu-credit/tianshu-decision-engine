package com.hengshucredit.rule.server.transfer;

import com.hengshucredit.rule.server.security.ConsoleAccessDeniedException;
import com.hengshucredit.rule.server.security.ConsolePermissionService;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import com.hengshucredit.rule.server.security.ConsoleResourceAccess;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.BeforeClass;
import org.junit.Test;
import org.springframework.test.util.ReflectionTestUtils;
import static org.junit.Assert.*;

public class TransferOverwriteGrantTest {
    @BeforeClass public static void mappers() { OfflineProjectBindingTest.metadata(); }

    @Test public void overwriteAndImportMustBeGrantedInTheSameProjectOrGlobalScope() {
        var split = new ConsoleProjectAccess.Scope(1L, Set.of(1L, 2L), Set.of(), false, false, true,
                Map.of(1L, Map.of("transfer:import","ALLOW"), 2L, Map.of("transfer:overwrite","ALLOW")));
        assertFalse(split.can("transfer:overwrite"));
        var assigned = new ConsoleProjectAccess.Scope(1L, Set.of(1L, 2L), Set.of("transfer:overwrite", "transfer:import"), false, true, false,
                Map.of(2L, Map.of("transfer:import","DENY")));
        assertTrue(assigned.can("transfer:overwrite",1L));
        assertFalse(assigned.can("transfer:overwrite",2L));
        assertFalse(assigned.can("transfer:overwrite",0L));
    }

    @Test public void eachApprovedTransactionReloadsBothAccountsAndDoesNotRequireApplicantApproval() {
        var scopes = new HashMap<Long,ConsoleProjectAccess.Scope>();
        var writer = Set.of("transfer:import", "transfer:overwrite", "approval:submit");
        scopes.put(1L, new ConsoleProjectAccess.Scope(1L,Set.of(99L),writer,false,false,false,Map.of()));
        var reviewer = Set.of("transfer:import", "transfer:overwrite", "approval:approve");
        scopes.put(2L, new ConsoleProjectAccess.Scope(2L,Set.of(42L,99L),reviewer,false,false,false,Map.of()));
        var access = new ConsoleProjectAccess() {
            @Override public Scope current() { var scoped = super.current(); return scoped == null ? scopes.get(2L) : scoped; }
        };
        ReflectionTestUtils.setField(access, "permissions", new ConsolePermissionService() {
            @Override public ConsoleProjectAccess.Scope scope(Long id) { return scopes.get(id); }
        });
        access.withImportApplicant(1L, () -> {
            access.requirePermission("transfer:overwrite",99L);
            access.requirePermission("approval:approve",99L);
            assertThrows(ConsoleAccessDeniedException.class, () -> access.requirePermission("transfer:overwrite",42L));
            return null;
        });
        scopes.put(1L, new ConsoleProjectAccess.Scope(1L,Set.of(99L),Set.of("transfer:import")));
        assertThrows(ConsoleAccessDeniedException.class, () -> access.withImportApplicant(1L, () -> {
            access.requirePermission("transfer:overwrite",99L); return null;
        }));
        access.requirePermission("transfer:overwrite",42L);
    }

    @Test public void legacyOverwriteChecksTheExistingRowEvenWithoutExplicitDecisions() {
        var options = new TransferImportOptions(99L, "PROJECT", "REUSE", "OVERWRITE", "_copy", false, null, null, Map.of());
        var data = Map.<String,Object>of("projectId",7L,"scope","PROJECT","datasourceCode","warehouse","datasourceName","new");
        var resource = new TransferBundle.Resource("DATABASE:72",data,List.of(),List.of());
        var archive = new TransferBundleCodec().encode(new TransferBundle(List.of(resource.key()),List.of(resource),List.of()));
        var f = new OfflineProjectBindingTest.Fixture();
        f.seed("DATABASE",19L,99L,Map.of("projectId",99L,"scope","PROJECT","datasourceCode","warehouse","datasourceName","old"));
        Set<String> grants = Set.of("database:view","database:edit","database:submit","database:approve","database:upload","approval:submit","approval:approve","transfer:import");
        var scope = new ConsoleProjectAccess.Scope(7L,Set.of(99L),grants);
        var access = new ConsoleProjectAccess() { @Override public Scope current() { return scope; } };
        ReflectionTestUtils.setField(f.service,"consoleProjects",access);
        ReflectionTestUtils.setField(f.service,"consoleResources",new ConsoleResourceAccess(access,null,null) {
            @Override public Long projectForResource(String type, Long id) {
                assertEquals("DATABASE",type); assertEquals(Long.valueOf(19L),id); return 99L;
            }
        });
        assertThrows(ConsoleAccessDeniedException.class, () -> f.service.apply(archive,options,"importer"));
        assertTrue(f.drafts.isEmpty());
    }

    @Test public void explicitIndependentVersionCannotBeTurnedIntoFixedOverwriteByOldMemberSelections() {
        var item = new TransferBundle.Resource("RULE:1", Map.of(), List.of(), List.of(), List.of(), List.of(), 3);
        var opts = new TransferImportOptions(99L, "PROJECT", "REUSE", "OVERWRITE", "_copy", false,null,null,Map.of())
                .withOverwriteSelection(Map.of(item.key(),"token"));
        var choice = new TransferImportDecisions.Row("",item.key(),42L,null,null,3,false,"NEW_VERSION","PUBLISH",null,null,null,null,null);
        var reviewed = opts.reviewedMember("",new TransferImportDecisions(Map.of(),null,List.of(choice)));
        assertTrue(reviewed.fixedImport(item));
        assertFalse(reviewed.overwritesFixed(item.key(),true));
        assertTrue(opts.overwritesFixed(item.key(),true));
    }

    @Test public void approvalChecksBothTheApplicantOverwriteAndTheReviewersModuleApproval() {
        var identities = new HashMap<Long,ConsoleProjectAccess.Scope>();
        var writer = Set.of("transfer:import","transfer:overwrite","database:view","database:edit","approval:submit");
        var reviewer = Set.of("transfer:import","transfer:overwrite","database:view","approval:approve");
        identities.put(1L,new ConsoleProjectAccess.Scope(1L,Set.of(42L),writer));
        identities.put(2L,new ConsoleProjectAccess.Scope(2L,Set.of(99L),reviewer));
        var access = new ConsoleProjectAccess() {
            @Override public Scope current() { var bound=super.current(); return bound==null ? identities.get(2L):bound; }
        };
        ReflectionTestUtils.setField(access,"permissions",new ConsolePermissionService() {
            @Override public ConsoleProjectAccess.Scope scope(Long id) {return identities.get(id);}
        });
        var states = new java.util.ArrayList<String>();
        var store = new TransferImportPlanStore(null) {
            @Override void status(long id,String state,Map<String,Object> result) {states.add(state);}
        };
        var plans = new TransferImportPlanService(store,null,null,null,null,access,null,null,null);
        ReflectionTestUtils.setField(plans,"resourceAccess",new ConsoleResourceAccess(access,null,null) {
            @Override public Long projectForResource(String type,Long id) {
                assertEquals("DATABASE",type); assertEquals(Long.valueOf(72),id); return 99L;
            }
        });
        Map<String,Object> row=Map.of("resourceType","DATABASE","targetId","72","requiresOverwrite",true,"requiresPublicationApproval",true);
        var plan=new TransferImportPlanStore.Plan(3,1,7L,"file","review",1,Map.of("resources",List.of(row),"targetProjects",List.of(99)), "PENDING",Map.of());
        assertThrows(ConsoleAccessDeniedException.class,()->plans.approved(plan,7,"reviewer"));
        identities.put(1L,new ConsoleProjectAccess.Scope(1L,Set.of(99L),writer));
        assertThrows(ConsoleAccessDeniedException.class,()->plans.approved(plan,7,"reviewer"));
        assertTrue(states.isEmpty());
        var publish = new java.util.HashSet<>(reviewer);
        publish.add("database:approve");
        identities.put(2L,new ConsoleProjectAccess.Scope(2L,Set.of(99L),publish));
        org.springframework.transaction.support.TransactionSynchronizationManager.initSynchronization();
        try { plans.approved(plan,7,"reviewer"); } finally { org.springframework.transaction.support.TransactionSynchronizationManager.clearSynchronization(); }
        assertEquals(List.of("READY"),states);
    }

    @Test public void publishPreviewChecksSubmissionPermissionsWithoutRequiringApprovalPermission() {
        var f = new OfflineProjectBindingTest.Fixture();
        var grants = Set.of("transfer:import","database:view","database:create","database:upload","database:submit","approval:submit");
        var access = new ConsoleProjectAccess() {
            @Override public Scope current() { return new Scope(1L,Set.of(99L),grants,false,false,false,Map.of()); }
        };
        ReflectionTestUtils.setField(f.previewService,"transferAccess",access);
        var item = new TransferBundle.Resource("DATABASE:12",Map.of("datasourceCode","wh","scope","PROJECT","projectId",7L),List.of(),List.of());
        var file = new TransferBundleCodec().encode(new TransferBundle(List.of(item.key()),List.of(item),List.of()));
        var options = new TransferImportOptions(99L,"PROJECT","REUSE","OVERWRITE","_copy",false,null,null,Map.of());
        var result = f.previewService.preview(file,options);
        assertEquals(List.of(),result.getOrDefault("permissionIssues",List.of()));
        var row = (Map<?,?>)((List<?>)result.get("resources")).get(0);
        assertEquals(99L,row.get("targetProjectId"));
        assertEquals(false,row.get("canOverwriteVersion"));
        assertEquals(false,row.get("requiresOverwrite"));
    }
}
