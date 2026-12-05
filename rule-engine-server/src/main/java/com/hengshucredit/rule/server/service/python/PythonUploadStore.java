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
    public record Verified(Path path, String digest, long size) {}
    private final Path inbox;
    private final UploadSecurity scanner;
    public PythonUploadStore(@Value("${PYTHON_EXCHANGE_DIR:./data/python-exchange}") Path exchange, UploadSecurity scanner) {
        this.inbox = exchange.toAbsolutePath().normalize().resolve("incoming");
        this.scanner = scanner;
    }
    public Verified accept(MultipartFile source, long limit) throws IOException {
        if (source == null || source.isEmpty() || source.getSize() > limit) throw new IllegalArgumentException("文件为空或超过上传上限");
        UploadSecurity.filename(source.getOriginalFilename());
        try (InputStream input = source.getInputStream()) { return accept(input, limit); }
    }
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
            try (var raw = Files.newInputStream(staged)) {
                var scan = scanner.scan(raw);
                if (!"CLEAN".equals(scan.status())) throw new IllegalArgumentException(scan.message());
            }
            String digest = HexFormat.of().formatHex(sha.digest());
            Path target = inbox.resolve(digest);
            if (Files.getFileStore(staged).supportsFileAttributeView("posix"))
                Files.setPosixFilePermissions(staged, PosixFilePermissions.fromString("rw-r--r--"));
            Files.move(staged, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            return new Verified(target, digest, length);
        } catch (NoSuchAlgorithmException error) { throw new IllegalStateException(error); }
        finally { Files.deleteIfExists(staged); }
    }
}
