package com.hengshucredit.rule.supplier;

import com.sun.net.httpserver.HttpServer;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * 模拟供应商容器的启动入口，按命令初始化目录、导出接入配置或运行 SFTP 与 HTTP 服务。
 */
public final class Main {
    /**
     * 供应商就绪探测，短暂缓存状态库查询和收件目录访问的联合结果，避免每次探测重复连接。
     */
    private static final class Readiness {
        private long nextCheck;
        private int status = 503;

        /**
         * 通过数据库查询及实际 SFTP 读取检查服务就绪状态，三秒内复用结果。
         *
         * @param ctx 供应商服务运行上下文
         * @return 依赖均可用返回 200，否则返回 503
         */
        synchronized int check(SupplierContext ctx) {
            long now = System.nanoTime();
            if (nextCheck != 0 && now - nextCheck < 0) return status;
            status = 503;
            try (var db = ctx.db();
                    var statement = db.createStatement();
                    var rs = statement.executeQuery("SELECT 1")) {
                if (rs.next() && rs.getInt(1) == 1 && ctx.files().healthy(ctx.tenant()))
                    status = 200;
            } catch (Exception unavailable) {
                /* keep the failed readiness result */
            }
            nextCheck = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            return status;
        }
    }

    /**
     * 按命令准备目录、导出单机构绑定或启动 HTTP、SFTP 服务，并为服务注册退出清理逻辑。
     *
     * @param args 首项为模式，导出时第二项为机构标识
     * @throws Exception 初始化运行上下文或启动指定服务失败
     */
    public static void main(String[] args) throws Exception {
        String mode = args[0];
        var ctx =
                new SupplierContext(
                        Path.of("/state/app"),
                        Path.of("/srv/supplier/inbox"),
                        Path.of("/srv/supplier/reports"),
                        22084,
                        System.getenv().getOrDefault("SUPPLIER_TENANTS", "demo"),
                        mode.equals("provision"));
        switch (mode) {
            case "provision" -> {
                ctx.files().provision();
                ctx.files().provisionDemoMaterials();
            }
            case "export" ->
                    ctx.json()
                            .writerWithDefaultPrettyPrinter()
                            .writeValue(System.out, ctx.bindings(args[1]));
            case "sftp" -> {
                var ssh = ctx.files().start();
                Runtime.getRuntime()
                        .addShutdownHook(
                                new Thread(
                                        () -> {
                                            try {
                                                ssh.stop(true);
                                            } catch (Exception ignored) {
                                            }
                                        }));
                new CountDownLatch(1).await();
            }
            case "http" -> {
                HttpServer server = HttpServer.create(new InetSocketAddress(28084), 128);
                OrdinaryApi.register(server, ctx);
                PbocApi.register(server, ctx);
                var readiness = new Readiness();
                server.createContext(
                        "/health",
                        exchange -> {
                            boolean isProbe =
                                    exchange.getRequestURI().getPath().equals("/health")
                                            && exchange.getRequestMethod().equals("GET");
                            int code = isProbe ? readiness.check(ctx) : 404;
                            try (exchange) {
                                byte[] body =
                                        (code == 200 ? "ready\n" : "unavailable\n")
                                                .getBytes(StandardCharsets.US_ASCII);
                                exchange.sendResponseHeaders(code, body.length);
                                exchange.getResponseBody().write(body);
                            }
                        });
                var workers =
                        new ThreadPoolExecutor(
                                12,
                                12,
                                0,
                                TimeUnit.SECONDS,
                                new ArrayBlockingQueue<>(128),
                                new ThreadPoolExecutor.CallerRunsPolicy());
                server.setExecutor(workers);
                Runtime.getRuntime()
                        .addShutdownHook(
                                new Thread(
                                        () -> {
                                            server.stop(1);
                                            workers.shutdownNow();
                                        }));
                server.start();
            }
            default -> throw new IllegalArgumentException("Unknown service command");
        }
    }
}
