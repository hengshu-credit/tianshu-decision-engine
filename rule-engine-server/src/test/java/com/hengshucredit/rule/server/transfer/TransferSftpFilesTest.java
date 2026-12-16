package com.hengshucredit.rule.server.transfer;

import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.artifact.Sha256Digests;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import com.hengshucredit.rule.server.security.ConsoleAccessDeniedException;
import com.hengshucredit.rule.server.sftp.EngineSftpFixture;
import com.hengshucredit.rule.server.upload.UploadSecurity;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipFile;

import static org.junit.Assert.*;

public class TransferSftpFilesTest {
    @Rule public TemporaryFolder folder = new TemporaryFolder();

    private static TransferBundle.Resource source(String key, String path) {
        var config = Map.of("engineSftp", true, "remotePath", path, "outputFormat", "TEXT");
        return new TransferBundle.Resource(key, Map.of("varSource", "SFTP", "projectId", 12,
                "sourceConfig", CanonicalJson.write(config)), List.of(), List.of());
    }

    private static TransferBundle bundle(TransferBundle.Resource... rows) {
        return new TransferBundle(List.of(rows[0].key()), List.of(rows), List.of());
    }

    @Test public void snapshotsDeduplicateAndDeltaNeedsTheAuthorizedTargetsExactBytes() throws Exception {
        var scope = new ConsoleProjectAccess() {
            @Override public Scope current() {
                return new Scope(7L, Set.of(12L, 13L), Set.of("builtin-sftp:download", "builtin-sftp:upload"));
            }
        };
        var scans = new AtomicInteger();
        var scan = new UploadSecurity(null) {
            @Override public boolean configured() { return true; }
            @Override public Result scan(byte[] bytes) {
                return new Result(scans.incrementAndGet() == 1 ? "PENDING" : "CLEAN", "");
            }
        };
        try (var server = new EngineSftpFixture(folder.getRoot().toPath())) {
            var transfer = new TransferSftpFiles(server.files(scope), server.nodeB, null, scope, null, scan);
            byte[] bytes = "sample".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            String digest = Sha256Digests.bytes(bytes);
            for (var name : List.of("a.txt", "b.txt"))
                server.nodeA.publish("/projects/12/u7/" + name, digest, new ByteArrayInputStream(bytes), bytes.length);
            var source = bundle(source("VARIABLE:1", "u7/a.txt"), source("VARIABLE:2", "u7/b.txt"),
                    source("VARIABLE:3", "u7/${path}"), source("VARIABLE:4", "@inbox/report.csv"));
            var full = transfer.capture(source, Set.of(), TransferProgress.NONE);
            assertEquals(2, full.descriptors().size());
            assertEquals(2, full.bundle().warnings().size());
            assertEquals(Set.of(digest), full.bodies().keySet());
            var codec = new TransferBundleCodec();
            var archive = folder.newFile("full.zip").toPath();
            codec.encodeTo(full, Map.of(), Files.newOutputStream(archive));
            try (var zip = new ZipFile(archive.toFile())) {
                assertEquals(1, zip.stream().filter(e -> e.getName().startsWith("sftp-files/")).count());
            }
            var decoded = codec.decodeDeferred(archive);
            assertEquals(2, decoded.sftpFiles().size());
            var selected = transfer.bind(decoded.bundle().resources(), decoded.sftpFiles());
            String relative = "u7/transfer/" + digest + ".bin";
            assertEquals(relative, TransferSftpFiles.sourceConfig(selected.get(0).configuration()).get("remotePath"));
            var delta = transfer.capture(source, Set.of(digest), TransferProgress.NONE);
            assertTrue(delta.bodies().isEmpty());
            var out = new ByteArrayOutputStream();
            codec.encodeTo(delta, Map.of(), out);
            var link = codec.decodeDeferred(out.toByteArray()).sftpFiles().get("VARIABLE:1");
            assertNull(link.content());
            assertThrows(IllegalArgumentException.class, () -> transfer.check(13L, link.file()));
            assertThrows(IllegalArgumentException.class, () -> transfer.restore(13L, link, new HashSet<>()));
            var restored = new HashSet<String>();
            assertThrows(IllegalArgumentException.class, () -> transfer.restore(13L, decoded.sftpFiles().get("VARIABLE:1"), restored));
            assertFalse(server.nodeB.contains("/projects/13/" + relative));
            decoded.sftpFiles().values().forEach(file -> transfer.restore(13L, file, restored));
            assertEquals(1, restored.size());
            assertArrayEquals(bytes, server.files(scope).readProject(13L, relative));
            assertTrue(transfer.check(13L, link.file()).contains("复用"));
            transfer.restore(13L, link, new HashSet<>());
            assertEquals(2, scans.get());
            assertThrows(ConsoleAccessDeniedException.class, () -> transfer.check(14L, link.file()));
            assertThrows(ConsoleAccessDeniedException.class, () ->
                    transfer.capture(bundle(source("VARIABLE:1", "u8/a.txt")), Set.of(), TransferProgress.NONE));
            byte[] other = "broken".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            server.nodeB.publish("/projects/12/" + relative, Sha256Digests.bytes(other), new ByteArrayInputStream(other), other.length);
            assertThrows(IllegalArgumentException.class, () -> transfer.restore(12L, link, new HashSet<>()));
            assertArrayEquals(other, server.files(scope).readProject(12L, relative));
        } finally { scan.close(); }
    }

    @Test public void unsafeSourcesCredentialsAndUnboundAttachmentsCannotBeTransferred() {
        var transfer = new TransferSftpFiles(null, null, null, null, null, null);
        for (String path : List.of("u7/../data", "u7/.env", "u7/id_rsa", "u7/key.pem"))
            assertThrows(IllegalArgumentException.class, () ->
                    transfer.capture(bundle(source("VARIABLE:1", path)), Set.of(), TransferProgress.NONE));
        var service = new TransferBundle.Resource("SFTP:1", Map.of("username", "test","host","target",
                "password","secret","privateKey","key","knownHosts","pin","passphrase","phrase"), List.of(), List.of());
        var codec = new TransferBundleCodec();
        var bundle = bundle(service);
        assertEquals(Map.of("username","test","host","target"), codec.decode(codec.encode(bundle)).bundle().resources().get(0).configuration());
        var rogue = new TransferSftpFiles.Packed(bundle, Map.of("SFTP:1", new TransferSftpFiles.Descriptor("f".repeat(64),1,true)),
                Map.of("f".repeat(64), new byte[]{1}), Set.of(), Set.of());
        assertThrows(IllegalArgumentException.class, () -> {
            var out = new ByteArrayOutputStream();
            codec.encodeTo(rogue, Map.of(), out);
            codec.decode(out.toByteArray());
        });
    }
}
