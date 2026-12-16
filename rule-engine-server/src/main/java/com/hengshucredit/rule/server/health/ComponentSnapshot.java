package com.hengshucredit.rule.server.health;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.LoggerFactory;

/** 容器内的最新探测结果。只保存组件标识、状态和完成时间，供 docker exec 只读核验。 */
final class ComponentSnapshot {
    private record Result(String status, long checkedAt) {}
    private final Map<String, Result> results = new LinkedHashMap<>();
    private final ObjectMapper json = new ObjectMapper();
    private final Path file;
    private boolean writeFailed;

    ComponentSnapshot(Path file) {
        this.file = file;
    }

    static ComponentSnapshot forContainer() {
        boolean container = Files.exists(Path.of("/.dockerenv")) || Files.exists(Path.of("/run/.containerenv"));
        return new ComponentSnapshot(container ? Path.of("/tmp/tianshu-component-checks.json") : null);
    }

    synchronized void record(String name, String status) {
        if (file == null) return;
        results.put(name, new Result(status, System.currentTimeMillis()));
        try {
            Path tmp = Files.createTempFile(file.getParent(), ".tianshu-checks-", ".tmp");
            try {
                json.writeValue(tmp.toFile(), results);
                Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(tmp);
            }
            writeFailed = false;
        } catch (IOException | RuntimeException error) {
            if (!writeFailed) LoggerFactory.getLogger(ComponentSnapshot.class)
                    .warn("组件状态写入失败，请检查容器临时目录权限及空间 cause={}", error.getClass().getSimpleName());
            writeFailed = true;
        }
    }
}
