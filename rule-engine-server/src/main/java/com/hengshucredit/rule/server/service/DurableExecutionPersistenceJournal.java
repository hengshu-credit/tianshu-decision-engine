package com.hengshucredit.rule.server.service;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Collections;
import java.util.List;

/**
 * 数据库和数据库 outbox 同时不可写时的本地写前日志。
 * 每条记录先 fsync，再允许请求链路结束；恢复后由执行持久化线程逐条重放。
 */
@Service
public class DurableExecutionPersistenceJournal implements AutoCloseable {
    /** 初始化持久化执行持久化持久化日志的运行参数。 */
    public DurableExecutionPersistenceJournal() { }

    /**
     * 为独立业务恢复队列复用已有校验、fsync、目录锁及检查点协议。
     *
     * @param directory 文件所在目录
     */
    DurableExecutionPersistenceJournal(String directory) { this.directory = directory; }
    private static final String DEFAULT_FILE = "execution-persistence.ndjson";
    private static final long READ_BATCH_BYTES = 16 * 1024 * 1024L;
    private static final java.util.Set<Path> OWNED_DIRECTORIES = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(DurableExecutionPersistenceJournal.class);

    @Value("${rule-engine.execution-persistence.journal-enabled:true}")
    private boolean enabled = true;
    @Value("${rule-engine.execution-persistence.journal-dir:./logs/execution-persistence-journal}")
    private String directory = "./logs/execution-persistence-journal";
    @Value("${rule-engine.execution-persistence.journal-max-entry-bytes:10485760}")
    private long maxEntryBytes = 10 * 1024 * 1024L;
    private Path file;
    private JournalReplayProgress replayProgress;
    private Path ownedDirectory;
    private FileChannel ownershipChannel;
    private FileLock ownershipLock;
    private String status = "NOT_INITIALIZED";
    // 本实例成功 force 的字节边界，不表示历史请求是否已经收到确认。
    private long confirmedBytes;
    private Long failureOffset;
    private String failureReason;

    /** 初始化本地持久化目录并确认实例持有使用权。由容器在依赖注入完成后调用。 */
    @PostConstruct
    public synchronized void initialize() { initialize(false); }

    /**
     * 初始化本地持久化目录并确认实例持有使用权。供 {@code append} 使用。
     *
     * @param recoveringPeer 是否恢复中对端
     */
    private synchronized void initialize(boolean recoveringPeer) {
        if (!"NOT_INITIALIZED".equals(status)) return;
        if (!enabled) {
            status = "DISABLED";
            return;
        }
        try {
            if (maxEntryBytes <= 0) throw new IOException("journal 单条字节上限必须为正");
            Path dir = Path.of(directory).toAbsolutePath().normalize();
            Files.createDirectories(dir);
            dir = dir.toRealPath();
            file = dir.resolve(DEFAULT_FILE);
            // 某些平台关闭同文件的其他 channel 会释放 JVM 所持锁，先在进程内拒绝重复打开。
            if (!OWNED_DIRECTORIES.add(dir)) {
                if (recoveringPeer) status = "OWNERSHIP_CONFLICT";
                else fail("OWNERSHIP_CONFLICT", null, new IOException("journal 目录已被本进程其他实例占用"));
                return;
            }
            ownedDirectory = dir;
            // 锁文件不会被替换或删除；ndjson 原子替换期间仍保持目录所有权。
            ownershipChannel = FileChannel.open(dir.resolve(DEFAULT_FILE + ".lock"),
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            try {
                ownershipLock = ownershipChannel.tryLock();
            } catch (OverlappingFileLockException occupied) {
                fail("OWNERSHIP_CONFLICT", null, occupied);
                releaseOwnership();
                return;
            }
            if (ownershipLock == null) {
                if (recoveringPeer) status = "OWNERSHIP_CONFLICT";
                else fail("OWNERSHIP_CONFLICT", null, new IOException("journal 目录已被其他进程占用"));
                releaseOwnership();
                return;
            }
            replayProgress = new JournalReplayProgress(file);
            if (Files.exists(file)) {
                try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
                    long size = channel.size();
                    if (size > 0) {
                        ByteBuffer lastByte = ByteBuffer.allocate(1);
                        if (channel.read(lastByte, size - 1) != 1) throw new IOException("无法读取 journal 尾部");
                        if (lastByte.array()[0] != '\n') {
                            fail("RECOVERY_REQUIRED", size, new IOException("journal 尾部记录未完整结束，原字节已保留"));
                        }
                    }
                    if (!"RECOVERY_REQUIRED".equals(status)) {
                        channel.force(true);
                        confirmedBytes = size;
                    }
                }
            }
            try {
                replayProgress.restore();
            } catch (IOException invalidProgress) {
                fail("RECOVERY_REQUIRED", 0L, invalidProgress);
                return;
            }
            if (!Files.exists(file)) confirmedBytes = 0;
            if ("NOT_INITIALIZED".equals(status)) status = "READY";
        } catch (IOException error) {
            fail("INITIALIZATION_FAILED", null, error);
            releaseOwnership();
        }
    }

    /**
     * 借用已退出副本的目录锁。每个目录处理一批即释放，原副本重新启动时可重新取得写入权。
     *
     * @param replay 接收处理结果的回调
     * @return 同级节点列表
     */
    List<java.util.Map<String,Object>> replaySiblings(java.util.function.Consumer<DurableExecutionPersistenceJournal> replay) {
        var observed = new java.util.ArrayList<java.util.Map<String,Object>>();
        if (!enabled) return List.of();
        Path primary = Path.of(directory).toAbsolutePath().normalize();
        Path parent = primary.getParent();
        if (parent == null || !Files.isDirectory(parent)) return List.of();
        try (var directories = Files.list(parent)) {
            for (Path dir : directories.filter(path -> !path.equals(primary) && Files.isRegularFile(path.resolve(DEFAULT_FILE))).toList()) {
                try (var peer = new DurableExecutionPersistenceJournal(dir.toString())) {
                    peer.maxEntryBytes = maxEntryBytes;
                    peer.initialize(true);
                    if (peer.readable()) {
                        replay.accept(peer);
                        observed.add(peer.snapshot());
                    }
                }
            }
        } catch (IOException error) {
            log.warn("扫描已退出副本的恢复目录失败，将在下一轮重试", error);
        }
        return List.copyOf(observed);
    }

    /**
     * 追加恢复事件并等待数据落盘。调用入口见 {@code DecisionExecutionPersistence.storeForRecovery}。
     *
     * @param entry 当前条目
     * @return 本次操作是否成功
     */
    public synchronized boolean append(Entry entry) {
        if ("OWNERSHIP_CONFLICT".equals(status)) {
            status = "NOT_INITIALIZED";
            initialize(true);
        }
        if (!available() || JournalRecordReader.validate(entry) != null) return false;
        long offset = confirmedBytes;
        try {
            byte[] bytes = JournalRecordReader.encode(entry);
            if (bytes.length > maxEntryBytes || maxEntryBytes <= 0) return false;
            offset = Files.exists(file) ? Files.size(file) : 0;
            writeAndForce(bytes);
            confirmedBytes = offset + bytes.length;
            return true;
        } catch (IOException error) {
            fail("WRITE_FAILED", offset, error);
            return false;
        }
    }

    /**
     * 写入文件后强制刷新到底层存储。调用入口见 {@code append}。
     *
     * @param bytes 原始字节序列
     * @throws IOException 写入或替换持久化日志失败
     */
    void writeAndForce(byte[] bytes) throws IOException {
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.CREATE,
                StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
            ByteBuffer buffer = ByteBuffer.wrap(bytes);
            while (buffer.hasRemaining()) channel.write(buffer);
            channel.force(true);
        }
    }

    /**
     * 读取持久化执行持久化持久化日志。调用入口见 {@code AsyncListActionService.drainJournal}。
     *
     * @param limit 本次读取的数量上限
     * @return 待恢复的日志记录
     */
    public synchronized List<Entry> read(int limit) {
        JournalRecordReader.Batch batch = readBatch(limit, Math.max(READ_BATCH_BYTES, maxEntryBytes));
        return batch == null ? List.of() : batch.records().stream().map(JournalRecordReader.Record::entry).toList();
    }

    /**
     * 读取一批待恢复的执行事件。供 {@code read} 使用。
     *
     * @param limit 本次读取的数量上限
     * @param byteBudget 字节预算
     * @return 批次，无可用值时返回 null
     */
    private JournalRecordReader.Batch readBatch(int limit, long byteBudget) {
        if (!readable() || file == null || limit <= 0) return null;
        if (!Files.exists(file)) {
            if (confirmedBytes > 0 && "READY".equals(status)) {
                fail("RECOVERY_REQUIRED", null, new IOException("journal 数据文件意外缺失"));
            }
            return null;
        }
        JournalRecordReader.Batch batch = JournalRecordReader.read(file, replayProgress.offset(), limit, byteBudget, maxEntryBytes);
        if ((batch.outcome() == JournalRecordReader.Outcome.CORRUPT
                || batch.outcome() == JournalRecordReader.Outcome.INCOMPLETE_TAIL
                || batch.outcome() == JournalRecordReader.Outcome.IO_ERROR) && "READY".equals(status)) {
            fail("RECOVERY_REQUIRED", batch.failureOffset(), new IOException(batch.reason()));
        }
        return batch;
    }

    /**
     * 单个恢复消费者按读取顺序确认；空replacement只推进持久进度，不重写未处理尾部。
     *
     * @param prefixCount 前缀数量
     * @param replacement 替换值
     */
    public synchronized void replacePrefix(int prefixCount, List<Entry> replacement) {
        if (!readable() || file == null || !Files.exists(file) || prefixCount < 0) return;
        List<Entry> safe = replacement == null ? Collections.emptyList() : replacement;
        JournalRecordReader.Batch batch = readBatch(Math.max(1, prefixCount), Math.max(READ_BATCH_BYTES, maxEntryBytes));
        if (batch == null || batch.records().size() != prefixCount) return;
        long nextOffset = prefixCount == 0 ? batch.safeEndOffset() : batch.records().get(prefixCount - 1).endOffset();
        if (safe.isEmpty()) {
            try {
                replayProgress.acknowledge(nextOffset);
                if (!Files.exists(file)) confirmedBytes = 0;
            } catch (IOException error) {
                fail("REPLACEMENT_FAILED", nextOffset, error);
            }
            return;
        }
        if (!available()) return;
        Path temp = file.resolveSibling(file.getFileName() + ".prefix.tmp");
        try {
            try (FileChannel input = FileChannel.open(file, StandardOpenOption.READ);
                 FileChannel output = FileChannel.open(temp, StandardOpenOption.CREATE,
                         StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
                for (Entry entry : safe) {
                    writeReplacementEntry(output, entry);
                }
                input.position(nextOffset);
                ByteBuffer bytes = ByteBuffer.allocate(8192);
                while (input.read(bytes) > 0) {
                    bytes.flip();
                    while (bytes.hasRemaining()) output.write(bytes);
                    bytes.clear();
                }
                output.force(true);
            }
            replaceAtomically(temp);
            replayProgress.resetAfterReplacement();
            confirmedBytes = Files.size(file);
        } catch (IOException error) {
            // 不降级非原子覆盖；原文件与已生成的暂存字节都保留供恢复诊断。
            fail("REPLACEMENT_FAILED", null, error);
        } finally {
            if (available()) {
                try { Files.deleteIfExists(temp); } catch (IOException ignored) { }
            }
        }
    }

    /**
     * 使用新内容替换当前日志文件。
     *
     * @param remaining 剩余
     */
    public synchronized void replace(List<Entry> remaining) {
        if (!available() || file == null) return;
        List<Entry> safe = remaining == null ? Collections.emptyList() : remaining;
        Path temp = file.resolveSibling(file.getFileName() + ".tmp");
        try {
            try (FileChannel channel = FileChannel.open(temp, StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
                for (Entry entry : safe) writeReplacementEntry(channel, entry);
                channel.force(true);
            }
            replaceAtomically(temp);
            replayProgress.resetAfterReplacement();
            confirmedBytes = Files.size(file);
        } catch (IOException error) {
            fail("REPLACEMENT_FAILED", null, error);
        }
    }

    /**
     * 取得日志位置及健康状态。
     *
     * @return 日志位置及健康状态
     */
    public synchronized java.util.Map<String, Object> snapshot() {
        JournalRecordReader.Batch sample = available() ? readBatch(10000, READ_BATCH_BYTES) : null;
        java.util.Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("enabled", enabled);
        result.put("status", status);
        result.put("available", available());
        result.put("readable", readable());
        result.put("confirmedBytes", confirmedBytes);
        result.put("replayedBytes", replayProgress == null ? null : replayProgress.offset());
        result.put("failureOffset", failureOffset);
        result.put("failureReason", failureReason);
        result.put("path", file == null ? directory : file.toString());
        try { result.put("bytes", file == null || !Files.exists(file) ? 0L : Files.size(file)); }
        catch (IOException ignored) { result.put("bytes", null); }
        result.put("pending", !available() ? null : sample == null ? 0 : sample.records().size());
        result.put("pendingTruncated", !available() ? null : sample != null && sample.outcome() == JournalRecordReader.Outcome.LIMIT);
        // 以下完整性信息只描述本次有界采样，不能据此断言尚未扫描的整份文件已校验。
        Integer verified = !available() ? null : sample == null ? 0
                : (int) sample.records().stream().filter(JournalRecordReader.Record::checksumVerified).count();
        Integer legacy = verified == null ? null : sample == null ? 0 : sample.records().size() - verified;
        boolean truncated = sample != null && sample.outcome() == JournalRecordReader.Outcome.LIMIT;
        String integrity = verified == null || (verified == 0 && legacy == 0 && truncated) ? "UNKNOWN"
                : verified == 0 && legacy == 0 ? "EMPTY"
                : verified == 0 ? "LEGACY_UNVERIFIED" : legacy == 0 ? "VERIFIED" : "MIXED";
        result.put("integritySampleStatus", integrity);
        result.put("sampleVerifiedRecords", verified);
        result.put("sampleLegacyRecords", legacy);
        result.put("integritySampleTruncated", !available() ? null : truncated);
        return result;
    }

    /**
     * 将保留事件写入新的日志文件。供 {@code replace} 使用。
     *
     * @param channel 通道
     * @param entry 当前条目
     * @throws IOException 写入或替换持久化日志失败
     */
    private void writeReplacementEntry(FileChannel channel, Entry entry) throws IOException {
        String invalid = JournalRecordReader.validate(entry);
        if (invalid != null) throw new IOException(invalid);
        byte[] encoded = JournalRecordReader.encode(entry);
        if (maxEntryBytes <= 0 || encoded.length > maxEntryBytes) {
            throw new IOException("journal 替换记录含摘要封装后超过字节上限");
        }
        ByteBuffer bytes = ByteBuffer.wrap(encoded);
        while (bytes.hasRemaining()) channel.write(bytes);
    }

    /**
     * 原子替换目标文件，避免读取部分更新的内容。调用入口见 {@code replace}。
     *
     * @param source 读取的源路径
     * @throws IOException 写入或替换持久化日志失败
     */
    void replaceAtomically(Path source) throws IOException {
        Files.move(source, file, java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    }

    /**
     * 判断当前记录能否用于恢复。
     *
     * @return 满足条件时返回 true，否则返回 false
     */
    private boolean readable() {
        return enabled && !"CLOSED".equals(status) && ownershipLock != null && ownershipLock.isValid();
    }

    /**
     * 判断持久化执行持久化持久化日志是否可用。
     *
     * @return 持久化执行持久化持久化日志是否可用
     */
    private boolean available() {
        return "READY".equals(status) && readable();
    }

    /**
     * 保留不可继续写入或读取日志时的错误。供 {@code append} 使用。
     *
     * @param state 当前处理状态
     * @param offset 起始偏移量
     * @param error 捕获的{@code Throwable}，用于保留原始失败原因
     */
    private void fail(String state, Long offset, Throwable error) {
        status = state;
        failureOffset = offset;
        failureReason = error.getClass().getSimpleName() + ": " + error.getMessage();
        log.error("执行 journal 不可写，状态={}，位置={}，原因={}", state, offset, failureReason);
    }

    /** 释放当前实例持有的日志目录锁。供 {@code close} 使用。 */
    private void releaseOwnership() {
        try {
            if (ownershipLock != null && ownershipLock.isValid()) ownershipLock.release();
        } catch (IOException error) {
            log.warn("释放执行 journal 文件锁失败", error);
        } finally {
            ownershipLock = null;
            try {
                if (ownershipChannel != null) ownershipChannel.close();
            } catch (IOException error) {
                log.warn("关闭执行 journal 所有权通道失败", error);
            } finally {
                ownershipChannel = null;
                if (ownedDirectory != null) OWNED_DIRECTORIES.remove(ownedDirectory);
                ownedDirectory = null;
            }
        }
    }

    /** 关闭持久化执行持久化持久化日志，释放运行期间持有的资源。 */
    @PreDestroy
    @Override
    public synchronized void close() {
        status = "CLOSED";
        releaseOwnership();
    }

    /**
     * 封装持久化执行持久化持久化日志使用的条目。
     *
     * @param eventId 事件主键
     * @param logJson 日志的JSON文本
     * @param definitionJson 规则定义的JSON文本
     * @param success 本次处理是否成功
     * @param costTimeMs 本次调用耗时，单位为毫秒
     * @param errorMessage 失败的具体说明
     * @param projectId 业务所属项目的主键
     * @param projectCode 项目编码
     * @param authId 鉴权账户主键
     * @param authCode 鉴权账户编码
     * @param authType 调用方使用的鉴权方式
     * @param tokenId 令牌记录主键
     * @param tokenCode 令牌编码
     * @param authPhase 鉴权阶段
     * @param logPending 是否日志待处理
     * @param billingPending 是否计费待处理
     * @param billingSnapshotJson 计费快照的JSON文本
     */
    public record Entry(String eventId, String logJson, String definitionJson,
                        boolean success, Long costTimeMs, String errorMessage,
                        Long projectId, String projectCode, Long authId,
                        String authCode, String authType, Long tokenId,
                        String tokenCode, String authPhase,
                        boolean logPending, boolean billingPending, String billingSnapshotJson) {
        /**
         * 历史 journal 没有计费快照，保留旧构造入口与读取兼容。
         *
         * @param eventId 事件主键
         * @param logJson 日志的JSON文本
         * @param definitionJson 规则定义的JSON文本
         * @param success 本次处理是否成功
         * @param costTimeMs 本次调用耗时，单位为毫秒
         * @param errorMessage 失败的具体说明
         * @param projectId 业务所属项目的主键
         * @param projectCode 项目编码
         * @param authId 鉴权账户主键
         * @param authCode 鉴权账户编码
         * @param authType 调用方使用的鉴权方式
         * @param tokenId 令牌记录主键
         * @param tokenCode 令牌编码
         * @param authPhase 鉴权阶段
         * @param logPending 是否日志待处理
         * @param billingPending 是否计费待处理
         */
        public Entry(String eventId, String logJson, String definitionJson,
                     boolean success, Long costTimeMs, String errorMessage,
                     Long projectId, String projectCode, Long authId,
                     String authCode, String authType, Long tokenId,
                     String tokenCode, String authPhase,
                     boolean logPending, boolean billingPending) {
            this(eventId, logJson, definitionJson, success, costTimeMs, errorMessage,
                    projectId, projectCode, authId, authCode, authType, tokenId,
                    tokenCode, authPhase, logPending, billingPending, null);
        }
    }
}
