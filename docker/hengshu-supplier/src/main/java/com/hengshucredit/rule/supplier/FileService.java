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

/**
 * 模拟供应商的 SFTP 文件服务。按机构隔离材料收件和报告目录，上传文件完成暂存后才允许发布。
 */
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

    /**
     * SFTP 用户的机构、凭据用途和目录授权，由服务启动时的登录表选取。
     *
     * @param tenant 所属机构标识
     * @param secret 在机构配置中查找口令的键
     * @param home 此账号的虚拟根目录
     * @param upload 是否允许上传和发布材料
     */
    private record Login(String tenant, String secret, Path home, boolean upload) {}

    /**
     * 为每个机构配置上传、内部读取及报告下载的独立 SFTP 身份与根目录。
     *
     * @param ctx 供应商服务运行上下文
     * @param deliveries 各机构申请材料根目录
     * @param reports 各机构报告根目录
     * @param keys 当前部署的主机密钥提供器
     * @param port 计划监听的 SFTP 端口
     * @throws Exception 加载主机密钥失败
     */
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

    /**
     * 查询 SFTP 监听端口，服务启动后使用实际绑定值。
     *
     * @return 当前监听端口号
     */
    int port() {
        return port;
    }

    /**
     * 供内部读取客户端验证服务身份和生成主机指纹。
     *
     * @return 本次部署的 SFTP 主机公钥
     */
    PublicKey hostKey() {
        return hostKey;
    }

    /**
     * 分别为每家机构建立收件与报告目录。
     *
     * @throws IOException 目录创建失败
     */
    void provision() throws IOException {
        for (String tenant : ctx.tenantIds()) {
            Files.createDirectories(deliveries.resolve(tenant).resolve("inbox"));
            Files.createDirectories(reports.resolve(tenant).resolve("reports"));
        }
    }

    /** 仅在内置演示机构启用时补齐两份固定样例，使用当前安装的交件目录。 */
    void provisionDemoMaterials() throws IOException {
        if (DemoMaterials.enabled() && ctx.tenantIds().contains("demo")) DemoMaterials.install(deliveries);
    }

    /**
     * 启动仅提供 SFTP 的服务，按机构绑定虚拟主目录并限制写入权限和上传长度。
     *
     * @return 已启动的 SSH 服务，退出时由调用方关闭
     * @throws IOException 服务绑定或启动失败
     */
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
                    /**
                     * 在分派 SFTP 操作前按登录角色检查命令，扩展操作另行核验。
                     *
                     * @param session 已认证的SFTP会话
                     * @param type 当前协议操作码
                     * @param id SFTP请求或句柄标识
                     * @throws IOException 当前凭据无权执行该操作
                     */
                    @Override
                    public void received(ServerSession session, int type, int id)
                            throws IOException {
                        if (READ_OPS.contains(type) || type == SSH_FXP_EXTENDED) return;
                        if (!logins.get(session.getUsername()).upload || !UPLOAD_OPS.contains(type))
                            throw denied();
                    }

                    /**
                     * 限制可用的扩展操作，文件同步与发布重命名仅允许上传角色使用。
                     *
                     * @param session 已认证的SFTP会话
                     * @param extension 客户端请求的扩展名
                     * @param id SFTP请求或句柄标识
                     * @throws IOException 扩展操作未获授权
                     */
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

                    /**
                     * 写入前按实际文件位置或追加位置检查单文件 16 MiB 上限。
                     *
                     * @param session 已认证的SFTP会话
                     * @param id SFTP请求或句柄标识
                     * @param handle 当前打开的文件句柄
                     * @param offset 非追加写入的文件偏移
                     * @param bytes 待写入的网络缓冲区
                     * @param start 缓冲区起始位置
                     * @param length 本次写入字节数
                     * @throws IOException 无法读取文件长度或本次写入将越界
                     */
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

    /**
     * 为未授权的文件操作生成统一拒绝结果。
     *
     * @return 不包含实际存储路径的访问异常
     */
    private static AccessDeniedException denied() {
        return new AccessDeniedException("SFTP operation denied");
    }

    /**
     * 核对上传暂存路径位于收件目录且具有 .part 后缀。
     *
     * @param path 客户端声明的文件位置
     * @return 规范化的暂存路径
     * @throws IOException 上传位置或后缀不符合要求
     */
    private static String staged(Path path) throws IOException {
        String name = path.toAbsolutePath().normalize().toString().replace('\\', '/');
        if (!name.startsWith("/inbox/") || !name.endsWith(".part")) throw denied();
        return name;
    }

    // 上传方先关闭临时文件，再重命名发布。正式文件名不允许直接打开写入。
    /**
     * SFTP 文件系统访问控制，跟踪仍在写入的临时文件，限制收件目录内的创建、发布和清理操作。
     */
    private final class UploadAccess implements SftpFileSystemAccessor {
        private final Set<String> writers = new HashSet<>();

        /**
         * 检查打开文件的选项是否包含写入意图。
         *
         * @param options 文件打开选项集合
         * @return 除只读和禁止跟随链接外存在其他选项时为 true
         */
        private boolean writes(Set<? extends OpenOption> options) {
            return options.stream()
                    .anyMatch(o -> o != StandardOpenOption.READ && o != LinkOption.NOFOLLOW_LINKS);
        }

        /**
         * 确认当前身份允许上传，并按机构隔离正在写入的暂存对象。
         *
         * @param sub 当前SFTP子系统实例
         * @param path 请求操作的文件位置
         * @return 机构标识与规范暂存路径组成的键
         * @throws IOException 非上传身份或路径不允许写入
         */
        private String stagingKey(SftpSubsystemProxy sub, Path path) throws IOException {
            var login = logins.get(sub.getSession().getUsername());
            if (!login.upload) throw denied();
            return login.tenant + ":" + staged(path);
        }

        /**
         * 只读操作沿用原生文件访问，写入时登记暂存键，防止同一文件被同时打开写入。
         *
         * @param sub 当前SFTP子系统实例
         * @param handle 当前打开的文件句柄
         * @param path 目标文件位置
         * @param id SFTP请求或句柄标识
         * @param options 打开方式
         * @param attrs 新建文件属性
         * @return 成功打开的文件通道
         * @throws IOException 文件打开失败或已有写入者
         */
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

        /**
         * 关闭文件通道，即使关闭异常也释放对应的写入占用记录。
         *
         * @param sub 当前SFTP子系统实例
         * @param handle 当前打开的文件句柄
         * @param path 已打开的文件位置
         * @param id SFTP请求或句柄标识
         * @param channel 实际读写通道
         * @param options 打开时使用的访问模式
         * @throws IOException 文件关闭失败
         */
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

        /**
         * 将关闭后的上传暂存文件复制为独立快照，再以不覆盖已有文件的方式发布到本机构收件目录。
         *
         * @param sub 当前SFTP子系统实例
         * @param source 已写完的 .part 文件
         * @param target 对外可读的正式路径
         * @param options 协议传入的重命名选项，发布仍限制为新文件
         * @throws IOException 文件仍在写入、目标不合法或发布失败
         */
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

        /**
         * 仅允许删除本机构当前未被写入的暂存文件。
         *
         * @param sub 当前SFTP子系统实例
         * @param path 待移除的临时路径
         * @param directory 是否为目录操作，目录删除被拒绝
         * @throws IOException 权限、文件状态或删除操作异常
         */
        @Override
        public synchronized void removeFile(SftpSubsystemProxy sub, Path path, boolean directory)
                throws IOException {
            if (directory || writers.contains(stagingKey(sub, path))) throw denied();
            SftpFileSystemAccessor.super.removeFile(sub, path, false);
        }

        /**
         * 只允许上传角色在收件目录内建立子目录。
         *
         * @param sub 当前SFTP子系统实例
         * @param path 待创建的目录路径
         * @throws IOException 目录不在允许范围或创建失败
         */
        @Override
        public void createDirectory(SftpSubsystemProxy sub, Path path) throws IOException {
            if (!logins.get(sub.getSession().getUsername()).upload
                    || !path.toAbsolutePath().normalize().toString().startsWith("/inbox/"))
                throw denied();
            SftpFileSystemAccessor.super.createDirectory(sub, path);
        }
    }

    /**
     * 逐段核对已发布材料的相对路径，拒绝目录跳转、超长字段和暂存文件名。
     *
     * @param path 业务请求提供的相对路径
     * @return 可用于本机构收件目录的原始路径
     */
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

    /**
     * 在已认证的机构只读 SFTP 会话中执行的文件操作，连接由调用方统一管理。
     *
     * @param <T> 读取操作返回的结果类型
     */
    private interface ReadAction<T> {
        /**
         * 在已经认证的机构只读会话内执行一次文件操作。
         *
         * @param sftp 已连接的 SFTP 读取客户端
         * @return 读取操作返回的结果
         * @throws IOException 读取远端文件失败
         */
        T apply(SftpClient sftp) throws IOException;
    }

    /**
     * 创建短期本机 SFTP 只读会话，确认主机公钥后执行回调并释放连接。
     *
     * @param <T> 读取结果类型
     * @param tenant 机构标识
     * @param action 只读文件操作
     * @return 回调返回的业务结果
     * @throws Exception 连接、认证或读取过程失败
     */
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

    /**
     * 从实际读取路径检查机构收件目录是否可用。
     *
     * @param tenant 已验证的机构标识
     * @return 读取客户端确认 inbox 为目录时为 true
     * @throws Exception 连接或访问目录失败
     */
    boolean healthy(String tenant) throws Exception {
        return withReader(tenant, sftp -> sftp.stat("/inbox").isDirectory());
    }

    /**
     * 以机构内部只读身份读取材料，核对常规文件、长度上限及读取前后的一致性。
     *
     * @param tenant 已验证的机构标识
     * @param relativePath 收件目录内相对路径
     * @param limit 允许的最大字节数
     * @return 已完整读取的文件字节
     * @throws Exception 文件不可用、长度异常或连接失败
     */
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

    /**
     * 向机构报告目录原子发布单个文件，重复交付仅在内容一致时成功。
     *
     * @param tenant 已验证的机构标识
     * @param filename 不含目录的报告文件名
     * @param data 待写入的报告字节
     * @throws IOException 原子发布失败或现有同名文件内容不同
     */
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
