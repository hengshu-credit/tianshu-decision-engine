package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.model.entity.DecisionArtifact;
import com.hengshucredit.rule.model.entity.RuleModel;
import com.hengshucredit.rule.server.artifact.ArtifactRuntimeSnapshotService;
import com.hengshucredit.rule.server.artifact.DecisionArtifactPackage;
import com.hengshucredit.rule.server.artifact.DecisionArtifactPackageCodec;
import com.hengshucredit.rule.server.artifact.Sha256Digests;
import com.hengshucredit.rule.server.sftp.SftpObjectStore;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Base64;
import java.util.Map;

import static org.junit.Assert.*;
import static org.springframework.test.util.ReflectionTestUtils.setField;

public class OfflineModelStoreTest {
    @Rule public final TemporaryFolder temp = new TemporaryFolder();
    private static final byte[] MODEL = "<PMML version='4.4'/>".getBytes(StandardCharsets.UTF_8);

    private ModelFileStore files(boolean shared) {
        // 故意不给共享仓任何客户端，也不装配扫描器。任何 SFTP 或入库尝试都会立即失败。
        return new ModelFileStore(temp.getRoot().toString(), 1 << 20, 1024, null,
                shared ? new SftpObjectStore(null, null) : null);
    }

    @Test public void coldPackageCanReadLocalBytesButCannotFetchRestoreOrInstallAnything() throws Exception {
        String digest = Sha256Digests.bytes(MODEL);
        var local = files(false);
        var remote = files(true);
        String ref = local.savePackage(MODEL);
        ModelFileStore.localOnly(() -> {
            assertTrue(ModelFileStore.isLocalOnly());
            assertArrayEquals(MODEL, ModelFileStore.localOnly(() -> remote.packageBytes(ref, digest)));
            assertTrue(ModelFileStore.isLocalOnly());
            assertThrows(IllegalStateException.class, () -> remote.savePackage(new byte[]{2}));
            assertThrows(IllegalStateException.class, () -> local.accept(1L, "f.pmml", MODEL));
            assertThrows(IllegalStateException.class, () -> remote.ensureShared(ref, digest));
            assertArrayEquals(MODEL, remote.model(1L, "f.pmml", Base64.getEncoder().encodeToString(MODEL), digest));
            assertThrows(IllegalArgumentException.class, () -> remote.model(1L, "f.pmml", "<!DOCTYPE PMML><PMML/>", null));
            return null;
        });
        assertFalse(ModelFileStore.isLocalOnly());
        Files.delete(temp.getRoot().toPath().resolve(ref.substring("ts-file-v1:".length())));
        var failure = assertThrows(ModelFileStore.LocalArtifactUnavailable.class,
                () -> ModelFileStore.localOnly(() -> remote.packageBytes(ref, digest)));
        assertTrue(failure.getMessage().contains("本地"));
        assertFalse(ModelFileStore.isLocalOnly());
        assertFalse(Files.exists(temp.getRoot().toPath().resolve("models")));
    }

    @Test public void childAndRootReadVerifiedEmbeddedModelsWithoutPublishingToTheSharedStore() throws Exception {
        var pack = new DecisionArtifactPackage();
        pack.addComponent("models/42.pmml", "application/octet-stream", MODEL,
                Map.of("resourceType", "MODEL", "model", Map.of("id", 42, "modelCode", "risk",
                        "modelFileName", "r.pmml", "modelFormat", "PMML", "modelDigest", Sha256Digests.bytes(MODEL))));
        var codec = new DecisionArtifactPackageCodec();
        var bytes = codec.encode(pack);
        var artifact = new DecisionArtifact();
        artifact.setId(3L);
        artifact.setArtifactDigest(codec.decode(bytes).getArtifactDigest());
        artifact.setPackageDigest(Sha256Digests.bytes(bytes));
        artifact.setPackageContent(files(false).savePackage(bytes).getBytes(StandardCharsets.UTF_8));
        var remote = files(true);
        var snapshots = new ArtifactRuntimeSnapshotService() {
            @Override protected DecisionArtifact loadArtifact(Long id) { return artifact; }
        };
        setField(snapshots, "modelFiles", remote);
        ModelFileStore.localOnly(() -> {
            var root = snapshots.loadFromArtifact(artifact, 4L, 1L);
            var child = snapshots.load(3L, 4L, 1L);
            String content = child.getModels().get(0).getModelContent();
            assertEquals(root.getModels().get(0).getModelContent(), content);
            assertArrayEquals(MODEL, remote.model(1L, "r.pmml", content, Sha256Digests.bytes(MODEL)));
            assertThrows(IllegalArgumentException.class, () -> remote.model(2L, "r.pmml", content, null));
            assertThrows(IllegalArgumentException.class, () -> remote.model(1L, "r.pmml", content, "wrong"));
            return null;
        });
        assertFalse(Files.exists(temp.getRoot().toPath().resolve("models")));

        // 已核验目录仍在，但本地制品与模型都不在时，仍须允许读取字段和复用已有输出。
        setField(snapshots, "modelFiles", files(false));
        snapshots.loadVerifiedMetadata(3L, 4L, 1L);
        String ref = new String(artifact.getPackageContent(), StandardCharsets.UTF_8);
        Files.delete(temp.getRoot().toPath().resolve(ref.substring("ts-file-v1:".length())));
        setField(snapshots, "modelFiles", remote);
        ModelFileStore.localOnly(() -> {
            var model = snapshots.loadFromArtifact(artifact, 4L, 1L).getModels().get(0);
            assertEquals("risk", model.getModelCode());
            assertThrows(ModelFileStore.LocalArtifactUnavailable.class,
                    () -> remote.model(1L, "r.pmml", model.getModelContent(), model.getModelDigest()));
            return null;
        });
    }

    @Test public void missingModelIsNotTouchedBeforeActualInferenceAndNeverFallsBackToSftp() {
        var remote = files(true);
        var executor = new OfflineModelExecutor();
        setField(executor, "modelFiles", remote);
        var model = new RuleModel();
        model.setProjectId(1L);
        model.setModelFileName("r.pmml");
        model.setModelFormat("PMML");
        model.setModelDigest(Sha256Digests.bytes(MODEL));
        try {
            var reads = new java.util.concurrent.atomic.AtomicInteger();
            ModelFileStore.localOnly(() -> {
                model.setModelContent(remote.fromVerifiedSnapshot(1L, "r.pmml", MODEL.length, model.getModelDigest(),
                        () -> { reads.incrementAndGet(); return MODEL; }));
                assertEquals(0, reads.get());
                return null;
            });
            assertThrows(ModelFileStore.LocalArtifactUnavailable.class, () -> executor.predict(model, Map.of()));
            assertEquals(0, reads.get());
        } finally {
            executor.close();
        }
    }
}
