package com.hengshucredit.rule.server.service.python;

import com.hengshucredit.rule.server.upload.UploadSecurity;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** 同一份限长临时文件用于流式摘要、扫描和原子发布。 */
@Component
public class PythonUploadStore {
    /**
     * 标识可供运行时按摘要读取的已扫描文件。
     *
     * @param path 交换目录中的最终文件路径
     * @param digest 文件内容的SHA-256摘要
     * @param size 实际写入的字节数
     */
    public record Verified(Path path, String digest, long size) {}
    private final Path inbox;
    private final UploadSecurity scanner;
    /**
     * 在运行时共享交换目录下确定收件区，并绑定上传扫描服务。
     *
     * @param exchange Java与Python共享的文件交换目录
     * @param scanner 上传内容安全扫描器
     */
    public PythonUploadStore(@Value("${PYTHON_EXCHANGE_DIR:./data/python-exchange}") Path exchange, UploadSecurity scanner) {
        this.inbox = exchange.toAbsolutePath().normalize().resolve("incoming");
        this.scanner = scanner;
    }
    /**
     * 接收表单上传，检查文件名和声明大小后打开并关闭内容流。
     *
     * @param source 待检查的上传文件
     * @param limit 本次上传允许的最大字节数
     * @return 通过限长与安全扫描的文件引用
     * @throws IOException 保存上传的Python模型包失败
     */
    public Verified accept(MultipartFile source, long limit) throws IOException {
        if (source == null || source.isEmpty() || source.getSize() > limit) throw new IllegalArgumentException("文件为空或超过上传上限");
        UploadSecurity.filename(source.getOriginalFilename());
        try (InputStream input = source.getInputStream()) { return accept(input, limit); }
    }
    /**
     * 边写临时文件边统计大小和摘要，完整扫描通过后按摘要原子发布，失败时清理临时文件。
     *
     * @param input 由调用方负责关闭的输入流
     * @param limit 本次上传允许的最大字节数
     * @return 已发布文件的路径、摘要和实际大小
     * @throws IOException 保存上传的Python模型包失败
     */
    public Verified accept(InputStream input, long limit) throws IOException {
        Files.createDirectories(inbox);
        Path staged = Files.createTempFile(inbox, ".scanning-", ".tmp");
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            long length = 0;
            try (FileChannel output = FileChannel.open(staged, StandardOpenOption.WRITE)) {
                byte[] buffer = new byte[65536];
                for (int n; (n = input.read(buffer)) != -1;) {
                    length += n;
                    if (length > limit) throw new IllegalArgumentException("文件超过上传上限");
                    sha.update(buffer, 0, n);
                    ByteBuffer chunk = ByteBuffer.wrap(buffer, 0, n);
                    while (chunk.hasRemaining()) output.write(chunk);
                }
                if (length == 0) throw new IllegalArgumentException("文件为空");
                output.force(true);
            }
            return publish(staged, HexFormat.of().formatHex(sha.digest()), length);
        } catch (NoSuchAlgorithmException error) { throw new IllegalStateException(error); }
        finally { Files.deleteIfExists(staged); }
    }

    /** 已审批迁移的原件直接从 ZIP 流入交换区，只有长度、摘要及扫描结果均正确才公开。 */
    public Verified acceptTransfer(com.hengshucredit.rule.server.artifact.DecisionArtifactPackage.Component file,
                                   long limit) throws IOException {
        if (file.size() <= 0 || file.size() > limit) throw new IllegalArgumentException("Python 迁移原件超过上传上限或为空");
        Files.createDirectories(inbox);
        Path staged = Files.createTempFile(inbox, ".transfer-", ".tmp");
        try {
            var sha = MessageDigest.getInstance("SHA-256");
            try (FileChannel channel = FileChannel.open(staged, StandardOpenOption.WRITE);
                 var output = new java.security.DigestOutputStream(java.nio.channels.Channels.newOutputStream(channel), sha)) {
                file.writeTo(output);
                channel.force(true);
            }
            String digest = HexFormat.of().formatHex(sha.digest());
            if (Files.size(staged) != file.size() || !file.digest().equals(digest))
                throw new IllegalArgumentException("Python 迁移原件长度或摘要与清单不符");
            return publish(staged, digest, file.size());
        } catch (NoSuchAlgorithmException error) { throw new IllegalStateException(error); }
        finally { Files.deleteIfExists(staged); }
    }

    private Verified publish(Path staged, String digest, long length) throws IOException {
        try (var raw = Files.newInputStream(staged)) {
            var scan = scanner.scan(raw);
            if (!"CLEAN".equals(scan.status())) throw new IllegalArgumentException(scan.message());
        }
        Path target = inbox.resolve(digest);
        if (Files.getFileStore(staged).supportsFileAttributeView("posix"))
            Files.setPosixFilePermissions(staged, PosixFilePermissions.fromString("rw-r--r--"));
        // 仅修改契约时，调用方仍在读取同一原件。Windows 不能覆盖打开的文件。
        // 扫描通过后逐字节核对，避免仅凭摘要文件名复用损坏或被替换的内容。
        if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS) || Files.mismatch(staged, target) != -1) {
            Files.move(staged, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        }
        return new Verified(target, digest, length);
    }
}
