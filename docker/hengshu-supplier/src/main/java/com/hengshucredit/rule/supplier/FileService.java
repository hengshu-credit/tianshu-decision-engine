package com.hengshucredit.rule.supplier;

import static org.apache.sshd.sftp.common.SftpConstants.*;

import org.apache.sshd.client.SshClient;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.common.config.keys.KeyUtils;
import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory;
import org.apache.sshd.common.keyprovider.FileKeyPairProvider;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.auth.password.UserAuthPasswordFactory;
import org.apache.sshd.server.forward.RejectAllForwardingFilter;
import org.apache.sshd.server.session.ServerSession;
import org.apache.sshd.sftp.client.SftpClient;
import org.apache.sshd.sftp.client.SftpClientFactory;
import org.apache.sshd.sftp.server.*;

import java.io.IOException;
import java.nio.channels.Channel;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.FileAttribute;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.time.Duration;
import java.util.*;

public final class FileService {
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(3);
    private static final Set<Integer> READ_OPS =
            Set.of(
                    SSH_FXP_INIT,
                    SSH_FXP_OPEN,
                    SSH_FXP_CLOSE,
                    SSH_FXP_READ,
                    SSH_FXP_STAT,
                    SSH_FXP_LSTAT,
                    SSH_FXP_FSTAT,
                    SSH_FXP_OPENDIR,
                    SSH_FXP_READDIR,
                    SSH_FXP_REALPATH);
    private static final Set<Integer> UPLOAD_OPS =
            Set.of(SSH_FXP_WRITE, SSH_FXP_MKDIR, SSH_FXP_RENAME, SSH_FXP_REMOVE);
    private final SupplierContext ctx;
    private final Path deliveries;
    private final Path reports;
    private final FileKeyPairProvider keys;
    private final PublicKey hostKey;
    private final Map<String, Login> logins = new HashMap<>();
    private int port;

    private record Login(String tenant, String secret, Path home, boolean upload) {}

    FileService(
            SupplierContext ctx, Path deliveries, Path reports, FileKeyPairProvider keys, int port)
            throws Exception {
        this.ctx = ctx;
        this.deliveries = deliveries;
        this.reports = reports;
        this.keys = keys;
        this.port = port;
        this.hostKey = keys.loadKeys(null).iterator().next().getPublic();
        for (String tenant : ctx.tenantIds()) {
            logins.put(
                    tenant + "_upload",
                    new Login(tenant, "sftp_upload", deliveries.resolve(tenant), true));
            logins.put(
                    tenant + "_reader",
                    new Login(tenant, "sftp_reader", deliveries.resolve(tenant), false));
            logins.put(
                    tenant + "_reports",
                    new Login(tenant, "sftp_reports", reports.resolve(tenant), false));
        }
    }

    int port() {
        return port;
    }

    PublicKey hostKey() {
        return hostKey;
    }

    void provision() throws IOException {
        for (String tenant : ctx.tenantIds()) {
            Files.createDirectories(deliveries.resolve(tenant).resolve("inbox"));
            Files.createDirectories(reports.resolve(tenant).resolve("reports"));
        }
    }

    SshServer start() throws IOException {
        SshServer ssh = SshServer.setUpDefaultServer();
        ssh.setPort(port);
        ssh.setKeyPairProvider(keys);
        ssh.setUserAuthFactories(List.of(UserAuthPasswordFactory.INSTANCE));
        ssh.setPasswordAuthenticator(
                (username, password, session) -> {
                    Login login = logins.get(username);
                    return login != null
                            && password != null
                            && MessageDigest.isEqual(
                                    ctx.secret(login.tenant, login.secret)
                                            .getBytes(StandardCharsets.UTF_8),
                                    password.getBytes(StandardCharsets.UTF_8));
                });
        ssh.setForwardingFilter(RejectAllForwardingFilter.INSTANCE);
        var homes = new VirtualFileSystemFactory();
        logins.forEach((username, login) -> homes.setUserHomeDir(username, login.home));
        ssh.setFileSystemFactory(homes);
        var sftp = new SftpSubsystemFactory.Builder().build();
        sftp.setFileSystemAccessor(new UploadAccess());
        sftp.addSftpEventListener(
                new SftpEventListener() {
                    @Override
                    public void received(ServerSession session, int type, int id)
                            throws IOException {
                        if (READ_OPS.contains(type) || type == SSH_FXP_EXTENDED) return;
                        if (!logins.get(session.getUsername()).upload || !UPLOAD_OPS.contains(type))
                            throw denied();
                    }

                    @Override
                    public void receivedExtension(ServerSession session, String extension, int id)
                            throws IOException {
                        if ("limits@openssh.com".equals(extension)) return;
                        if (!logins.get(session.getUsername()).upload
                                || !Set.of("fsync@openssh.com", "posix-rename@openssh.com")
                                        .contains(extension)) {
                            throw denied();
                        }
                    }

                    @Override
                    public void writing(
                            ServerSession session,
                            String id,
                            FileHandle handle,
                            long offset,
                            byte[] bytes,
                            int start,
                            int length)
                            throws IOException {
                        long position =
                                handle.isOpenAppend() ? handle.getFileChannel().size() : offset;
                        if (position < 0 || position > (16L << 20) - length)
                            throw new IOException("File too large");
                    }
                });
        ssh.setSubsystemFactories(List.of(sftp));
        ssh.start();
        port = ssh.getPort();
        return ssh;
    }

    private static AccessDeniedException denied() {
        return new AccessDeniedException("SFTP operation denied");
    }

    private static String staged(Path path) throws IOException {
        String name = path.toAbsolutePath().normalize().toString().replace('\\', '/');
        if (!name.startsWith("/inbox/") || !name.endsWith(".part")) throw denied();
        return name;
    }

    // Publication is a close followed by a rename. Final names cannot be opened for writing.
    private final class UploadAccess implements SftpFileSystemAccessor {
        private final Set<String> writers = new HashSet<>();

        private boolean writes(Set<? extends OpenOption> options) {
            return options.stream()
                    .anyMatch(o -> o != StandardOpenOption.READ && o != LinkOption.NOFOLLOW_LINKS);
        }

        private String stagingKey(SftpSubsystemProxy sub, Path path) throws IOException {
            var login = logins.get(sub.getSession().getUsername());
            if (!login.upload) throw denied();
            return login.tenant + ":" + staged(path);
        }

        @Override
        public synchronized SeekableByteChannel openFile(
                SftpSubsystemProxy sub,
                FileHandle handle,
                Path path,
                String id,
                Set<? extends OpenOption> options,
                FileAttribute<?>... attrs)
                throws IOException {
            if (!writes(options))
                return SftpFileSystemAccessor.super.openFile(sub, handle, path, id, options, attrs);
            String key = stagingKey(sub, path);
            if (writers.contains(key)) throw denied();
            var channel =
                    SftpFileSystemAccessor.super.openFile(sub, handle, path, id, options, attrs);
            writers.add(key);
            return channel;
        }

        @Override
        public synchronized void closeFile(
                SftpSubsystemProxy sub,
                FileHandle handle,
                Path path,
                String id,
                Channel channel,
                Set<? extends OpenOption> options)
                throws IOException {
            try {
                SftpFileSystemAccessor.super.closeFile(sub, handle, path, id, channel, options);
            } finally {
                if (writes(options) && channel != null) writers.remove(stagingKey(sub, path));
            }
        }

        @Override
        public synchronized void renameFile(
                SftpSubsystemProxy sub, Path source, Path target, Collection<CopyOption> options)
                throws IOException {
            String key = stagingKey(sub, source);
            String remote = target.toAbsolutePath().normalize().toString().replace('\\', '/');
            if (writers.contains(key)
                    || !Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)
                    || !remote.startsWith("/inbox/")) {
                throw denied();
            }
            Path home =
                    logins.get(sub.getSession().getUsername()).home.resolve("inbox").toRealPath();
            Path destination = home.resolve(relative(remote.substring("/inbox/".length())));
            if (!destination.getParent().toRealPath().startsWith(home)) throw denied();
            // Publish a private inode. Even a crash between publication and removing the
            // uploader's .part leaves no writable alias to the published document.
            Path snapshot = Files.createTempFile(deliveries, ".publish-", ".tmp");
            try {
                Files.copy(source, snapshot, StandardCopyOption.REPLACE_EXISTING);
                Files.createLink(destination, snapshot);
                Files.delete(source);
            } finally {
                Files.deleteIfExists(snapshot);
            }
        }

        @Override
        public synchronized void removeFile(SftpSubsystemProxy sub, Path path, boolean directory)
                throws IOException {
            if (directory || writers.contains(stagingKey(sub, path))) throw denied();
            SftpFileSystemAccessor.super.removeFile(sub, path, false);
        }

        @Override
        public void createDirectory(SftpSubsystemProxy sub, Path path) throws IOException {
            if (!logins.get(sub.getSession().getUsername()).upload
                    || !path.toAbsolutePath().normalize().toString().startsWith("/inbox/"))
                throw denied();
            SftpFileSystemAccessor.super.createDirectory(sub, path);
        }
    }

    static String relative(String path) {
        if (path == null
                || path.length() > 512
                || path.toLowerCase(Locale.ROOT).endsWith(".part")) {
            throw new IllegalArgumentException("Invalid document path");
        }
        for (String segment : path.split("/", -1)) {
            if (!segment.matches("[\\p{L}\\p{N}_-][\\p{L}\\p{N}_.-]{0,120}"))
                throw new IllegalArgumentException("Invalid document path");
        }
        return path;
    }

    private interface ReadAction<T> {
        T apply(SftpClient sftp) throws IOException;
    }

    private <T> T withReader(String tenant, ReadAction<T> action) throws Exception {
        String password = ctx.secret(tenant, "sftp_reader");
        try (var client = SshClient.setUpDefaultClient()) {
            client.setServerKeyVerifier((session, peer, key) -> KeyUtils.compareKeys(hostKey, key));
            client.start();
            try (ClientSession session =
                    client.connect(tenant + "_reader", "127.0.0.1", port)
                            .verify(CONNECT_TIMEOUT)
                            .getSession()) {
                session.addPasswordIdentity(password);
                session.auth().verify(CONNECT_TIMEOUT);
                try (var sftp = SftpClientFactory.instance().createSftpClient(session)) {
                    return action.apply(sftp);
                } finally {
                    session.close(false).await(CONNECT_TIMEOUT);
                }
            }
        }
    }

    boolean healthy(String tenant) throws Exception {
        return withReader(tenant, sftp -> sftp.stat("/inbox").isDirectory());
    }

    public byte[] readInbox(String tenant, String relativePath, int limit) throws Exception {
        String path = "/inbox/" + relative(relativePath);
        return withReader(
                tenant,
                sftp -> {
                    var attrs = sftp.lstat(path);
                    if (!attrs.isRegularFile() || attrs.getSize() <= 0 || attrs.getSize() > limit)
                        throw new IOException("Invalid document size");
                    byte[] data = new byte[Math.toIntExact(attrs.getSize())];
                    try (var in = sftp.read(path)) {
                        if (in.readNBytes(data, 0, data.length) != data.length || in.read() != -1)
                            throw new IOException("Document changed");
                    }
                    return data;
                });
    }

    public void writeReport(String tenant, String filename, byte[] data) throws IOException {
        if (!ctx.tenantIds().contains(tenant) || relative(filename).contains("/"))
            throw new IllegalArgumentException("Invalid report");
        Path directory = reports.resolve(tenant).resolve("reports");
        Path target = directory.resolve(filename);
        Path stage = Files.createTempFile(reports, ".report-", ".tmp");
        try {
            Files.write(stage, data);
            // Atomic create-if-absent across workers, including retries after a process restart.
            try {
                Files.createLink(target, stage);
            } catch (FileAlreadyExistsException existing) {
                if (Files.mismatch(target, stage) != -1)
                    throw new IOException("Report already exists with different contents");
            }
        } finally {
            Files.deleteIfExists(stage);
        }
    }
}
