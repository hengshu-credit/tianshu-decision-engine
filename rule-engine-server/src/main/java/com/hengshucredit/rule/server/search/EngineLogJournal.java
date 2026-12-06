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

/** Immutable batches on the server log volume. A replacement replica can deliver its predecessor's files. */
final class EngineLogJournal {
    record Entry(UUID id, long time, String node, String level, String logger, String template,
                 String exceptionType, String traceId) {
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
    record Delivery(int attempted, int confirmed) {}
    private static final Delivery IDLE = new Delivery(0, 0);

    EngineLogJournal(Path directory) { this.directory = directory; }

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

    int pendingBatches() { return observedBatches; }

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

    private List<String> batches() throws IOException {
        try (var files = Files.newDirectoryStream(directory, "*.batch")) {
            List<String> names = new ArrayList<>();
            for (Path file : files) names.add(file.getFileName().toString());
            names.sort(String::compareTo);
            observedBatches = names.size();
            return names;
        }
    }

    private FileChannel lockFile(String name) throws IOException {
        return FileChannel.open(directory.resolve(name), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
    }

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
