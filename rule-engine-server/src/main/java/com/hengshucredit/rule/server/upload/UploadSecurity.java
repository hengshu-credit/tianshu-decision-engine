package com.hengshucredit.rule.server.upload;

import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.multipart.MultipartFile;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.ByteArrayInputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** ClamD INSTREAM：仅显式 OK 放行，断连、超时、协议错误与未配置均保留待检。 */
@Service
public class UploadSecurity {
    // 每个实例只向 ClamD 发送一份原件，另留一个有界等待位，不积压请求线程。
    private final Semaphore admitted = new Semaphore(2);
    private final Semaphore sender = new Semaphore(1, true);
    private final ScheduledThreadPoolExecutor deadlines = new ScheduledThreadPoolExecutor(1, task -> {
        Thread thread = new Thread(task, "upload-scan-deadline");
        thread.setDaemon(true);
        return thread;
    });
    private final UploadScanProperties properties;
    /**
     * 装配上传扫描选项并及时清理已取消的超时任务。
     *
     * @param properties ClamD 连接及等待配置
     */
    public UploadSecurity(UploadScanProperties properties) {
        this.properties = properties;
        deadlines.setRemoveOnCancelPolicy(true);
    }

    /**
     * 关闭安全扫描的截止时间调度器。
     */
    @jakarta.annotation.PreDestroy public void close() { deadlines.shutdownNow(); }

    /**
     * 一次上传内容安全检查的结论，只有明确通过时才允许后续访问。
     *
     * @param status 通过、隔离或待检查状态
     * @param message 供操作人查看的检测结果和处理说明
     */
    public record Result(String status, String message) { }

    /**
     * 检查单个文件名，拒绝目录、控制字符、空白及超长名称。
     *
     * @param name 上传方声明的文件名
     * @return 通过校验的原名称
     */
    public static String filename(String name) {
        if (name == null || name.isBlank() || name.length() > 255 || name.equals(".") || name.equals("..")
                || name.chars().anyMatch(c -> c < 32 || c == 127 || c == '/' || c == '\\')) {
            throw new IllegalArgumentException("文件名称不能为空，且不能包含路径或控制字符");
        }
        return name;
    }

    /**
     * 先核对元数据和名称，再多读一个字节检查实际长度，拒绝空文件及超限文件。
     *
     * @param file 待上传文件
     * @param limit 允许的最大字节数
     * @return 原始文件字节
     * @throws IOException 打开或读取上传流失败
     */
    public static byte[] read(MultipartFile file, long limit) throws IOException {
        if (file == null || file.isEmpty() || file.getSize() > limit) throw new IllegalArgumentException("文件为空或超过上传大小上限");
        filename(file.getOriginalFilename());
        try (var input = file.getInputStream()) {
            int max = (int) Math.min(limit, Integer.MAX_VALUE - 1L);
            byte[] bytes = input.readNBytes(max + 1);
            if (bytes.length == 0 || bytes.length > max) throw new IllegalArgumentException("文件为空或超过上传大小上限");
            return bytes;
        }
    }

    /**
     * 将内存文件交给统一的并发受限扫描入口。
     *
     * @param content 待扫描的文件内容
     * @return 安全、隔离或待处理结果
     */
    public Result scan(byte[] content) {
        return scan(new ByteArrayInputStream(content));
    }

    /**
     * 判断运行环境是否启用病毒扫描服务。
     *
     * @return 已配置非空 ClamD 主机时为 true
     */
    public boolean configured() {
        return properties.getAntivirusHost() != null && !properties.getAntivirusHost().isBlank();
    }

    /**
     * PING 独立于扫描队列，上传繁忙时仍可验证守护进程。
     *
     * @throws IOException 连接失败、超时或 PING 回应无效
     */
    public void testConnection() throws IOException {
        try (var socket = new Socket()) {
            socket.connect(new InetSocketAddress(properties.getAntivirusHost(), properties.getAntivirusPort()), 2000);
            socket.setSoTimeout(2000);
            socket.getOutputStream().write("zPING\0".getBytes(StandardCharsets.US_ASCII));
            byte[] expected = "PONG\0".getBytes(StandardCharsets.US_ASCII);
            if (!java.util.Arrays.equals(expected, socket.getInputStream().readNBytes(expected.length)))
                throw new java.net.ProtocolException("ClamD PING 响应无效");
        }
    }

    /**
     * 调用方持有流，ClamD 使用与普通上传相同的限流、截止时间和放行规则。
     *
     * @param content 由调用方管理关闭的文件流
     * @return 检测结论，队列已满时返回待处理
     */
    public Result scan(InputStream content) {
        if (!configured()) {
            return new Result("PENDING", "安全检测服务未配置，请在 server 的生效配置中设置 UPLOAD_ANTIVIRUS_HOST，并重建 server 容器使配置生效");
        }
        if (!admitted.tryAcquire()) return new Result("PENDING", "安全检测队列已满，请稍后重试");
        try {
            int timeout = Math.max(1000, Math.min(properties.getAntivirusTimeoutMs(), 600000));
            long start = System.nanoTime();
            // 台账等已开启事务的请求直接返回待检，不能占着连接或行锁排队。
            int wait = TransactionSynchronizationManager.isActualTransactionActive() ? 0 : timeout;
            if (!sender.tryAcquire(wait, TimeUnit.MILLISECONDS)) {
                return new Result("PENDING", "安全检测服务繁忙，请稍后重试");
            }
            try {
                int remaining = timeout - (int) TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
                if (remaining <= 0) return new Result("PENDING", "安全检测等待超时，请稍后重试");
                return scanWithClamd(content, remaining);
            } finally {
                sender.release();
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return new Result("PENDING", "安全检测已中断，请稍后重试");
        } finally {
            admitted.release();
        }
    }

    /**
     * 在统一截止时间内通过 ClamD 流协议分块发送内容，只有明确收到通过响应才允许放行。
     *
     * @param content 待检查的原始输入流
     * @param timeout 扣除排队时间后的剩余毫秒数
     * @return 通过、隔离或待检测状态及说明
     */
    private Result scanWithClamd(InputStream content, int timeout) {
        Socket socket = new Socket();
        var deadline = deadlines.schedule(() -> {
            try { socket.close(); } catch (IOException ignored) { }
        }, timeout, TimeUnit.MILLISECONDS);
        try (socket) {
            socket.connect(new InetSocketAddress(properties.getAntivirusHost(), properties.getAntivirusPort()), Math.min(timeout, 3000));
            socket.setSoTimeout(timeout);
            var output = new DataOutputStream(socket.getOutputStream());
            output.write("zINSTREAM\0".getBytes(StandardCharsets.US_ASCII));
            byte[] buffer = new byte[65536];
            for (int count; (count = content.read(buffer)) != -1;) {
                if (count == 0) continue;
                output.writeInt(count); output.write(buffer, 0, count);
            }
            output.writeInt(0); output.flush();
            var response = new ByteArrayOutputStream();
            while (response.size() < 8192) {
                int value = socket.getInputStream().read();
                if (value < 0) throw new IOException("Incomplete antivirus response");
                if (value == 0) {
                    String text = response.toString(StandardCharsets.UTF_8);
                    if ("stream: OK".equals(text)) return new Result("CLEAN", "安全检测通过");
                    if (text.startsWith("stream: ") && text.endsWith(" FOUND")) return new Result("QUARANTINED", "检测到威胁，文件已隔离");
                    return new Result("PENDING", "安全检测未完成，请稍后重试");
                }
                response.write(value);
            }
            return new Result("PENDING", "安全检测响应异常，文件尚未开放访问");
        } catch (IOException | IllegalArgumentException error) {
            return new Result("PENDING", "安全检测服务暂不可用，文件尚未开放访问");
        } finally {
            deadline.cancel(false);
        }
    }
}
