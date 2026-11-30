package com.hengshucredit.rule.supplier;

import com.sun.net.httpserver.HttpServer;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

public final class Main {
    private static final class Readiness {
        private long nextCheck;
        private int status = 503;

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
            case "provision" -> ctx.files().provision();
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
