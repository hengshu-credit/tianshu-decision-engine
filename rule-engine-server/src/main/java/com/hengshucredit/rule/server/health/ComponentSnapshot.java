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
    /**
     * 当前组件最近一次探测的结论与时间，供容器级只读检查使用。
     *
     * @param status 可用、不可用或已禁用状态
     * @param checkedAt 探测完成的毫秒时间戳
     */
    private record Result(String status, long checkedAt) {}
    private final Map<String, Result> results = new LinkedHashMap<>();
    private final ObjectMapper json = new ObjectMapper();
    private final Path file;
    private boolean writeFailed;

    /**
     * 指定本副本组件探测结果的输出位置。
     *
     * @param file 状态快照文件，null 表示关闭文件写入
     */
    ComponentSnapshot(Path file) {
        this.file = file;
    }

    /**
     * 探测容器标识，仅在容器内启用临时状态文件。
     *
     * @return 与当前运行环境匹配的快照记录器
     */
    static ComponentSnapshot forContainer() {
        boolean container = Files.exists(Path.of("/.dockerenv")) || Files.exists(Path.of("/run/.containerenv"));
        return new ComponentSnapshot(container ? Path.of("/tmp/tianshu-component-checks.json") : null);
    }

    /**
     * 按组件更新状态和时间，先写临时文件再原子替换，连续写入失败只告警一次。
     *
     * @param name 组件或节点标识
     * @param status 本轮连接状态
     */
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
