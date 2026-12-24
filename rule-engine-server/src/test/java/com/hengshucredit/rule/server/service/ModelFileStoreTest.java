package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.model.entity.RuleModel;
import com.hengshucredit.rule.server.artifact.DecisionArtifactPackage;
import com.hengshucredit.rule.server.artifact.PythonArtifactModels;
import com.hengshucredit.rule.server.artifact.RuleDependencyClosureService;
import com.hengshucredit.rule.server.artifact.Sha256Digests;
import com.hengshucredit.rule.server.model.ModelFileFormat;
import com.hengshucredit.rule.server.service.python.PythonUploadStore;
import com.hengshucredit.rule.server.upload.UploadScanProperties;
import com.hengshucredit.rule.server.upload.UploadSecurity;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;

import static org.junit.Assert.*;

public class ModelFileStoreTest {
    @Test public void pythonArchiveReferencesKeepCompoundSuffixAndCheckContainer() throws Exception {
        var files = store(temp.getRoot().toPath(), "CLEAN");
        for (String ext : List.of(".7Z", ".tar.bz2", ".TBZ2", ".tar.xz", ".txz", ".tgz", ".tar.gz", ".zip")) {
            String name = "权重" + ext;
            assertEquals(ModelFileFormat.PYTHON, ModelFileFormat.detect(name));
            byte[] prefix = java.util.HexFormat.of().parseHex(switch (ext) {
                case ".7Z" -> "377abcaf271c";
                case ".tar.bz2", ".TBZ2" -> "425a6839";
                case ".tar.xz", ".txz" -> "fd377a585a00";
                case ".zip" -> "504b0304";
                default -> "1f8b0800000000000000";
            });
            var path = Files.write(temp.newFile().toPath(), prefix);
            String digest = Sha256Digests.bytes(prefix);
            var staged = new PythonUploadStore.Verified(path, digest, prefix.length);
            String ref = files.acceptPython(7L, name, staged);
            assertTrue(ref.endsWith("--" + digest + ext.toLowerCase(java.util.Locale.ROOT)));
            assertEquals(digest, ModelFileStore.contentDigest(ref));
            files.verifyPythonReference(7L, ref, digest);
            assertThrows(IllegalArgumentException.class, () -> files.acceptPython(7L, name,
                    new PythonUploadStore.Verified(path, digest, (1L << 30) + 1)));
            assertThrows(IllegalArgumentException.class, () -> ModelFileFormat.checkPythonContainer(name, new byte[512]));
        }
    }

    @Test public void onlyPythonStreamingUploadsAllowOneGiBibyte() {
        var service = new RuleModelService();
        checkSize(service, "model.zip", 1L << 30);
        checkSize(service, "model.7z", 1L << 30);
        assertThrows(IllegalArgumentException.class, () -> checkSize(service, "model.pmml", 1L << 30));
        assertThrows(IllegalArgumentException.class, () -> checkSize(service, "model.zip", (1L << 30) + 1));
    }

    private static void checkSize(RuleModelService service, String filename, long size) {
        var file = new org.springframework.mock.web.MockMultipartFile("file", filename, null, new byte[]{1}) {
            @Override public long getSize() { return size; }
        };
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "validateModelFileSize", file);
    }

    @Test public void oversizedPythonSnapshotPinsOnlyTheScannedArchiveAndRejectsDrift() throws Exception {
        Path root = temp.newFolder().toPath();
        var files = store(root, "CLEAN");
        var model = new RuleModel();
        model.setId(1L);
        model.setProjectId(7L);
        model.setCurrentVersion(2);
        model.setModelFileName("logic.py");
        model.setModelFormat(ModelFileFormat.PYTHON);
        model.setInputFields(List.of());
        model.setOutputFields(List.of());
        byte[] original = "x".repeat(1024 * 1024 + 1).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        Path source = Files.write(temp.newFile().toPath(), original);
        String digest = Sha256Digests.bytes(original);
        String ref = files.acceptPython(7L, "logic.py", new PythonUploadStore.Verified(source, digest, original.length));
        model.setModelFileSize((long) original.length);
        model.setModelDigest(digest);
        model.setModelContent(ref);
        var closure = new RuleDependencyClosureService();
        org.springframework.test.util.ReflectionTestUtils.setField(closure, "modelFiles", files);
        var dep = closure.resolveModelSnapshot(model).getDependencies().get(0);
        assertEquals(PythonArtifactModels.ARCHIVE_REFERENCE, dep.getEmbeddingMode());
        assertArrayEquals(digest.getBytes(java.nio.charset.StandardCharsets.US_ASCII), dep.getContent());
        var pack = new DecisionArtifactPackage();
        var attrs = new java.util.LinkedHashMap<>(dep.getMetadata());
        attrs.put("resourceType", "MODEL");
        attrs.put("embeddingMode", dep.getEmbeddingMode());
        dep.addTo(pack, attrs);
        files.screenEmbeddedModels(pack);
        var other = new DecisionArtifactPackage();
        other.addComponent("models/1/2.py", "application/octet-stream", new byte[64], attrs);
        assertThrows(IllegalArgumentException.class, () -> files.screenEmbeddedModels(other));
        model.setProjectId(8L);
        assertThrows(IllegalArgumentException.class, () -> closure.resolveModelSnapshot(model));
        model.setProjectId(7L);
        Path stored = root.resolve(ref.substring("ts-file-v1:".length()));
        Files.writeString(stored, "changed");
        assertThrows(IllegalArgumentException.class, () -> closure.resolveModelSnapshot(model));
        Files.delete(stored);
        assertThrows(IllegalStateException.class, () -> closure.resolveModelSnapshot(model));
    }

    @Test public void verifiedSnapshotReusesOnlyExactStoredBytes() {
        var files = store(temp.getRoot().toPath(), "CLEAN");
        byte[] original = "<PMML version='4.4'/>".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String reference = files.accept(7L, "sample.pmml", original);
        String digest = com.hengshucredit.rule.server.artifact.Sha256Digests.bytes(original);
        assertEquals(reference, files.fromVerifiedSnapshot(7L, "sample.pmml", original.length, digest,
                () -> { throw new AssertionError("不应展开第二份已验证的原件"); }));
        assertThrows(IllegalArgumentException.class, () -> files.fromVerifiedSnapshot(7L, "sample.pmml",
                original.length + 1, digest, () -> original));
    }

    @Rule public TemporaryFolder temp = new TemporaryFolder();
    static ModelFileStore store(Path root, String status) {
        UploadSecurity scanner = new UploadSecurity(new UploadScanProperties()) {
            @Override public Result scan(byte[] content) { return new Result(status, status); }
        };
        return new ModelFileStore(root.toString(), 1024 * 1024, 0, scanner);
    }

    @Test public void readinessChecksTheScannerAndCannotApproveTheFollowingModel() throws Exception {
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var scanner = new UploadSecurity(new UploadScanProperties()) {
            @Override public Result scan(byte[] content) {
                return calls.incrementAndGet() == 1 ? new Result("CLEAN", "OK") : new Result("QUARANTINED", "检测到威胁");
            }
        };
        try {
            var files = new ModelFileStore(temp.newFolder().toString(), 1024, 0, scanner);
            assertNull(files.importScanIssue());
            assertTrue(assertThrows(IllegalArgumentException.class,
                    () -> files.accept(1L, "test.pmml", new byte[]{1,2})).getMessage().contains("QUARANTINED"));
            assertEquals(2, calls.get());
        } finally { scanner.close(); }
    }

    @Test public void localFileCacheEvictsByBytesAndDiscardsCorruptHits() {
        try (var files = new VerifiedFileCache()) {
            byte[] bytes = {1, 2, 3};
            String sha = com.hengshucredit.rule.server.artifact.Sha256Digests.bytes(bytes);
            files.put("one", bytes, 3);
            assertArrayEquals(bytes, files.read("one", sha));
            files.put("two", bytes, 3);
            assertNull(files.read("one", sha));
            assertNull(files.read("two", "wrong"));
            assertNull(files.read("two", sha));
        }
    }

    @Test public void originalSurvivesConcurrentUploadsAndPinsHistoricalBytes() throws Exception {
        Path root = temp.getRoot().toPath();
        var store = store(root, "CLEAN");
        byte[] a = "<PMML version='4.4'/>".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] b = "<PMML version='4.3'/>".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        var pool = Executors.newFixedThreadPool(2);
        String first;
        try {
            Callable<String> upload = () -> store.accept(7L, "评分卡.pmml", a);
            var done = pool.invokeAll(List.of(upload, upload));
            first = done.get(0).get();
            assertEquals(first, done.get(1).get());
        } finally { pool.shutdownNow(); }
        String second = store.accept(7L, "评分卡.pmml", b);
        assertNotEquals(first, second);
        assertArrayEquals(a, store.model(7L, "评分卡.pmml", first, null));
        assertArrayEquals(b, store.model(7L, "评分卡.pmml", second, null));
        assertArrayEquals(a, store.model(7L, "评分卡.pmml", Base64.getEncoder().encodeToString(a), null));
        var offline = store(root, "PENDING");
        assertThrows(IllegalArgumentException.class, () -> offline.accept(7L, "评分卡.pmml", a));
        assertEquals(first, offline.fromSnapshot(7L, "评分卡.pmml", a));
        assertThrows(IllegalArgumentException.class, () -> store.model(8L, "评分卡.pmml", first, null));
        Path file;
        try (var paths = Files.walk(root)) {
            file = paths.filter(Files::isRegularFile).filter(p -> first.endsWith(p.getFileName().toString())).findFirst().orElseThrow();
        }
        Files.write(file, b);
        assertThrows(IllegalArgumentException.class, () -> store.model(7L, "评分卡.pmml", first, null));
    }

    @Test public void rejectedPendingAndUnsafeXmlNeverBecomeAvailableFiles() throws Exception {
        Path root = temp.getRoot().toPath();
        for (String state : List.of("PENDING", "QUARANTINED")) {
            var store = store(root, state);
            var rejected = assertThrows(IllegalArgumentException.class, () -> store.accept(1L, "model.onnx", new byte[]{1}));
            assertTrue(rejected.getMessage().contains(state));
        }
        var clean = store(root, "CLEAN");
        assertThrows(IllegalArgumentException.class, () -> clean.accept(1L, "../bad.onnx", new byte[]{1}));
        assertThrows(IllegalArgumentException.class, () -> clean.accept(1L, "renamed.onnx", "not a model".getBytes()));
        // ModelProto -> GraphProto -> TensorProto with EXTERNAL storage and no payload.
        byte[] external = {8, 8, 58, 4, 42, 2, 112, 1};
        assertThrows(IllegalArgumentException.class, () -> clean.accept(1L, "external.onnx", external));
        assertThrows(IllegalArgumentException.class, () -> clean.accept(1L, "m.pmml", "<!DOCTYPE PMML><PMML/>".getBytes()));
        try (var paths = Files.walk(root)) { assertEquals(0L, paths.filter(Files::isRegularFile).count()); }
    }
}
