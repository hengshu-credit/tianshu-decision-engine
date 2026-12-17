package com.hengshucredit.rule.server.search;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;

/**
 * 在共享日志卷上按批次持久化诊断事件。读取与追加使用不同文件锁，替换实例可以继续投递尚未确认的批次。
 */
final class EngineLogJournal {
    /**
     * 本地日志批次中的一条不可变记录，重试时复用原有节点、事件标识和发生时间。
     *
     * @param id 事件 UUID
     * @param time 事件发生的毫秒时间戳
     * @param node 来源节点标识
     * @param level 日志级别
     * @param logger 日志记录器类名
     * @param template 已核验的消息模板，可为空
     * @param exceptionType 异常类型名
     * @param traceId 可选的执行追踪号
     */
    record Entry(UUID id, long time, String node, String level, String logger, String template,
                 String exceptionType, String traceId) {
        /**
         * 投递时将落盘条目还原为运维事件，沿用原有身份和发生时间。
         *
         * @return 可供 ES 写入的事件
         */
        OperationalEvent event() {
            return OperationalEvent.engine(id, Instant.ofEpochMilli(time), node, level, logger, template, exceptionType, traceId);
        }
    }

    static final int BATCH = 100;
    private static final int MAX_BATCHES = 256;
    private static final int MAX_BYTES = 512 * 1024;
    private static final ObjectMapper JSON = new ObjectMapper();
    private final Path directory;
    private String lastBatch = "";
    private volatile int observedBatches;
    /**
     * 一批运维日志投递后的确认统计，部分成功时仅保留待确认项。
     *
     * @param attempted 本轮尝试写入的条目数
     * @param confirmed 本轮得到明确确认的条目数
     */
    record Delivery(int attempted, int confirmed) {}
    private static final Delivery IDLE = new Delivery(0, 0);

    /**
     * 绑定本机与重启后实例可复用的暂存目录。
     *
     * @param directory 日志批次和锁文件所在目录
     */
    EngineLogJournal(Path directory) { this.directory = directory; }

    /**
     * 尝试取得写锁并检查容量，满足条件后原子保存新批次。
     *
     * @param batch 等待落盘的日志记录
     * @return 写入成功时为 true，锁忙或达到容量时为 false
     * @throws IOException 本地日志批次文件或锁访问失败
     */
    boolean append(List<Entry> batch) throws IOException {
        Files.createDirectories(directory);
        try (var owner = lockFile(".write.lock"); var lock = owner.tryLock()) {
            if (lock == null || batches().size() >= MAX_BATCHES) return false;
            replace(directory.resolve(".writing"), directory.resolve(UUID.randomUUID() + ".batch"), batch);
            return true;
        } catch (OverlappingFileLockException busy) {
            return false;
        }
    }

    /**
     * 读取最近一次扫描批次目录时的数量。
     *
     * @return 上次观察到的批次数，调用本身不访问磁盘
     */
    int pendingBatches() { return observedBatches; }

    /**
     * 在独立的投递锁内轮流选取批次，仅保留尚未确认的事件，全部成功后删除原批次。
     *
     * @param publish 按输入顺序返回逐条确认结果的发送函数
     * @return 本轮尝试与确认条数，无可处理任务时为空闲结果
     * @throws IOException 本地日志批次文件或锁访问失败
     */
    Delivery deliver(Function<List<OperationalEvent>, List<Boolean>> publish) throws IOException {
        if (!Files.isDirectory(directory)) return IDLE;
        // Readers serialize separately. An ES timeout never owns the append lock.
        try (var owner = lockFile(".delivery.lock"); var lock = owner.tryLock()) {
            if (lock == null) return IDLE;
            var files = batches();
            if (files.isEmpty()) return IDLE;
            String name = files.stream().filter(f -> f.compareTo(lastBatch) > 0).findFirst().orElse(files.get(0));
            lastBatch = name;
            Path file = directory.resolve(name);
            if (Files.size(file) > MAX_BYTES) throw new IOException("引擎运维日志批次超过大小限制");
            List<Entry> entries = JSON.readValue(Files.readAllBytes(file), new TypeReference<>() {});
            if (entries.isEmpty() || entries.size() > BATCH) throw new IOException("引擎运维日志批次数量无效");
            var confirmed = publish.apply(entries.stream().map(Entry::event).toList());
            if (confirmed.size() != entries.size()) throw new IOException("引擎运维日志批次确认数量不一致");
            List<Entry> pending = new ArrayList<>();
            for (int i = 0; i < entries.size(); i++) {
                if (!Boolean.TRUE.equals(confirmed.get(i))) pending.add(entries.get(i));
            }
            if (pending.isEmpty()) Files.delete(file);
            else if (pending.size() < entries.size()) replace(directory.resolve(".retrying"), file, pending);
            return new Delivery(entries.size(), entries.size() - pending.size());
        } catch (OverlappingFileLockException busy) {
            return IDLE;
        }
    }

    /**
     * 扫描有效批次文件并刷新监控使用的缓存数量。
     *
     * @return 按文件名排序的批次列表
     * @throws IOException 本地日志批次文件或锁访问失败
     */
    private List<String> batches() throws IOException {
        try (var files = Files.newDirectoryStream(directory, "*.batch")) {
            List<String> names = new ArrayList<>();
            for (Path file : files) names.add(file.getFileName().toString());
            names.sort(String::compareTo);
            observedBatches = names.size();
            return names;
        }
    }

    /**
     * 创建或打开批次目录中的锁文件，调用方负责取得锁并关闭通道。
     *
     * @param name 写入或投递锁文件名
     * @return 可用于申请文件锁的通道
     * @throws IOException 本地日志批次文件或锁访问失败
     */
    private FileChannel lockFile(String name) throws IOException {
        return FileChannel.open(directory.resolve(name), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
    }

    /**
     * 将批次序列化到临时文件并强制同步，再原子替换正式文件。
     *
     * @param temporary 临时文件路径
     * @param destination 最终批次路径
     * @param batch 要保存的事件条目
     * @throws IOException 本地日志批次文件或锁访问失败
     */
    private static void replace(Path temporary, Path destination, List<Entry> batch) throws IOException {
        byte[] json = JSON.writeValueAsBytes(batch);
        if (json.length > MAX_BYTES) throw new IOException("引擎运维日志批次超过大小限制");
        try (var file = FileChannel.open(temporary, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING)) {
            var buffer = ByteBuffer.wrap(json);
            while (buffer.hasRemaining()) file.write(buffer);
            file.force(true);
        }
        Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }
}
