package com.hengshucredit.rule.server.transfer;

import com.hengshucredit.rule.model.entity.OfflineTransferLog;
import com.hengshucredit.rule.server.security.ConsoleAccessDeniedException;
import com.hengshucredit.rule.server.security.ConsoleAccessGuard;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import com.hengshucredit.rule.server.service.ConsoleOperatorResolver;
import com.hengshucredit.rule.server.service.OfflineTransferLogService;
import com.hengshucredit.rule.server.sql.TestSchemaTables;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.*;

public class TransferTaskStoreTest {
    private JdbcTemplate db;
    private TransferTaskStore store;
    private final UUID id = UUID.randomUUID();
    private final String session = "a".repeat(64);

    @Before public void setUp() throws Exception {
        db = new JdbcTemplate(new DriverManagerDataSource("jdbc:h2:mem:" + id + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""));
        TestSchemaTables.create(db, List.of("offline_transfer_part", "offline_transfer_action"));
        store = new TransferTaskStore(db);
    }

    @After public void close() { db.execute("SHUTDOWN"); }

    @Test public void largeTransfersKeepUnsignedBoundariesAndTailOffsets() throws Exception {
        long size = (5L << 30) + 3;
        store.createUpload(id, session, size, "two-models.zip");
        assertEquals(size, store.upload(id, session).size());
        assertEquals(TransferTaskStore.PART_SIZE, TransferTaskStore.partSize(size, 2048));
        assertEquals(TransferTaskStore.PART_SIZE, TransferTaskStore.partSize(size, 4096));
        assertEquals(3, TransferTaskStore.partSize(size, 5120));
        assertThrows(IllegalArgumentException.class, () -> TransferTaskStore.partSize(size, 5121));
        assertThrows(IllegalArgumentException.class, () -> TransferTaskStore.partSize(size, -1));
        store.receive(id, session, 5120, new ByteArrayInputStream(new byte[]{4,5,6}));
        assertThrows(IllegalArgumentException.class, () ->
                store.receive(id, session, 5120, new ByteArrayInputStream(new byte[]{4,5,7})));
        assertThrows(IllegalArgumentException.class, () ->
                store.writeFile(store.upload(id, session), java.io.OutputStream.nullOutputStream()));
    }

    @Test public void partsAreSessionBoundImmutableAndReassembledInOrder() throws Exception {
        byte[] first = new byte[TransferTaskStore.PART_SIZE];
        Arrays.fill(first, (byte) 17);
        byte[] tail = {42, 99};
        store.create(id, session, "UPLOAD", "OPEN", first.length + tail.length);
        assertThrows(IllegalArgumentException.class, () -> store.receive(id, "b".repeat(64), 1, new ByteArrayInputStream(tail)));
        store.receive(id, session, 1, new ByteArrayInputStream(tail));
        store.receive(id, session, 1, new ByteArrayInputStream(tail));
        assertThrows(IllegalArgumentException.class, () -> store.receive(id, session, 1, new ByteArrayInputStream(new byte[]{1,2})));
        assertThrows(IllegalArgumentException.class, () -> store.receive(id, session, 1, new ByteArrayInputStream(new byte[]{42})));
        assertThrows(IllegalArgumentException.class, () -> store.receive(id, session, Integer.MAX_VALUE, new ByteArrayInputStream(tail)));
        var out = new ByteArrayOutputStream();
        var file = store.upload(id, session);
        assertThrows(IllegalArgumentException.class, () -> store.writeFile(file, out));
        store.receive(id, session, 0, new ByteArrayInputStream(first));
        store.writeFile(file, out);
        byte[] expected = Arrays.copyOf(first, first.length + tail.length);
        System.arraycopy(tail, 0, expected, first.length, tail.length);
        assertArrayEquals(expected, out.toByteArray());
    }

    @Test public void retriedSubmitUsesOneExportAndDownloadRechecksResourceVisibility() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var exports = new AtomicInteger();
        var visible = new AtomicBoolean();
        var canDownloadModels = new AtomicBoolean();
        var roots = List.of(new TransferRootRequest("RULE", 1L));
        var exported = new OfflineResourceTransferService.ExportedPackage(null, new byte[]{3, 5});
        var transfer = new OfflineResourceTransferService() {
            @Override TransferBundle exportTo(List<TransferRootRequest> selected, boolean recursive, TransferProgress progress, java.io.OutputStream sink) throws java.io.IOException {
                assertEquals(roots, selected);
                assertTrue(recursive);
                exports.incrementAndGet();
                entered.countDown();
                try {
                    if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("未收到测试放行信号");
                } catch (InterruptedException stopped) { throw new IllegalStateException(stopped); }
                sink.write(exported.bytes());
                return exported.bundle();
            }
        };
        var audit = new OfflineTransferLogService() {
            @Override public Long recordExport(List<TransferRootRequest> selected, TransferBundle file, String digest, String actor) {
                assertEquals(roots, selected);
                assertSame(exported.bundle(), file);
                assertEquals(com.hengshucredit.rule.server.artifact.Sha256Digests.bytes(exported.bytes()), digest);
                return 12L;
            }
            @Override public void requireExportPermissions(long logId) {
                assertEquals(12L, logId);
                if (!canDownloadModels.get()) throw new ConsoleAccessDeniedException("model:download");
            }
            @Override public OfflineTransferLog getById(java.io.Serializable logId) {
                assertEquals(12L, logId);
                return visible.get() ? new OfflineTransferLog() : null;
            }
        };
        var login = new com.hengshucredit.rule.server.consolelogin.RuleEngineConsoleLoginProperties();
        login.setEnabled(false);
        var transaction = new TransactionTemplate(new DataSourceTransactionManager(db.getDataSource()));
        var tasks = new TransferTaskService(store, transfer, null, audit, new ConsoleProjectAccess(),
                new ConsoleAccessGuard(login, null), new ConsoleOperatorResolver(), transaction);
        var request = new TransferTaskService.Request(id, TransferTaskService.Operation.EXPORT, null, null,
                new TransferExportRequest(roots, true), null);
        try {
            assertEquals(id, tasks.submit(request, session));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            assertEquals(id, tasks.submit(request, session));
            assertThrows(IllegalArgumentException.class, () -> tasks.submit(request, "other"));
            release.countDown();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while ("RUNNING".equals(store.owned(id, session).status()) && System.nanoTime() < deadline) Thread.sleep(10);
            assertEquals("SUCCESS", store.owned(id, session).status());
            assertEquals(1, exports.get());
            assertThrows(ConsoleAccessDeniedException.class, () -> tasks.downloadable(id, session));
            visible.set(true);
            assertThrows(ConsoleAccessDeniedException.class, () -> tasks.downloadable(id, session));
            canDownloadModels.set(true);
            var out = new ByteArrayOutputStream();
            new TransferTaskStore(db).writeFile(tasks.downloadable(id, session), out);
            assertArrayEquals(exported.bytes(), out.toByteArray());
        } finally { release.countDown(); tasks.close(); }
    }

    @Test public void pollingReturnsOnlyNewActionsAndOneFinalResult() {
        store.create(id, session, "SET_PREVIEW", "RUNNING", 0);
        store.progress(id.toString(), 5, "读取项目清单");
        var first = store.actions(id.toString(), 0).get(0);
        assertTrue(Math.abs(first.time() - System.currentTimeMillis()) < 60000);
        store.progress(id.toString(), 85, "核对资源引用");
        store.finish(id.toString(), "SUCCESS", 0, Map.of("ready", true));
        var more = store.actions(id.toString(), Long.parseLong(first.id()));
        assertEquals(List.of("核对资源引用"), more.stream().map(TransferTaskStore.Action::message).toList());
        assertEquals(Map.of("ready", true), store.owned(id, session).result());
        assertThrows(IllegalStateException.class, () -> store.finish(id.toString(), "FAILED", 0, Map.of()));
        assertThrows(IllegalArgumentException.class, () -> store.owned(id, "b".repeat(64)));
    }

    @Test public void batchesPreserveEveryActionAndFlushTheLastPartialBatch() {
        store.create(id, session, "PREVIEW", "RUNNING", 0);
        String key = id.toString();
        var batches = new AtomicInteger();
        var counting = new TransferTaskStore(db) {
            @Override public void progressBatch(String task, List<TransferTaskProgress.Entry> entries) {
                batches.incrementAndGet();
                super.progressBatch(task, entries);
            }
        };
        try (var progress = new TransferTaskProgress(counting, key)) {
            for (int i = 0; i < 150; i++) progress.report(12, "资源 " + i);
        }
        var entries = store.actions(key, 0);
        assertTrue(batches.get() < 15);
        assertEquals(150, entries.size());
        for (int i = 0; i < entries.size(); i++) assertEquals("资源 " + i, entries.get(i).message());
    }

    @Test public void multipleWindowsPreserveTailDigestAndRejectBrokenInteriorParts() throws Exception {
        byte[] contents = new byte[TransferTaskStore.PART_SIZE * 5 + 19];
        new java.util.Random(17).nextBytes(contents);
        var key = id.toString();
        var file = java.nio.file.Files.createTempFile("transfer-parts-", ".zip");
        try {
            java.nio.file.Files.write(file, contents);
            store.create(id, session, "EXPORT", "RUNNING", 0);
            var saved = store.saveExport(key, file);
            assertEquals(com.hengshucredit.rule.server.artifact.Sha256Digests.bytes(contents), saved.digest());
            store.finish(key, "SUCCESS", saved.size(), Map.of());
            var task = store.owned(id, session);
            var out = new ByteArrayOutputStream();
            store.writeFile(task, out);
            assertArrayEquals(contents, out.toByteArray());
            db.update("UPDATE offline_transfer_part SET content=? WHERE task_id=? AND part_index=2", new byte[]{1}, key);
            assertThrows(IllegalStateException.class, () -> store.writeFile(task, java.io.OutputStream.nullOutputStream()));
            db.update("DELETE FROM offline_transfer_part WHERE task_id=? AND part_index=2", key);
            assertThrows(IllegalArgumentException.class, () -> store.writeFile(task, java.io.OutputStream.nullOutputStream()));
        } finally { java.nio.file.Files.deleteIfExists(file); }
    }

    @Test public void projectSetTasksCarryExactTargetIdsIntoPreviewAndPendingApproval() throws Exception {
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        var options = json.readValue("{\"setTargets\":{\"HENGSHUCREDIT\":\"9007199254740993\"},\"skipTestCases\":true,\"updateFunctions\":true,\"setOverwriteSelections\":{\"HENGSHUCREDIT\":{\"RULE:31\":\"token\"}}}",
                TransferImportOptions.class);
        assertThrows(IllegalArgumentException.class, options::requireSinglePackageOptions);
        var uploadId = UUID.randomUUID();
        store.create(uploadId, session, "UPLOAD", "OPEN", 1);
        store.receive(uploadId, session, 0, new ByteArrayInputStream(new byte[]{77}));
        List<Map<String,Long>> targets = new java.util.concurrent.CopyOnWriteArrayList<>();
        String digest = "b".repeat(64);
        var set = new TransferProjectSetService(null, null, null, null) {
            @Override Result process(java.io.InputStream input, long size, String expected, String actor,
                                     boolean functions, Map<String,Long> selected, Map<String,Map<String,String>> choices, boolean skipCases,
                                     TransferProgress progress, TransferImportDecisions decisions) {
                try (input) { assertEquals(77, input.read()); } catch (java.io.IOException ex) { throw new AssertionError(ex); }
                assertTrue(functions);
                assertTrue(skipCases);
                assertEquals(Map.of("HENGSHUCREDIT", Map.of("RULE:31", "token")), choices);
                assertEquals(targets.isEmpty() ? null : digest, expected);
                targets.add(selected);
                return new Result(digest,List.of(),expected == null,expected != null,0,List.of());
            }
        };
        var login = new com.hengshucredit.rule.server.consolelogin.RuleEngineConsoleLoginProperties();
        login.setEnabled(false);
        var transaction = new TransactionTemplate(new DataSourceTransactionManager(db.getDataSource()));
        var tasks = new TransferTaskService(store, null, set, null, new ConsoleProjectAccess(),
                new ConsoleAccessGuard(login, null), new ConsoleOperatorResolver(), transaction);
        var plans=new TransferImportPlanService(null,null,null,null,null,null,null,json,transaction.getTransactionManager()) {
            @Override public Map<String,Object> submit(java.nio.file.Path file,String fileName,boolean group,String expected,TransferImportOptions intent,String actor) throws java.io.IOException {
                assertTrue(group); assertEquals(digest,expected); assertArrayEquals(new byte[]{77},java.nio.file.Files.readAllBytes(file));
                assertTrue(intent.skipTestCases()); assertTrue(intent.updateFunctions());
                assertEquals(Map.of("HENGSHUCREDIT",Map.of("RULE:31","token")),intent.setOverwriteSelections());
                targets.add(intent.setTargets());
                return Map.of("digest",digest,"planStatus","PENDING","applied",false,"approvalRequestId",54);
            }
        };
        org.springframework.test.util.ReflectionTestUtils.setField(tasks,"importPlans",plans);
        try {
            for (var operation : List.of(TransferTaskService.Operation.SET_PREVIEW, TransferTaskService.Operation.SET_IMPORT)) {
                UUID taskId = UUID.randomUUID();
                var request = new TransferTaskService.Request(taskId, operation, uploadId,
                        operation == TransferTaskService.Operation.SET_IMPORT ? digest : null, null, options);
                tasks.submit(request, session);
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while ("RUNNING".equals(store.owned(taskId, session).status()) && System.nanoTime() < deadline) Thread.sleep(10);
                assertEquals("SUCCESS", store.owned(taskId, session).status());
                assertEquals(taskId, tasks.submit(request, session));
                var changed = json.readValue("{\"setOverwriteSelections\":{}}", TransferImportOptions.class);
                var changedRequest = new TransferTaskService.Request(taskId, operation, uploadId, request.digest(), null, changed);
                assertThrows(IllegalArgumentException.class, () -> tasks.submit(changedRequest, session));
                var receipt=tasks.status(taskId,session,0).result();
                assertEquals(digest,receipt.get("digest"));
                if(operation==TransferTaskService.Operation.SET_IMPORT) {
                    assertEquals("PENDING",receipt.get("planStatus")); assertEquals(false,receipt.get("applied"));
                }
            }
            assertEquals(List.of(Map.of("HENGSHUCREDIT",9007199254740993L), Map.of("HENGSHUCREDIT",9007199254740993L)), targets);
        } finally { tasks.close(); }
    }
}
