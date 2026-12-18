package com.hengshucredit.rule.server.sftp;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.apache.sshd.common.AttributeRepository.AttributeKey;
import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory;
import org.apache.sshd.common.keyprovider.FileKeyPairProvider;
import org.apache.sshd.common.session.SessionContext;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.auth.pubkey.UserAuthPublicKeyFactory;
import org.apache.sshd.server.forward.RejectAllForwardingFilter;
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider;
import org.apache.sshd.server.session.ServerSession;
import org.apache.sshd.sftp.server.FileHandle;
import org.apache.sshd.sftp.server.SftpEventListener;
import org.apache.sshd.sftp.server.SftpSubsystemFactory;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Set;
import java.security.PublicKey;
import java.util.concurrent.atomic.AtomicReference;

import static org.apache.sshd.sftp.common.SftpConstants.*;

/** 提供独立 SFTP 监听器，按登录身份分配目录，在文件操作时复核授权、传输速率和写入上限。 */
public final class EngineSftpServer {
    private static final AttributeKey<EngineSftpAccounts.Identity> IDENTITY = new AttributeKey<>();
    private static final Set<Integer> OPERATIONS = Set.of(SSH_FXP_INIT, SSH_FXP_OPEN, SSH_FXP_CLOSE, SSH_FXP_READ,
            SSH_FXP_WRITE, SSH_FXP_STAT, SSH_FXP_LSTAT, SSH_FXP_FSTAT, SSH_FXP_OPENDIR, SSH_FXP_READDIR,
            SSH_FXP_REMOVE, SSH_FXP_MKDIR, SSH_FXP_RMDIR, SSH_FXP_REALPATH, SSH_FXP_RENAME, SSH_FXP_EXTENDED);
    private static final Set<Integer> MUTATIONS = Set.of(SSH_FXP_WRITE, SSH_FXP_REMOVE, SSH_FXP_MKDIR, SSH_FXP_RMDIR, SSH_FXP_RENAME);
    private static final Set<String> EXTENSIONS = Set.of("posix-rename@openssh.com", "limits@openssh.com", "fsync@openssh.com");
    private final Path directory;
    private final String username;
    private final byte[] password;
    private static final AttributeKey<Boolean> SERVICE = new AttributeKey<>();
    private final EngineSftpAccounts accounts;
    private final EngineSftpProtection protection;
    private final SshServer server = SshServer.setUpDefaultServer();

    /**
     * 绑定监听地址和服务凭据，拒绝与控制台登录格式冲突的服务账户。
     *
     * @param directory 包含主机密钥与文件内容的服务目录
     * @param accounts SFTP账户与权限查询服务
     * @param protection 认证与传输限流服务
     * @param bind 监听地址
     * @param port 服务监听端口
     * @param username 独立服务账户的登录名
     * @param password 本次认证所用密码
     */
    EngineSftpServer(Path directory, EngineSftpAccounts accounts, EngineSftpProtection protection, String bind, int port, String username, String password) {
        if (username.isBlank() || username.matches("u[0-9]+(-p[0-9]+)?") || password.isBlank())
            throw new IllegalArgumentException("请配置独立的引擎 SFTP 服务账户与密码");
        this.directory = directory.toAbsolutePath().normalize();
        this.username = username;
        this.password = password.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        this.accounts = accounts;
        this.protection = protection;
        server.setHost(bind);
        server.setPort(port);
    }

    /**
     * 装配主机密钥、认证器、虚拟目录和文件事件校验后启动监听，禁用 SSH 转发。
     *
     * @throws IOException 操作SFTP会话或受限目录失败
     */
    @PostConstruct
    void start() throws IOException {
        var keys = hostKey(directory);
        server.setKeyPairProvider(keys);
        server.setUserAuthFactories(List.of(UserAuthPublicKeyFactory.INSTANCE,
                org.apache.sshd.server.auth.password.UserAuthPasswordFactory.INSTANCE));
        server.setPasswordAuthenticator((login, supplied, session) -> authenticate(session, login, supplied, null));
        server.setPublickeyAuthenticator((login, key, session) -> authenticate(session, login, null, key));
        server.addSessionListener(new org.apache.sshd.common.session.SessionListener() {
            /**
             * 收到实际认证成功事件后清理对应主体的失败计数。
             *
             * @param session 发起本次请求的SSH会话
             * @param event SSH会话状态变化事件
             */
            @Override public void sessionEvent(org.apache.sshd.common.session.Session session, Event event) {
                if (event == Event.Authenticated) {
                    var id = session.getAttribute(IDENTITY);
                    protection.authenticated(id == null ? "SERVICE" : id.subject());
                }
            }
        });
        server.setForwardingFilter(RejectAllForwardingFilter.INSTANCE);
        server.setFileSystemFactory(new VirtualFileSystemFactory() {
            /**
             * 根据已认证身份建立虚拟根目录，内部服务访问存储根，其他身份仅进入专属目录。
             *
             * @param session 发起本次请求的SSH会话
             * @return 该会话获准访问的文件系统根目录
             * @throws IOException 操作SFTP会话或受限目录失败
             */
            @Override public Path getUserHomeDir(SessionContext session) throws IOException {
                Path storage = directory.resolve("files");
                if (Boolean.TRUE.equals(session.getAttribute(SERVICE))) return Files.createDirectories(storage);
                var id = session.getAttribute(IDENTITY);
                if (id == null) throw new IOException("需要身份验证");
                Path home = Files.createDirectories(id.home(storage));
                if (id instanceof EngineSftpAccounts.ConsoleIdentity account && account.project() == null) {
                    Path ai = home.resolve("ai");
                    if (!Files.exists(ai, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                        try { Files.createDirectory(ai); }
                        catch (java.nio.file.FileAlreadyExistsException ignored) { /* 同账户并发登录 */ }
                    }
                }
                return home;
            }
        });
        var sftp = new SftpSubsystemFactory.Builder().build();
        sftp.setFileSystemAccessor(new org.apache.sshd.sftp.server.SftpFileSystemAccessor() {
            /**
             * 在打开文件前检查控制台账户的下载权限及只读限制，再交给 SFTP 默认实现。
             *
             * @param subsystem 当前SFTP子系统
             * @param handle 要打开的文件句柄
             * @param path 虚拟根下的文件路径
             * @param id SFTP文件标识
             * @param options 打开方式集合
             * @param attrs 创建文件时指定的属性
             * @return 受当前会话权限约束的文件通道
             * @throws IOException 操作SFTP会话或受限目录失败
             */
            @Override public java.nio.channels.SeekableByteChannel openFile(org.apache.sshd.sftp.server.SftpSubsystemProxy subsystem,
                    FileHandle handle, Path path, String id, Set<? extends java.nio.file.OpenOption> options,
                    java.nio.file.attribute.FileAttribute<?>... attrs) throws IOException {
                if (subsystem.getSession().getAttribute(IDENTITY) instanceof EngineSftpAccounts.ConsoleIdentity account
                        && !account.download() && (options.isEmpty() || options.contains(StandardOpenOption.READ)))
                    throw new java.nio.file.AccessDeniedException("没有 SFTP 文件下载权限");
                if (readOnly(subsystem.getSession()) && options.stream().anyMatch(o ->
                        o != StandardOpenOption.READ && o != java.nio.file.LinkOption.NOFOLLOW_LINKS))
                    throw new java.nio.file.AccessDeniedException("SFTP 账户只读");
                return org.apache.sshd.sftp.server.SftpFileSystemAccessor.super.openFile(subsystem,handle,path,id,options,attrs);
            }
        });
        sftp.addSftpEventListener(new SftpEventListener() {
            /**
             * 每个文件请求到达时检查操作类型与读写权限，发现认证修订过期则关闭连接。
             *
             * @param session 发起本次请求的SSH会话
             * @param type 请求的协议操作码
             * @param requestId SFTP协议请求序号
             * @throws IOException 操作SFTP会话或受限目录失败
             */
            @Override public void received(ServerSession session, int type, int requestId) throws IOException {
                if (type == SSH_FXP_READ && session.getAttribute(IDENTITY) instanceof EngineSftpAccounts.ConsoleIdentity account
                        && !account.download()) throw new java.nio.file.AccessDeniedException("没有 SFTP 文件下载权限");
                if (readOnly(session) && MUTATIONS.contains(type))
                    throw new java.nio.file.AccessDeniedException("SFTP 账户只读");
                if (!OPERATIONS.contains(type)) throw new IOException("不支持该文件操作");
                if (!Boolean.TRUE.equals(session.getAttribute(SERVICE)) && !accounts.active(session.getAttribute(IDENTITY))) {
                    session.close(true);
                    throw new IOException("账户授权已变更");
                }
            }
            /**
             * 限制可用的协议扩展，只读会话仅允许查询限制参数。
             *
             * @param session 发起本次请求的SSH会话
             * @param extension 扩展操作名称
             * @param requestId SFTP协议请求序号
             * @throws IOException 操作SFTP会话或受限目录失败
             */
            @Override public void receivedExtension(ServerSession session, String extension, int requestId) throws IOException {
                if (readOnly(session) && !"limits@openssh.com".equals(extension)) throw new java.nio.file.AccessDeniedException("SFTP 账户只读");
                if (!EXTENSIONS.contains(extension))
                    throw new IOException("不支持该 SFTP 扩展");
            }
            /**
             * 在实际读取文件数据前按当前真实账户检查传输速率。
             *
             * @param session 发起本次请求的SSH会话
             * @param handle 文件句柄标识
             * @param file 已打开的文件句柄
             * @param offset 文件内的起始字节位置
             * @param bytes 读写操作的缓冲区
             * @param start 缓冲区起始下标
             * @param length 本次请求的字节数
             * @throws IOException 操作SFTP会话或受限目录失败
             */
            @Override public void reading(ServerSession session, String handle, FileHandle file, long offset,
                                          byte[] bytes, int start, int length) throws IOException {
                checkFileRate(session);
            }
            /**
             * 写入前检查速率与目标结束位置，追加模式使用文件实际大小。服务和普通账户分别限制为 512 和 256 MiB。
             *
             * @param session 发起本次请求的SSH会话
             * @param handle 文件句柄标识
             * @param file 已打开的文件句柄
             * @param offset 文件内的起始字节位置
             * @param bytes 读写操作的缓冲区
             * @param start 缓冲区起始下标
             * @param length 本次请求的字节数
             * @throws IOException 操作SFTP会话或受限目录失败
             */
            @Override public void writing(ServerSession session, String handle, FileHandle file, long offset,
                                          byte[] bytes, int start, int length) throws IOException {
                checkFileRate(session);
                long position = file.isOpenAppend() ? file.getFileChannel().size() : offset;
                long limit = Boolean.TRUE.equals(session.getAttribute(SERVICE)) ? 512L << 20 : 256L << 20;
                if (position < 0 || position > limit - length) throw new IOException("文件超过单文件大小限制");
            }
        });
        server.setSubsystemFactories(List.of(sftp));
        var key = keys.loadKeys(null).iterator().next().getPublic();
        org.slf4j.LoggerFactory.getLogger(EngineSftpServer.class).info("SFTP host fingerprint {}",
                org.apache.sshd.common.config.keys.KeyUtils.getFingerPrint(org.apache.sshd.common.digest.BuiltinDigests.sha256, key));
        server.start();
    }

    /**
     * 区分服务账户、控制台用户和合作方凭据，根据实际来源执行认证限制并保存成功身份。
     *
     * @param session 发起本次请求的SSH会话
     * @param login 客户端提交的登录名
     * @param supplied 密码认证提供的文本
     * @param key 公钥认证提供的密钥
     * @return 该 SSH 会话本次认证是否获准
     */
    private boolean authenticate(ServerSession session, String login, String supplied, PublicKey key) {
        String address = peer(session);
        if (username.equals(login)) {
            boolean accepted = protection.authenticate(address, "SERVICE", () -> supplied != null
                    && java.security.MessageDigest.isEqual(password, supplied.getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                    supplied == null ? null : session.getSessionId());
            if (accepted) session.setAttribute(SERVICE, true);
            return accepted;
        }
        String subject = accounts.subject(login);
        var identity = new AtomicReference<EngineSftpAccounts.Identity>();
        boolean accepted = protection.authenticate(address, subject, () -> {
            if (subject != null && subject.startsWith("USER:"))
                identity.set(accounts.authenticate(login, key, supplied));
            else if (supplied != null)
                identity.set(accounts.authenticateCredential(login, subject, address, supplied));
            return identity.get() != null;
        });
        if (accepted) session.setAttribute(IDENTITY, identity.get());
        return accepted;
    }

    /**
     * 为来源限流和白名单核对取得对端真实网络地址。
     *
     * @param session 发起本次请求的SSH会话
     * @return 当前连接的远端 IP
     */
    private static String peer(ServerSession session) {
        var socket = (java.net.InetSocketAddress)session.getIoSession().getRemoteAddress();
        return socket.getAddress().getHostAddress();
    }

    /**
     * 检查控制台身份是否缺少上传权限，供拦截文件修改操作。
     *
     * @param session 发起本次请求的SSH会话
     * @return 是否须按只读模式处理
     */
    private static boolean readOnly(ServerSession session) {
        var identity = session.getAttribute(IDENTITY);
        return identity instanceof EngineSftpAccounts.ConsoleIdentity account && !account.upload();
    }

    /**
     * 当前秒的请求额度用完后等待下一窗口，继续前复核会话存活与授权版本。
     *
     * @param session 发起本次请求的SSH会话
     * @throws IOException 操作SFTP会话或受限目录失败
     */
    private void checkFileRate(ServerSession session) throws IOException {
        var identity = session.getAttribute(IDENTITY);
        if (identity == null) return;
        while (!protection.allowFileRequest(identity.subject())) {
            if (!session.isOpen()) throw new IOException("上传账户会话已关闭");
            try { Thread.sleep(1000 - Math.floorMod(System.currentTimeMillis(), 1000)); }
            catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("文件传输已中断", interrupted);
            }
            if (!accounts.active(identity)) throw new IOException("上传账户授权已变更");
        }
    }

    /**
     * 加锁读取持久化主机密钥，首次启动时生成 EC 密钥并原子发布。
     *
     * @param directory 包含主机密钥与文件内容的服务目录
     * @return 指向已持久化密钥的提供器
     * @throws IOException 操作SFTP会话或受限目录失败
     */
    private FileKeyPairProvider hostKey(Path directory) throws IOException {
        Files.createDirectories(directory);
        Path key = directory.resolve("host-key");
        try (var channel = FileChannel.open(directory.resolve("host-key.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var lock = channel.lock()) {
            if (!Files.exists(key)) {
                Path temp = Files.createTempDirectory(directory, ".host-key-");
                Path pending = temp.resolve("key");
                try {
                    var generator = new SimpleGeneratorHostKeyProvider(pending);
                    generator.setAlgorithm("EC");
                    if (generator.loadKeys(null).isEmpty() || !Files.isRegularFile(pending)) throw new IOException("无法生成 SFTP 主机密钥");
                    Files.move(pending, key, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                } finally {
                    Files.deleteIfExists(pending);
                    Files.deleteIfExists(temp);
                }
            }
        }
        return new FileKeyPairProvider(key);
    }

    /**
     * 启动后查询服务器绑定的实际监听端口。
     *
     * @return 当前 SFTP 监听端口号
     */
    int port() { return server.getPort(); }

    /**
     * 进程关闭时停止接受连接并关闭 SSH 服务。
     *
     * @throws IOException 操作SFTP会话或受限目录失败
     */
    @PreDestroy
    void stop() throws IOException { server.stop(true); }
}
