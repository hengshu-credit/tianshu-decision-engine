package com.hengshucredit.rule.server.sftp;

import com.hengshucredit.rule.model.PlatformCode;
import com.hengshucredit.rule.model.PlatformException;
import com.hengshucredit.rule.server.upload.UploadSecurity;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.apache.sshd.client.SshClient;
import org.apache.sshd.client.auth.password.UserAuthPasswordFactory;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.common.config.keys.KeyUtils;
import org.apache.sshd.common.digest.BuiltinDigests;
import org.apache.sshd.sftp.client.SftpClient;
import org.apache.sshd.sftp.client.SftpClientFactory;
import org.apache.sshd.sftp.common.SftpConstants;
import org.apache.sshd.sftp.common.SftpException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

/** 管理引擎访问内置 SFTP 的服务连接。按已配置指纹验证主机，通过独立文件通道读写受管目录。 */
@Component
@org.springframework.context.annotation.DependsOn("dataSourceScriptDatabaseInitializer")
public final class DefaultSftpClient {
    private final SshClient ssh = SshClient.setUpDefaultClient();
    private final String host, user, password, fingerprint;
    private final int port;
    private ClientSession session;
    private final EngineSftpProtection protection;

    /**
     * 在不注入封禁回执服务时配置主机及认证信息。
     *
     * @param host 内置SFTP服务主机
     * @param port 服务监听端口
     * @param user 文件存储服务账号
     * @param password 本次认证所用密码
     * @param fingerprint 部署时确认的SHA256主机指纹
     */
    public DefaultSftpClient(String host, int port, String user, String password, String fingerprint) {
        this(host, port, user, password, fingerprint, null);
    }

    /**
     * 保存连接配置和可选的封禁核验组件，首次启动时校验配置。
     *
     * @param host 内置SFTP服务主机
     * @param port 服务监听端口
     * @param user 文件存储服务账号
     * @param password 本次认证所用密码
     * @param fingerprint 部署时确认的SHA256主机指纹
     * @param protection 认证与传输限流服务
     */
    @org.springframework.beans.factory.annotation.Autowired
    public DefaultSftpClient(@Value("${engine.sftp.host:127.0.0.1}") String host,
                             @Value("${engine.sftp.port:2222}") int port,
                             @Value("${engine.sftp.username:engine-storage}") String user,
                             @Value("${engine.sftp.password:}") String password,
                             @Value("${engine.sftp.host-fingerprint:}") String fingerprint, EngineSftpProtection protection) {
        this.protection = protection;
        this.host = host; this.port = port; this.user = user;
        this.password = password; this.fingerprint = fingerprint.trim();
    }

    /** 检查必需参数，为 SSH 客户端启用固定主机指纹和密码认证后启动。 */
    private void startClient() {
        if (host.isBlank() || user.isBlank() || password.isBlank() || !fingerprint.startsWith("SHA256:"))
            throw new IllegalStateException("请配置默认 SFTP 地址、服务账号、密码和 SHA256 主机指纹");
        ssh.setServerKeyVerifier((session, address, key) ->
                fingerprint.equals(KeyUtils.getFingerPrint(BuiltinDigests.sha256, key)));
        ssh.setUserAuthFactories(List.of(UserAuthPasswordFactory.INSTANCE));
        ssh.start();
    }

    /**
     * 发布预检复用同一主机指纹和密码认证，禁止创建或改写目录。
     *
     * @throws IOException 连接默认文件仓或读写目标文件失败
     */
    public void preflight() throws IOException {
        try {
            startClient();
            try (var sftp = channel()) {
                if (!sftp.lstat("/managed").isDirectory()) throw new IOException("托管目录无效");
            }
        } finally {
            close();
        }
    }

    /**
     * 启动并确保托管目录可用。服务账户确已被策略封禁时允许控制台启动以便解封，其余连接失败关闭客户端。
     *
     * @throws IOException 连接默认文件仓或读写目标文件失败
     */
    @PostConstruct
    public void start() throws IOException {
        startClient();
        try (var sftp = channel()) {
            directories(sftp, "/managed");
        } catch (IOException | RuntimeException e) {
            if (e instanceof VerifiedServiceBan) {
                org.slf4j.LoggerFactory.getLogger(DefaultSftpClient.class).warn("默认 SFTP 认证被服务策略封禁，控制台可解封，文件请求仍需通过 SFTP 认证");
                return;
            }
            close();
            throw new IllegalStateException("默认 SFTP 启动连接失败，请检查可达性、主机指纹和服务账号权限", e);
        }
    }

    /** 标记由受信主机和当前会话回执共同证实的服务账户封禁。 */
    private static final class VerifiedServiceBan extends IOException {
        /**
         * 将已确认的策略拒绝与普通认证故障区分开。
         *
         * @param cause SSH认证失败的原始异常
         */
        VerifiedServiceBan(IOException cause) { super("默认 SFTP 服务账户认证已被拒绝", cause); }
    }

    /**
     * 优先复用已认证连接，新建连接时核验主机与密码，确认服务端策略拒绝时抛出专用异常。
     *
     * @return 本次操作独占的 SFTP 通道，操作结束后须关闭
     * @throws IOException 连接默认文件仓或读写目标文件失败
     */
    synchronized SftpClient channel() throws IOException {
        if (session != null && session.isOpen() && session.isAuthenticated()) {
            try { return SftpClientFactory.instance().createSftpClient(session); }
            catch (IOException disconnected) { session.close(true); }
        }
        session = ssh.connect(user, host, port).verify(10000).getSession();
        try {
            session.addPasswordIdentity(password);
            try {
                session.auth().verify(10000);
            } catch (IOException rejected) {
                for (Throwable cause = rejected; cause != null; cause = cause.getCause()) {
                    if (cause instanceof org.apache.sshd.common.SshException sshError
                            && sshError.getDisconnectCode() == org.apache.sshd.common.SshConstants.SSH2_DISCONNECT_NO_MORE_AUTH_METHODS_AVAILABLE
                            && session.getServerKey() != null && fingerprint.equals(KeyUtils.getFingerPrint(BuiltinDigests.sha256, session.getServerKey()))
                            && protection != null && protection.consumeServiceDenial(session.getSessionId()))
                        throw new VerifiedServiceBan(rejected);
                }
                throw rejected;
            }
            return SftpClientFactory.instance().createSftpClient(session);
        } catch (IOException | RuntimeException e) {
            session.close(true);
            throw e;
        }
    }

    /** 应用停止或启动失败时释放共享 SSH 会话并停止客户端。 */
    @PreDestroy public synchronized void close() {
        if (session != null) session.close(true);
        ssh.stop();
    }

    /**
     * 逐段检查外部文件路径，拒绝非法文件名、过长路径及跨平台歧义字符。
     *
     * @param value 收件目录内的用户路径
     * @return 移除开头斜线并通过检查的相对路径
     */
    static String relative(String value) {
        if (value == null || value.isBlank() || value.length() > 1024) throw new IllegalArgumentException("无效的 SFTP 文件路径");
        String path = value.startsWith("/") ? value.substring(1) : value;
        for (String part : path.split("/", -1)) {
            UploadSecurity.filename(part);
            if (part.contains(":") || part.endsWith(".") || part.endsWith(" ")) throw new IllegalArgumentException("无效的 SFTP 文件路径");
        }
        return path;
    }

    /**
     * 查询路径本身的远端属性，仅在目标缺失时按无记录处理。
     *
     * @param sftp 当前已认证文件通道
     * @param path 经过校验的远端文件路径
     * @return 文件属性或空值
     * @throws IOException 连接默认文件仓或读写目标文件失败
     */
    static SftpClient.Attributes stat(SftpClient sftp, String path) throws IOException {
        try { return sftp.lstat(path); }
        catch (SftpException e) {
            if (e.getStatus() == SftpConstants.SSH_FX_NO_SUCH_FILE || e.getStatus() == SftpConstants.SSH_FX_NO_SUCH_PATH) return null;
            throw e;
        }
    }

    /**
     * 逐级创建缺失目录，并发创建时复查目标确为目录。
     *
     * @param sftp 当前已认证文件通道
     * @param directory 需要建立的远端绝对目录
     * @throws IOException 连接默认文件仓或读写目标文件失败
     */
    static void directories(SftpClient sftp, String directory) throws IOException {
        String path = "";
        for (String name : directory.substring(1).split("/")) {
            path += "/" + name;
            var attrs = stat(sftp, path);
            if (attrs == null) {
                try { sftp.mkdir(path); }
                catch (SftpException race) {
                    attrs = stat(sftp, path);
                    if (attrs == null || !attrs.isDirectory()) throw race;
                }
            } else if (!attrs.isDirectory()) throw new IOException("默认 SFTP 的父目录无效");
        }
    }

    /**
     * 逐级核实父目录和目标类型，拒绝普通文件以外的对象。
     *
     * @param sftp 当前已认证文件通道
     * @param path 经过校验的远端文件路径
     * @return 文件属性，文件或父目录不存在时为空
     * @throws IOException 连接默认文件仓或读写目标文件失败
     */
    private static SftpClient.Attributes file(SftpClient sftp, String path) throws IOException {
        for (int end = path.indexOf('/', 1); end > 0; end = path.indexOf('/', end + 1)) {
            var dir = stat(sftp, path.substring(0, end));
            if (dir == null) return null;
            if (!dir.isDirectory()) throw new IOException("默认 SFTP 路径包含非目录项");
        }
        var attrs = stat(sftp, path);
        if (attrs != null && !attrs.isRegularFile()) throw new IOException("默认 SFTP 只允许读取普通文件");
        return attrs;
    }

    /**
     * 清理暂存原件时先核对普通文件身份，目标不存在则结束。
     *
     * @param path 经过校验的远端文件路径
     */
    void remove(String path) {
        try (var sftp = channel()) {
            if (file(sftp, path) != null) sftp.remove(path);
        } catch (IOException e) { throw new IllegalStateException("无法清理 SFTP 暂存文件", e); }
    }

    /** 以只读方式测试连接、认证及托管目录，失败时报告统一的 SFTP 错误。 */
    public void testConnection() {
        try (var sftp = channel()) {
            if (!sftp.lstat("/managed").isDirectory()) throw new IOException("托管目录无效");
        } catch (IOException e) {
            throw new PlatformException(PlatformCode.SFTP_ERROR,
                    "内置 SFTP 测试失败，请检查服务连接、认证和托管目录", e);
        }
    }

    /**
     * 判断目标普通文件是否存在，连接故障会单独抛出。
     *
     * @param path 经过校验的远端文件路径
     * @return 文件存在时为真
     */
    public boolean contains(String path) {
        try (var sftp = channel()) { return file(sftp, path) != null; }
        catch (IOException e) { throw new IllegalStateException("无法查询默认 SFTP", e); }
    }

    /** 只枚举当前账户 AI 目录中的普通文件。目录和子项均不跟随链接。 */
    public List<AiFile> listAiFiles(long userId) {
        String directory = aiDirectory(userId);
        try (var sftp = channel()) {
            directories(sftp, directory);
            var files = new java.util.ArrayList<AiFile>();
            for (var entry : sftp.readDir(directory)) {
                String name = entry.getFilename();
                if (!entry.getAttributes().isRegularFile() || name.startsWith(".")) continue;
                try { aiFilename(name); }
                catch (IllegalArgumentException invalid) { continue; }
                var attrs = stat(sftp, directory + "/" + name);
                if (attrs == null || !attrs.isRegularFile()) continue;
                if (files.size() >= 1000) throw new IllegalArgumentException("AI 目录超过 1000 个文件，请先归档");
                files.add(new AiFile(name, attrs.getSize(), attrs.getModifyTime().toMillis()));
            }
            files.sort(java.util.Comparator.comparingLong(AiFile::modified).reversed());
            return List.copyOf(files);
        } catch (IOException e) { throw new IllegalStateException("无法打开个人 AI 文件夹", e); }
    }

    public record AiFile(String name, long size, long modified) {}

    static String aiDirectory(long userId) {
        if (userId <= 0) throw new IllegalArgumentException("无效的控制台账户");
        return "/private/u" + userId + "/ai";
    }

    public static String aiFilename(String name) {
        UploadSecurity.filename(name);
        if (name.startsWith(".") || name.contains("%") || name.contains(":") || name.endsWith(".")
                || !name.equals(name.strip()) || name.matches("(?i)(con|prn|aux|nul|com[0-9]|lpt[0-9])(\\..*)?"))
            throw new IllegalArgumentException("仅允许个人 AI 目录内的文件名");
        return name;
    }

    public byte[] readAiFile(long userId, String name, long limit) {
        return read(aiDirectory(userId) + "/" + aiFilename(name), limit);
    }

    public void writeAiFile(long userId, String name, byte[] bytes) {
        String path = aiDirectory(userId) + "/" + aiFilename(name);
        if (contains(path)) throw new IllegalArgumentException("AI 文件已存在，请更换名称");
        publish(path, com.hengshucredit.rule.server.artifact.Sha256Digests.bytes(bytes),
                new java.io.ByteArrayInputStream(bytes), bytes.length);
    }

    /** 会话原件按账户和文件名留存。复用发布时的长度、摘要复核，并发写入也不会替换原件。 */
    public String retainAiFile(long userId, String name, byte[] bytes) {
        String directory = aiDirectory(userId) + "/";
        String candidate = aiFilename(name);
        int dot = name.lastIndexOf('.');
        if (dot < 0) dot = name.length();
        String digest = com.hengshucredit.rule.server.artifact.Sha256Digests.bytes(bytes);
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                publish(directory + candidate, digest, new java.io.ByteArrayInputStream(bytes), bytes.length);
                return candidate;
            } catch (IllegalStateException failure) {
                if (!(failure.getCause() instanceof java.nio.file.FileAlreadyExistsException)) throw failure;
                String suffix = "-" + digest.substring(0, 10 + attempt * 6) + name.substring(dot);
                String base = name.substring(0, dot);
                while (!base.isEmpty() && (base + suffix).getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 255)
                    base = base.substring(0, base.offsetByCodePoints(base.length(), -1));
                candidate = aiFilename(base + suffix);
            }
        }
        throw new IllegalArgumentException("同名文件冲突，请更换文件名");
    }

    /**
     * 读取上传限制校验所需的远端大小，目标缺失时报错。
     *
     * @param path 经过校验的远端文件路径
     * @return 文件长度，单位字节
     */
    long size(String path) {
        try (var sftp = channel()) {
            var attrs = file(sftp, path);
            if (attrs == null) throw new IllegalArgumentException("指定的 SFTP 文件不存在");
            return attrs.getSize();
        } catch (IOException e) { throw new IllegalStateException("默认 SFTP 文件查询失败", e); }
    }

    /**
     * 打开经路径检查的文件，并将专属通道的关闭责任交给返回流。
     *
     * @param path 经过校验的远端文件路径
     * @return 使用后须关闭的远端输入流
     * @throws IOException 连接默认文件仓或读写目标文件失败
     */
    InputStream open(String path) throws IOException {
        var sftp = channel();
        try {
            if (file(sftp, path) == null) throw new IOException("指定的 SFTP 文件不存在");
            return new java.io.FilterInputStream(sftp.read(path)) {
                /**
                 * 释放文件输入流，读取端关闭失败时仍要关闭本次 SFTP 通道。
                 *
                 * @throws IOException 连接默认文件仓或读写目标文件失败
                 */
                @Override public void close() throws IOException {
                    try { super.close(); } finally { sftp.close(); }
                }
            };
        } catch (IOException | RuntimeException e) {
            sftp.close();
            throw e;
        }
    }

    /**
     * 限长读取非空文件并复核实际长度，读取期间大小变化时拒绝返回。
     *
     * @param path 经过校验的远端文件路径
     * @param limit 本次读取允许的最大字节数
     * @return 与读取前长度一致的完整内容
     */
    public byte[] read(String path, long limit) {
        try (var sftp = channel()) {
            var attrs = file(sftp, path);
            if (attrs == null) throw new IllegalArgumentException("指定的 SFTP 文件不存在");
            if (attrs.getSize() <= 0 || attrs.getSize() > limit) throw new IllegalArgumentException("文件为空或超过读取上限");
            byte[] bytes = new byte[Math.toIntExact(attrs.getSize())];
            try (var in = sftp.read(path)) {
                if (in.readNBytes(bytes, 0, bytes.length) != bytes.length || in.read() != -1)
                    throw new IOException("读取期间文件大小发生变化");
            }
            return bytes;
        } catch (IOException e) { throw new IllegalStateException("默认 SFTP 文件读取失败", e); }
    }

    /**
     * 将内容写入独占临时文件并校验长度和摘要后改名，目标已存在或并发发布时复核原件。
     *
     * @param path 经过校验的远端文件路径
     * @param expected 预期文件内容的SHA-256摘要
     * @param source 由调用方关闭的内容输入流
     * @param length 完整内容的预期字节数
     */
    public void publish(String path, String expected, InputStream source, long length) {
        try (var sftp = channel()) {
            String parent = path.substring(0, path.lastIndexOf('/'));
            directories(sftp, parent);
            if (file(sftp, path) != null) {
                verify(sftp, path, expected, length);
                return;
            }
            String temp = parent + "/.upload-" + UUID.randomUUID();
            try {
                var sha = sha256();
                try (var out = sftp.write(temp, SftpClient.OpenMode.Create, SftpClient.OpenMode.Exclusive, SftpClient.OpenMode.Write)) {
                    long sent = new DigestInputStream(source, sha).transferTo(out);
                    if (sent != length || !HexFormat.of().formatHex(sha.digest()).equals(expected))
                        throw new IOException("待保存文件的长度或摘要不匹配");
                }
                try { sftp.rename(temp, path); }
                catch (IOException race) {
                    if (file(sftp, path) == null) throw race;
                    verify(sftp, path, expected, length);
                }
            } finally {
                if (stat(sftp, temp) != null) sftp.remove(temp);
            }
        } catch (IOException e) { throw new IllegalStateException("默认 SFTP 文件写入失败", e); }
    }

    /**
     * 对现有文件重新读取并核对实际字节数与摘要，不一致时中止复用。
     *
     * @param sftp 当前已认证文件通道
     * @param path 经过校验的远端文件路径
     * @param expected 预期文件内容的SHA-256摘要
     * @param length 完整内容的预期字节数
     * @throws IOException 连接默认文件仓或读写目标文件失败
     */
    private static void verify(SftpClient sftp, String path, String expected, long length) throws IOException {
        if (sftp.stat(path).getSize() != length) throw new java.nio.file.FileAlreadyExistsException("目标文件长度不匹配");
        var digest = sha256();
        try (var in = new DigestInputStream(sftp.read(path), digest)) {
            if (in.transferTo(java.io.OutputStream.nullOutputStream()) != length || !HexFormat.of().formatHex(digest.digest()).equals(expected))
                throw new java.nio.file.FileAlreadyExistsException("目标文件摘要不匹配");
        }
    }

    /**
     * 为单次读写分配独立摘要器。
     *
     * @return 可逐块更新的 SHA-256 实例
     */
    private static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
