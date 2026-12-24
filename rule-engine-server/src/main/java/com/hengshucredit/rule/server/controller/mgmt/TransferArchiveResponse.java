package com.hengshucredit.rule.server.controller.mgmt;

import com.hengshucredit.rule.server.transfer.TransferBundle;
import com.hengshucredit.rule.server.transfer.TransferTaskStore;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.function.BiConsumer;

/** 同步下载也先完成摘要校验，再向浏览器发送附件，慢客户端不占用导出事务。 */
final class TransferArchiveResponse {
    private TransferArchiveResponse() {}

    @FunctionalInterface
    interface Writer {
        TransferBundle write(OutputStream stream) throws IOException;
    }

    static void send(HttpServletResponse response, String filename, Writer writer,
                     BiConsumer<TransferBundle, String> audit) throws IOException {
        var archive = Files.createTempFile("transfer-download-", ".zip");
        try {
            MessageDigest digest;
            try { digest = MessageDigest.getInstance("SHA-256"); }
            catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
            TransferBundle bundle;
            try (var out = new DigestOutputStream(Files.newOutputStream(archive), digest)) {
                bundle = writer.write(out);
            }
            long size = Files.size(archive);
            if (size <= 0 || size > TransferTaskStore.MAX_SIZE)
                throw new IllegalArgumentException("配置包为空或超过 16 GiB，请分批导出");
            if (audit != null) audit.accept(bundle, HexFormat.of().formatHex(digest.digest()));
            response.setHeader(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=" + filename);
            response.setHeader("X-Transfer-Package", "TIANSHU_RESOURCE_TRANSFER");
            response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
            response.setContentType("application/zip");
            response.setContentLengthLong(size);
            Files.copy(archive, response.getOutputStream());
        } finally { Files.deleteIfExists(archive); }
    }
}
