package com.hengshucredit.rule.supplier;

import static org.junit.Assert.*;

import org.apache.sshd.client.SshClient;
import org.apache.sshd.common.config.keys.KeyUtils;
import org.apache.sshd.sftp.client.SftpClient;
import org.apache.sshd.sftp.client.SftpClientFactory;
import org.apache.sshd.sftp.client.extensions.openssh.OpenSSHPosixRenameExtension;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

public class FileServiceTest {
    @Rule public TemporaryFolder root = new TemporaryFolder();

    private interface SessionAction {
        void run(SftpClient sftp) throws Exception;
    }

    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    private static void session(
            SupplierContext ctx, String user, String password, SessionAction action)
            throws Exception {
        try (var client = SshClient.setUpDefaultClient()) {
            client.setServerKeyVerifier(
                    (s, peer, key) -> KeyUtils.compareKeys(ctx.files().hostKey(), key));
            client.start();
            try (var ssh =
                    client.connect(user, "127.0.0.1", ctx.files().port())
                            .verify(TIMEOUT)
                            .getSession()) {
                ssh.addPasswordIdentity(password);
                ssh.auth().verify(TIMEOUT);
                try (var sftp = SftpClientFactory.instance().createSftpClient(ssh)) {
                    action.run(sftp);
                }
            }
        }
    }

    private static boolean publishContender(
            SupplierContext ctx, int candidate, CountDownLatch staged) throws Exception {
        boolean[] published = {false};
        session(
                ctx,
                "demo_upload",
                ctx.secret("sftp_upload"),
                sftp -> {
                    String source = "/inbox/contender-" + candidate + ".part";
                    try (var out = sftp.write(source)) {
                        out.write(candidate);
                    }
                    staged.countDown();
                    assertTrue(staged.await(5, TimeUnit.SECONDS));
                    try {
                        sftp.getExtension(OpenSSHPosixRenameExtension.class)
                                .posixRename(source, "/inbox/race.pdf");
                        published[0] = true;
                    } catch (IOException firstWriterWon) {
                        assertArrayEquals(
                                new byte[] {(byte) (3 - candidate)},
                                ctx.files().readInbox("demo", "race.pdf", 2));
                    }
                });
        return published[0];
    }

    @Test
    public void publishedDocumentsAndReadOnlyReportsAreIsolatedByInstitutionAcrossRestart()
            throws Exception {
        Path state = root.newFolder("state").toPath();
        Path deliveries = root.newFolder("delivery").toPath();
        Path reports = root.newFolder("reports").toPath();
        Files.writeString(state.resolve("db_state"), "test-internal");
        Files.writeString(state.resolve("db_ro"), "test-ro");
        var ctx = new SupplierContext(state, deliveries, reports, 0, "demo,other", true);
        ctx.files().provision();
        byte[] pdf = "%PDF-synthetic".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        try (var server = ctx.files().start()) {
            assertTrue(server.isStarted());
            session(
                    ctx,
                    "demo_upload",
                    ctx.secret("sftp_upload"),
                    sftp -> {
                        sftp.mkdir("/inbox/samples");
                        try (var writer = sftp.write("/inbox/samples/a.pdf.part")) {
                            writer.write(pdf);
                            writer.flush();
                            assertThrows(
                                    IOException.class,
                                    () ->
                                            sftp.rename(
                                                    "/inbox/samples/a.pdf.part",
                                                    "/inbox/samples/a.pdf"));
                        }
                        sftp.rename("/inbox/samples/a.pdf.part", "/inbox/samples/a.pdf");
                        assertThrows(
                                IOException.class,
                                () -> sftp.write("/inbox/samples/a.pdf").close());
                        try (var out = sftp.write("/inbox/samples/b.pdf.part")) {
                            out.write(0);
                        }
                        assertThrows(
                                IOException.class,
                                () ->
                                        sftp.rename(
                                                "/inbox/samples/b.pdf.part",
                                                "/inbox/samples/a.pdf",
                                                SftpClient.CopyMode.Overwrite));
                        var posix = sftp.getExtension(OpenSSHPosixRenameExtension.class);
                        assertTrue(posix.isSupported());
                        assertThrows(
                                IOException.class,
                                () ->
                                        posix.posixRename(
                                                "/inbox/samples/b.pdf.part",
                                                "/inbox/samples/a.pdf"));
                    });
            assertArrayEquals(pdf, ctx.files().readInbox("demo", "samples/a.pdf", 1024));
            assertThrows(
                    IOException.class, () -> ctx.files().readInbox("other", "samples/a.pdf", 1024));
            assertThrows(
                    IOException.class, () -> ctx.files().readInbox("demo", "samples/a.pdf", 2));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> ctx.files().readInbox("other", "../demo/inbox/samples/a.pdf", 1024));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> ctx.files().readInbox("demo", "samples/a.pdf.part", 1024));
            ctx.files().writeReport("demo", "serial.json", pdf);
            ctx.files().writeReport("demo", "serial.json", pdf);
            assertThrows(
                    IOException.class,
                    () -> ctx.files().writeReport("demo", "serial.json", new byte[] {1}));
            session(
                    ctx,
                    "demo_reports",
                    ctx.secret("sftp_reports"),
                    sftp -> {
                        try (var in = sftp.read("/reports/serial.json")) {
                            assertArrayEquals(pdf, in.readAllBytes());
                        }
                        assertThrows(
                                IOException.class,
                                () -> sftp.write("/reports/serial.json").close());
                        assertThrows(IOException.class, () -> sftp.stat("/inbox/samples/a.pdf"));
                        assertThrows(IOException.class, () -> sftp.remove("/reports/serial.json"));
                    });
            session(
                    ctx,
                    "other_reports",
                    ctx.secret("other", "sftp_reports"),
                    sftp ->
                            assertThrows(
                                    IOException.class, () -> sftp.stat("/reports/serial.json")));
            var racers = Executors.newFixedThreadPool(2);
            try {
                var staged = new CountDownLatch(2);
                var first = racers.submit(() -> publishContender(ctx, 1, staged));
                var second = racers.submit(() -> publishContender(ctx, 2, staged));
                boolean firstWon = first.get(10, TimeUnit.SECONDS);
                assertNotEquals(firstWon, second.get(10, TimeUnit.SECONDS));
                assertArrayEquals(
                        new byte[] {(byte) (firstWon ? 1 : 2)},
                        ctx.files().readInbox("demo", "race.pdf", 2));
            } finally {
                racers.shutdownNow();
            }
        }
        var restarted = new SupplierContext(state, deliveries, reports, 0, "demo,other", true);
        assertEquals(ctx.files().hostKey(), restarted.files().hostKey());
        assertEquals(ctx.secret("pboc"), restarted.secret("pboc"));
        assertNotEquals(ctx.secret("pboc"), ctx.secret("other", "pboc"));
        Map<String, Object> bindings = restarted.bindings("demo");
        assertTrue(bindings.containsKey("sftp_known_hosts"));
        assertFalse(bindings.containsKey("receipt"));
        assertFalse(bindings.containsKey("fraud_encrypt_private"));
    }
}
