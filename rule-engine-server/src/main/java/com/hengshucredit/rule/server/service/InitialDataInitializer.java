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

/** 业务表结构就绪后按部署配置补充初始数据，支持重复启动。 */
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

    /** 启动时按配置补充缺少的初始资源。由容器在依赖注入完成后调用。 */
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

    /**
     * 构造同一数据库共用的初始化锁名。调用入口见 {@code initialize}。
     *
     * @param database 数据库
     * @return 同一数据库共用的初始化锁名
     */
    public static String lockName(String database) {
        String name = "tianshu:initial-data:" + database;
        // 保留既有部署的锁名；MySQL 对命名锁有 64 字符上限。
        return name.length() <= 64 ? name : "tianshu:long-db:" + java.util.UUID.nameUUIDFromBytes(
                database.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 申请初始化所需的数据库命名锁。供 {@code initialize} 使用。
     *
     * @param connection 当前操作使用的连接
     * @param lockName 锁名称
     * @return 本次操作是否成功
     * @throws SQLException 取得数据库初始化锁失败
     */
    private boolean acquireLock(Connection connection, String lockName) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT GET_LOCK(?, 60)")) {
            statement.setString(1, lockName);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() && Integer.valueOf(1).equals(result.getInt(1));
            }
        }
    }

    /**
     * 释放当前连接持有的初始化锁。供 {@code initialize} 使用。
     *
     * @param connection 当前操作使用的连接
     * @param lockName 锁名称
     */
    private void releaseLock(Connection connection, String lockName) {
        try (PreparedStatement statement = connection.prepareStatement("SELECT RELEASE_LOCK(?)")) {
            statement.setString(1, lockName);
            statement.executeQuery();
        } catch (Exception e) {
            log.warn("[InitialData] 释放启动初始化锁失败: {}", e.getMessage());
        }
    }
}
