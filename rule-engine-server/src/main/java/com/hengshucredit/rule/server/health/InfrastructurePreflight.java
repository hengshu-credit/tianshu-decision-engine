package com.hengshucredit.rule.server.health;

import com.hengshucredit.rule.server.sftp.DefaultSftpClient;
import com.mysql.cj.jdbc.MysqlDataSource;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import java.time.Duration;
import java.util.Map;

/** 发布包的短生命周期检查入口。避开 Spring 初始化、DDL、订阅和业务任务。 */
public final class InfrastructurePreflight {
    /**
     * 限制实例化，部署前检查统一从静态入口执行。
     */
    private InfrastructurePreflight() {}

    /**
     * 按部署角色检查依赖，SDK 只检查 Redis，服务端追加 MySQL 和 SFTP，首次空库可延后内置 SFTP 检查。
     *
     * @param env 服务启动环境
     * @return 通过返回零，失败输出组件名并返回一
     */
    public static int run(Map<String, String> env) {
        boolean sdk = "sdk".equals(env.get("TIANSHU_PROBE_ROLE"));
        String component = sdk ? "redis" : "mysql";
        try {
            boolean bootstrap = !sdk && mysql(env);
            component = "redis";
            redis(env);
            if (!sdk) {
                component = "sftp";
                // 首次空库尚无 SFTP 认证策略表，必须在 server 建表后核对该副本的认证结果。
                if (bootstrap && "sftp".equals(env.get("ENGINE_SFTP_HOST"))) {
                    System.out.println("CHECK_PENDING=sftp");
                } else {
                    new DefaultSftpClient(required(env, "ENGINE_SFTP_HOST"), port(env, "ENGINE_SFTP_PORT"),
                            required(env, "ENGINE_SFTP_USERNAME"), required(env, "ENGINE_SFTP_PASSWORD"),
                            required(env, "ENGINE_SFTP_HOST_FINGERPRINT")).preflight();
                }
            }
            System.out.println("CHECK_OK=" + (sdk ? "sdk" : "server"));
            return 0;
        } catch (Exception failed) {
            System.out.println("CHECK_FAILED=" + component);
            return 1;
        }
    }

    /**
     * 按部署参数验证 MySQL 连接和查询能力，首次安装时同时探测是否为空库。
     *
     * @param env 服务启动环境
     * @return 仅首次部署且目标库没有表时为 true
     * @throws Exception 连接、查询或必要配置校验失败
     */
    private static boolean mysql(Map<String, String> env) throws Exception {
        var source = new MysqlDataSource();
        source.setServerName(required(env, "MYSQL_HOST"));
        source.setPortNumber(port(env, "MYSQL_PORT"));
        source.setDatabaseName(required(env, "MYSQL_DATABASE"));
        source.setConnectTimeout(5000);
        source.setSocketTimeout(5000);
        try (var db = source.getConnection(required(env, "MYSQL_USERNAME"), required(env, "MYSQL_PASSWORD"));
             var query = db.createStatement()) {
            query.setQueryTimeout(5);
            try (var rows = query.executeQuery("SELECT 1")) {
                if (!rows.next() || rows.getInt(1) != 1) throw new IllegalStateException();
            }
            if (!"true".equals(env.get("TIANSHU_FIRST_INSTALL"))) return false;
            try (var tables = query.executeQuery("SHOW TABLES")) {
                return !tables.next();
            }
        }
    }

    /**
     * 按配置的密码和数据库编号建立 Redis 连接，核对 PING 回应后关闭客户端。
     *
     * @param env 服务启动环境
     * @throws IllegalStateException 未收到 PONG
     */
    private static void redis(Map<String, String> env) {
        var uri = RedisURI.Builder.redis(required(env, "REDIS_HOST"), port(env, "REDIS_PORT"))
                .withPassword(required(env, "REDIS_PASSWORD").toCharArray())
                .withDatabase(Integer.parseInt(env.getOrDefault("REDIS_DATABASE", "0")))
                .withTimeout(Duration.ofSeconds(5)).build();
        var client = RedisClient.create(uri);
        try (var connection = client.connect()) {
            if (!"PONG".equals(connection.sync().ping())) throw new IllegalStateException();
        } finally {
            client.shutdown();
        }
    }

    /**
     * 从指定环境配置读取端口并限定在 1 至 65535。
     *
     * @param env 服务启动环境
     * @param key 端口环境变量名
     * @return 通过范围检查的端口号
     */
    private static int port(Map<String, String> env, String key) {
        int value = Integer.parseInt(required(env, key));
        if (value < 1 || value > 65535) throw new IllegalArgumentException();
        return value;
    }

    /**
     * 读取部署检查所需的非空配置，缺失时仅报告键名。
     *
     * @param env 服务启动环境
     * @param key 必填的环境变量名
     * @return 未经改写的配置值
     */
    private static String required(Map<String, String> env, String key) {
        String value = env.get(key);
        if (value == null || value.isBlank()) throw new IllegalArgumentException(key);
        return value;
    }
}
