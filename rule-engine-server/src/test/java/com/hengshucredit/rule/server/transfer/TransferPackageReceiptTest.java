package com.hengshucredit.rule.server.transfer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hengshucredit.rule.model.dto.GovernanceDraftRequest;
import com.hengshucredit.rule.model.dto.GovernanceSubmitRequest;
import com.hengshucredit.rule.model.entity.GovernanceApprovalRequest;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.artifact.Sha256Digests;
import com.hengshucredit.rule.server.governance.GovernanceApprovalService;
import com.hengshucredit.rule.server.governance.ResourceSnapshot;
import com.hengshucredit.rule.server.security.ConsoleAccessDeniedException;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import com.hengshucredit.rule.server.sql.TestSchemaTables;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.*;

import static org.junit.Assert.*;

public class TransferPackageReceiptTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private final JdbcTemplate db = new JdbcTemplate(new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa",""));
    private final AtomicReference<ConsoleProjectAccess.Scope> scope = new AtomicReference<>();
    private final ConsoleProjectAccess projects = new ConsoleProjectAccess() {
        @Override public Scope current() { return scope.get(); }
        @Override public <T> T withImportApplicant(long userId, java.util.function.Supplier<T> action) {
            assertEquals(7L, userId);
            return action.get();
        }
    };
    private final AtomicLong next = new AtomicLong(100);
    private final TransferImportOptions options = new TransferImportOptions(11L,"PROJECT","REUSE","REUSE","",false,null,null,Map.of());
    private final Map<String,Object> selected = Map.of("key","RULE:1","resourceType","RULE","resourceCode","RULE_A","destinationProjectId",11);

    @Before public void setup() throws Exception {
        TestSchemaTables.create(db,List.of("offline_import_plan_part","offline_import_plan_scope","offline_import_plan_progress","governance_approval_request"));
        scope.set(new ConsoleProjectAccess.Scope(7L,Set.of(11L),Set.of("transfer:import","rule:view")));
    }
    @After public void close() { db.execute("SHUTDOWN"); }

    private TransferImportPlanService service() {
        var transfer = new OfflineResourceTransferService() {
            @Override Map<String,Object> preview(TransferBundleCodec.Decoded file,TransferImportOptions ignored,TransferProgress progress) {
                return Map.of("resources",List.of(selected),"packageDigest",file.packageDigest());
            }
        };
        var approvals = new GovernanceApprovalService() {
            @Override public com.hengshucredit.rule.server.governance.GovernanceRequestDetail detail(Long id) {
                assertEquals(next.get(), id.longValue());
                return null;
            }
            @Override public GovernanceApprovalRequest createDraft(GovernanceDraftRequest draft,String actor) {
                var request=new GovernanceApprovalRequest();
                request.setId(next.incrementAndGet());
                db.update("INSERT INTO governance_approval_request(id,actor_user_id,request_no,resource_type,resource_id,project_id,action,status,applicant,draft_snapshot_json) VALUES(?,7,?,'TRANSFER_PLAN',0,11,'CREATE','PENDING',?,?)",
                        request.getId(),"P"+request.getId(),actor,draft.getSnapshotJson());
                return request;
            }
            @Override public GovernanceApprovalRequest submit(Long id,GovernanceSubmitRequest ignored,String actor) { return null; }
        };
        return new TransferImportPlanService(new TransferImportPlanStore(db),transfer,null,null,approvals,projects,null,
                new ObjectMapper(),new DataSourceTransactionManager(db.getDataSource()));
    }

    private static TransferBundle bundle() {
        var rule = new TransferBundle.Resource("RULE:1",Map.of("ruleCode","RULE_A","ruleName","授信","scope","PROJECT","projectId",2,"implScript","SOURCE_SCRIPT_SECRET"),List.of(),List.of());
        var hidden = new TransferBundle.Resource("DATABASE:2",Map.of("datasourceCode","HIDDEN_DB","datasourceName","其他数据源","scope","PROJECT","projectId",2,"password","SOURCE_PASSWORD"),List.of(),List.of());
        var other = new TransferBundle.Resource("RULE:2",Map.of("ruleCode","RULE_B","ruleName","未勾选规则","scope","PROJECT","projectId",2),List.of(),List.of());
        return new TransferBundle(List.of(rule.key()),List.of(rule,hidden,other),List.of());
    }

    @Test public void recoveryClaimsOnlyTheAuthorizedFailureAndKeepsItsCheckpointWhenQueueIsFull() throws Exception {
        var file = Files.write(tmp.newFile("resume.zip").toPath(),new TransferBundleCodec().encode(bundle()));
        var service = service();
        var submitted = service.submit(file,"resume.zip",false,null,options,"operator");
        long id = ((Number)submitted.get("planId")).longValue();
        var store = new TransferImportPlanStore(db);
        var failure = Map.<String,Object>of("completedSteps",3,"failureStamp","first","issues",List.of(Map.of("code","MISSING")));
        store.status(id,"FAILED",failure);
        var attempts = new AtomicLong();
        var tasks = new TransferTaskService(null,null,null,null,projects,null,null,null) {
            @Override boolean scheduleApproved(Runnable operation) { return attempts.incrementAndGet() > 1; }
        };
        org.springframework.test.util.ReflectionTestUtils.setField(service,"tasks",tasks);
        assertThrows(IllegalArgumentException.class,()->service.resumeFailure(id,"first","operator","已补齐"));
        db.update("UPDATE governance_approval_request SET status='APPROVED' WHERE id=?",submitted.get("approvalRequestId"));
        assertThrows(IllegalArgumentException.class,()->service.resumeFailure(id,"bad","operator","已补齐"));
        assertThrows(IllegalArgumentException.class,()->service.resumeFailure(id,"first","operator"," "));
        var authorized = scope.get();
        scope.set(new ConsoleProjectAccess.Scope(7L,Set.of(11L),Set.of("transfer:import")));
        assertFalse(service.detail(id).containsKey("failureStamp"));
        assertThrows(ConsoleAccessDeniedException.class,()->service.resumeFailure(id,"first","operator","已补齐"));
        scope.set(authorized);
        assertEquals(0,attempts.get());
        service.resumeFailure(id,"first","operator","已补齐");
        var blocked = service.detail(id);
        assertEquals("FAILED",blocked.get("planStatus"));
        assertTrue(blocked.get("execution").toString().contains("QUEUE_FULL"));
        String stamp = (String)blocked.get("failureStamp");
        assertNotNull(stamp);
        assertNotEquals("first",stamp);
        assertThrows(IllegalArgumentException.class,()->service.resumeFailure(id,"first","operator","排队"));
        var receipt = service.resumeFailure(id,stamp,"operator","队列空闲");
        assertEquals("STAGED",receipt.get("planStatus"));
        assertEquals(submitted.get("approvalRequestId"),receipt.get("approvalRequestId"));
        assertEquals(3,((Number)store.find(id,false).result().get("completedSteps")).intValue());
        assertFalse(service.detail(id).containsKey("failureStamp"));
        assertThrows(IllegalArgumentException.class,()->service.resumeFailure(id,stamp,"operator","排队"));
        assertEquals(2,attempts.get());
    }

    @Test public void rejectedAttachmentSurvivesResubmissionRestartAndLegacyInventoryRecovery() throws Exception {
        var file=tmp.newFile("input.zip").toPath();
        byte[] bytes=new TransferBundleCodec().encode(bundle());
        Files.write(file,bytes);
        var service=service();
        var first=service.submit(file,"C:\\fakepath\\送审方案.zip",false,null,options,"operator");
        long id=((Number)first.get("planId")).longValue();
        long approval=((Number)first.get("approvalRequestId")).longValue();
        assertEquals(first,service.submit(file,"重传别名.zip",false,null,options,"operator"));
        var store=new TransferImportPlanStore(db);
        var adapter=new TransferImportPlanAdapter(store,service);
        var snapshot=ResourceSnapshot.ofJson(CanonicalJson.write(service.snapshot(store.find(id,false))));
        assertThrows(IllegalArgumentException.class,()->adapter.onCreateApprovalTerminated(snapshot,"reviewer","其他申请","REJECTED",approval+1));
        adapter.onCreateApprovalTerminated(snapshot,"reviewer","缺少业务签批","REJECTED",approval);
        db.update("UPDATE governance_approval_request SET status='REJECTED',review_comment='缺少业务签批' WHERE id=?",approval);
        var fresh=service();
        var detail=fresh.detail(id);
        assertEquals("送审方案.zip",detail.get("packageName"));
        assertEquals("RESOURCE_PACKAGE",detail.get("packageKind"));
        assertEquals(Sha256Digests.bytes(bytes),detail.get("packageDigest"));
        assertEquals(bytes.length,detail.get("packageSize"));
        assertEquals("REJECTED",detail.get("planStatus"));
        assertEquals("缺少业务签批",detail.get("reviewComment"));
        @SuppressWarnings("unchecked") var entries=(List<Map<String,Object>>)detail.get("packageEntries");
        assertEquals(3,entries.size());
        assertTrue(entries.stream().anyMatch(row->"RULE_A".equals(row.get("resourceCode")) && Boolean.TRUE.equals(row.get("selected"))));
        assertTrue(entries.stream().anyMatch(row->"RULE_B".equals(row.get("resourceCode")) && Boolean.FALSE.equals(row.get("selected"))));
        assertTrue(entries.contains(Map.of("selected",false,"restricted",true)));
        for (var secret : List.of("SOURCE_SCRIPT_SECRET","SOURCE_PASSWORD","HIDDEN_DB","implScript","password"))
            assertFalse(CanonicalJson.write(detail).contains(secret));
        var nextReceipt=fresh.submit(file,"重新审批.zip",false,null,options,"operator");
        assertNotEquals(first.get("planId"),nextReceipt.get("planId"));
        assertEquals("送审方案.zip",fresh.detail(id).get("packageName"));
        var legacy=store.find(id,false).intent(); legacy.remove("packageEntries"); legacy.remove("packageName");
        db.update("UPDATE offline_import_plan SET plan_json=? WHERE id=?",CanonicalJson.write(legacy),id);
        var recovered=service().detail(id);
        assertNull(recovered.get("packageName"));
        assertEquals(entries,recovered.get("packageEntries"));
        assertTrue(store.find(id,false).intent().containsKey("packageEntries"));
        scope.set(new ConsoleProjectAccess.Scope(8L,Set.of(11L),Set.of("transfer:view","rule:view","approval:view","approval:approve")));
        assertThrows(ConsoleAccessDeniedException.class,()->fresh.detail(id));
        scope.set(new ConsoleProjectAccess.Scope(8L,Set.of(12L),Set.of("transfer:view","account:cross-record-view","rule:view","approval:view","approval:approve")));
        assertThrows(ConsoleAccessDeniedException.class,()->fresh.detail(id));
        scope.set(new ConsoleProjectAccess.Scope(8L,Set.of(11L),Set.of("transfer:view","account:cross-record-view","rule:view","approval:view","approval:approve")));
        assertEquals(entries,fresh.detail(id).get("packageEntries"));
    }

    @Test public void setMembersKeepSeparateSelectionsEvenWhenSourceIdsCollide() throws Exception {
        var file=tmp.newFile("set.zip").toPath();
        byte[] member=new TransferBundleCodec().encode(bundle());
        String digest=Sha256Digests.bytes(member);
        var manifest=Map.of("format","TIANSHU_PROJECT_SET_V1","projects",List.of(Map.of("code","A","sha256",digest),Map.of("code","B","sha256",digest)));
        try (var zip=new ZipOutputStream(Files.newOutputStream(file))) {
            put(zip,"project-set.json",CanonicalJson.writeBytes(manifest)); put(zip,"projects/1.zip",member); put(zip,"projects/2.zip",member);
        }
        var inventory=new TransferPackageInventory();
        TransferProjectSetService.restoreInventory(file,inventory);
        var row=new HashMap<>(selected); row.put("member","A");
        var entries=TransferPackageInventory.visible(inventory.bind(true,options,List.of(row)),scope.get());
        assertEquals(6,entries.size());
        assertTrue(entries.stream().anyMatch(item->"A".equals(item.get("member")) && "RULE:1".equals(item.get("key")) && Boolean.TRUE.equals(item.get("selected"))));
        assertTrue(entries.stream().anyMatch(item->"B".equals(item.get("member")) && "RULE:1".equals(item.get("key")) && Boolean.FALSE.equals(item.get("selected"))));
    }

    private static void put(ZipOutputStream zip,String name,byte[] value) throws Exception {
        var crc=new CRC32(); crc.update(value);
        var entry=new ZipEntry(name); entry.setMethod(ZipEntry.STORED); entry.setSize(value.length); entry.setCrc(crc.getValue());
        zip.putNextEntry(entry); zip.write(value); zip.closeEntry();
    }
}
