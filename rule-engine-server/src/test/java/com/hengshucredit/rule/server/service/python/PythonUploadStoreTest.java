package com.hengshucredit.rule.server.service.python;

import com.hengshucredit.rule.server.upload.UploadScanProperties;
import com.hengshucredit.rule.server.upload.UploadSecurity;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.Assert.*;

public class PythonUploadStoreTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    @Test public void fileDownloadChecksActualProjectBeforeAccessingExportedContent() {
        var model = new com.hengshucredit.rule.model.entity.RuleModel();
        model.setProjectId(87L);
        var checked = new java.util.ArrayList<String>();
        var access = new com.hengshucredit.rule.server.security.ConsoleProjectAccess() {
            @Override public void requirePermission(String permission, Long project) {
                assertEquals(Long.valueOf(87L), project);
                checked.add(permission);
                if ("model:download".equals(permission))
                    throw new com.hengshucredit.rule.server.security.ConsoleAccessDeniedException("只读");
            }
        };
        var controller = new PythonPackageController();
        org.springframework.test.util.ReflectionTestUtils.setField(controller, "access", access);
        assertThrows(com.hengshucredit.rule.server.security.ConsoleAccessDeniedException.class,
                () -> org.springframework.test.util.ReflectionTestUtils.invokeMethod(controller, "file", model, "asset.bin", true));
        assertEquals(java.util.List.of("model:view", "model:download"), checked);
    }
    @Test public void contractEditRescansAndReusesOpenArtifactOnlyWhenIdentical() throws Exception {
        var scans = new AtomicInteger();
        byte[] bytes = {1, 2, 3};
        var scanner = new UploadSecurity(new UploadScanProperties()) {
            @Override public Result scan(InputStream content) {
                scans.incrementAndGet();
                return new Result("CLEAN", "通过");
            }
        };
        try {
            var store = new PythonUploadStore(temp.getRoot().toPath(), scanner);
            var original = store.accept(new ByteArrayInputStream(bytes), bytes.length);
            Files.setLastModifiedTime(original.path(), java.nio.file.attribute.FileTime.fromMillis(1000000000000L));
            var timestamp = Files.getLastModifiedTime(original.path());
            try (var source = Files.newInputStream(original.path())) {
                assertEquals(original, store.accept(source, bytes.length));
                assertEquals(timestamp, Files.getLastModifiedTime(original.path()));
            }
            assertEquals(2, scans.get());
            Files.write(original.path(), new byte[]{3, 2, 1});
            var repaired = store.accept(new ByteArrayInputStream(bytes), bytes.length);
            assertArrayEquals(bytes, Files.readAllBytes(repaired.path()));
        } finally { scanner.close(); }
    }

    @Test public void onlyCompleteScannedStreamsReceiveAnImmutableReference() throws Exception {
        var calls = new AtomicInteger();
        byte[] original = new byte[131073];
        original[131072] = 7;
        var scanner = new UploadSecurity(new UploadScanProperties()) {
            @Override public Result scan(InputStream content) {
                try { assertArrayEquals(original, content.readAllBytes()); }
                catch (IOException e) { throw new AssertionError(e); }
                return calls.incrementAndGet() == 1 ? new Result("CLEAN", "通过") : new Result("PENDING", "扫描未完成");
            }
        };
        try {
            var store = new PythonUploadStore(temp.getRoot().toPath(), scanner);
            var ready = store.accept(new ByteArrayInputStream(original), original.length);
            assertEquals(original.length, ready.size());
            assertArrayEquals(original, Files.readAllBytes(ready.path()));
            assertThrows(IllegalArgumentException.class, () -> store.accept(new ByteArrayInputStream(original), original.length-1));
            assertThrows(IllegalArgumentException.class, () -> store.accept(new ByteArrayInputStream(original), original.length));
            assertEquals(2, calls.get());
            try (var files = Files.list(ready.path().getParent())) { assertEquals(java.util.List.of(ready.path()), files.toList()); }
        } finally { scanner.close(); }
    }
}
