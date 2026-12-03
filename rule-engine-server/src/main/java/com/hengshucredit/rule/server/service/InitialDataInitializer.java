package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.server.testdata.InitialFieldExamples;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.DependsOn;
import org.springframework.core.io.Resource;
import org.springframework.core.io.ResourceLoader;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.stereotype.Service;

import jakarta.annotation.PostConstruct;
import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;

/**
 * Runs optional, idempotent startup data scripts after the schema has been
 * initialized, then fills missing example settings on existing built-in fields.
 */
@Service
@DependsOn("schemaSyncService")
public class InitialDataInitializer {

    private static final Logger log = LoggerFactory.getLogger(InitialDataInitializer.class);

    @Autowired
    private InitialDataProperties properties;

    @Autowired
    private ResourceLoader resourceLoader;

    @Autowired
    private DataSource dataSource;

    @PostConstruct
    public void initialize() {
        List<String> locations = properties.isEnabled() ? properties.getLocations() : List.of();
        int executed = 0;
        try (Connection connection = dataSource.getConnection()) {
            String lockName = lockName(connection.getCatalog());
            if (!acquireLock(connection, lockName)) {
                throw new IllegalStateException("等待其他 server 执行初始配置超时");
            }
            try {
                for (String location : locations) {
                    if (location == null || location.isBlank()) {
                        continue;
                    }
                    Resource resource = resourceLoader.getResource(location.trim());
                    if (!resource.exists()) {
                        throw new IllegalStateException("初始化脚本不存在: " + location);
                    }
                    ResourceDatabasePopulator populator = new ResourceDatabasePopulator();
                    populator.setSqlScriptEncoding(StandardCharsets.UTF_8.name());
                    populator.addScript(resource);
                    populator.populate(connection);
                    executed++;
                }
                connection.setAutoCommit(false);
                try {
                    int filled = InitialFieldExamples.fillMissing(connection);
                    connection.commit();
                    log.info("[InitialData] 已检查内置字段示例，补齐 {} 项", filled);
                } catch (Exception error) {
                    connection.rollback();
                    throw error;
                }
            } finally {
                releaseLock(connection, lockName);
            }
            log.info("[InitialData] 启动初始化脚本执行完成: scripts={}", executed);
        } catch (Exception e) {
            throw new IllegalStateException("启动初始化数据失败，已停止服务启动", e);
        }
    }

    public static String lockName(String database) {
        String name = "tianshu:initial-data:" + database;
        // 保留既有部署的锁名；MySQL 对命名锁有 64 字符上限。
        return name.length() <= 64 ? name : "tianshu:long-db:" + java.util.UUID.nameUUIDFromBytes(
                database.getBytes(StandardCharsets.UTF_8));
    }

    private boolean acquireLock(Connection connection, String lockName) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT GET_LOCK(?, 60)")) {
            statement.setString(1, lockName);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() && Integer.valueOf(1).equals(result.getInt(1));
            }
        }
    }

    private void releaseLock(Connection connection, String lockName) {
        try (PreparedStatement statement = connection.prepareStatement("SELECT RELEASE_LOCK(?)")) {
            statement.setString(1, lockName);
            statement.executeQuery();
        } catch (Exception e) {
            log.warn("[InitialData] 释放启动初始化锁失败: {}", e.getMessage());
        }
    }
}
