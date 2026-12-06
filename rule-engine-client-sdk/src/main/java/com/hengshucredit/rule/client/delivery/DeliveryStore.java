package com.hengshucredit.rule.client.delivery;

import com.hengshucredit.rule.model.PlatformCode;
import com.hengshucredit.rule.model.PlatformException;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Base64;
import java.util.HexFormat;

/** Single local owner. JDBC autocommit and WRITE_DELAY=0 persist acceptance before returning. */
final class DeliveryStore implements AutoCloseable {
    private final Connection db;

    record Row(String orderKey, String ruleCode, String body, String phase, String traceId,
               long deadline, int attempts, Long firstSend, String detail, String result, String resultDigest) {
        boolean terminal() {
            return "SUCCEEDED".equals(phase) || "FAILED".equals(phase) || "REVIEW".equals(phase);
        }

        boolean verifiedResult() {
            return traceId != null && result != null && resultDigest != null
                    && resultDigest.equals(checksum(orderKey, ruleCode, traceId, result));
        }
    }

    DeliveryStore(Path directory, byte[] key, String destination) {
        if (key == null || key.length != 32) throw new IllegalArgumentException("本地订单库需要独立的 32 字节密钥");
        Path path = directory.toAbsolutePath().normalize().resolve("orders");
        if (path.toString().contains(";")) throw new IllegalArgumentException("订单目录不能包含分号");
        try {
            Files.createDirectories(path.getParent());
            String password = Base64.getEncoder().encodeToString(key);
            db = DriverManager.getConnection("jdbc:h2:file:" + path
                    + ";CIPHER=AES;WRITE_DELAY=0;TRACE_LEVEL_FILE=0;DB_CLOSE_ON_EXIT=FALSE", "orders", password + " " + password);
            try (var ddl = db.createStatement()) {
                // H2 denies other processes by its file lock; also deny another delivery owner in this JVM.
                ddl.execute("SET EXCLUSIVE 1");
                ddl.execute("CREATE TABLE IF NOT EXISTS destination COMMENT '客户端订单库绑定的上游身份' (id INT PRIMARY KEY COMMENT '唯一投递身份配置',"
                        + " target VARCHAR NOT NULL COMMENT '上游服务地址及稳定调用身份')");
                ddl.execute("""
                        CREATE TABLE IF NOT EXISTS orders COMMENT '加密保存的客户端待交付请求及结果' (
                            order_key VARCHAR PRIMARY KEY COMMENT '调用方稳定订单号',
                            rule_code VARCHAR NOT NULL COMMENT '原始规则编码',
                            body CLOB NOT NULL COMMENT '原始请求的规范化 JSON',
                            phase VARCHAR NOT NULL COMMENT '客户端投递及查询状态',
                            trace_id VARCHAR COMMENT '上游受理后返回的追踪号',
                            deadline BIGINT NOT NULL COMMENT '停止自动投递的毫秒时间戳',
                            attempts INT DEFAULT 0 NOT NULL COMMENT '已开始的网络尝试次数',
                            first_send BIGINT COMMENT '首次可能已被上游接收的发送时间戳',
                            next_at BIGINT NOT NULL COMMENT '下次允许尝试的毫秒时间戳',
                            detail VARCHAR COMMENT '最近状态说明',
                            result CLOB COMMENT '已核实的服务端结果 JSON'
                        )
                        """);
                ddl.execute("ALTER TABLE orders ADD COLUMN IF NOT EXISTS result_digest CHAR(64) "
                        + "COMMENT '绑定订单号、规则编码、上游追踪号及完整结果原文的 SHA-256 校验值'");
                ddl.execute("CREATE INDEX IF NOT EXISTS orders_due ON orders(next_at, phase)");
                try (var previous = ddl.executeQuery("SELECT target FROM destination WHERE id=1")) {
                    if (previous.next()) {
                        if (!destination.equals(previous.getString(1))) throw new IllegalStateException("订单库已绑定其他上游或调用身份");
                    } else {
                        execute("INSERT INTO destination(id,target) VALUES (1,?)", destination);
                    }
                }
            } catch (RuntimeException | SQLException failure) {
                db.close();
                throw failure;
            }
        } catch (IOException | SQLException error) {
            throw unavailable();
        }
    }

    synchronized Row accept(String key, String rule, String body, long now, long deadline) {
        Row existing = get(key, now);
        if (existing != null) {
            if (!rule.equals(existing.ruleCode()) || !body.equals(existing.body())) {
                throw new PlatformException(PlatformCode.IDEMPOTENCY_CONFLICT, "该订单号已用于其他规则或请求内容");
            }
            return existing;
        }
        execute("INSERT INTO orders(order_key,rule_code,body,phase,next_at,deadline) VALUES(?,?,?,'QUEUED',?,?)",
                key, rule, body, now, deadline);
        return new Row(key, rule, body, "QUEUED", null, deadline, 0, null, null, null, null);
    }

    synchronized Row get(String key, long now) {
        Row row = query("SELECT * FROM orders WHERE order_key=?", key);
        if (row != null && !row.terminal() && expireIfDue(row, now)) {
            return query("SELECT * FROM orders WHERE order_key=?", key);
        }
        return row;
    }

    private boolean expireIfDue(Row row, long now) {
        if (row.deadline() <= now) {
            boolean unsent = row.firstSend() == null && row.traceId() == null;
            finish(row, unsent ? "FAILED" : "REVIEW", row.traceId(),
                    unsent ? "等待投递超时，尚未向服务端发起请求" : "超过自动处理期限，请核对原订单与上游执行记录", null, Long.MAX_VALUE);
            return true;
        }
        if ("QUEUED".equals(row.phase()) && row.firstSend() != null && now < row.firstSend()) {
            finish(row, "REVIEW", null, "系统时钟已回退，无法核实服务器回执保留期，请核对原订单", null, Long.MAX_VALUE);
            return true;
        }
        return false;
    }

    synchronized Row next(long now) {
        Row row = query("SELECT * FROM orders WHERE next_at<=? AND phase IN ('QUEUED','POLLING','FETCHING_RESULT') "
                + "ORDER BY next_at,order_key LIMIT 1", now);
        if (row == null) return null;
        if (expireIfDue(row, now)) return null;
        execute("UPDATE orders SET attempts=attempts+1, first_send=CASE WHEN phase='QUEUED' THEN COALESCE(first_send,?)"
                + " ELSE first_send END WHERE order_key=?", now, row.orderKey());
        return row;
    }

    synchronized void unsentOnFirstAttempt(Row row) {
        if (row.firstSend() == null && "QUEUED".equals(row.phase())) {
            execute("UPDATE orders SET first_send=NULL WHERE order_key=?", row.orderKey());
        }
    }

    synchronized void finish(Row row, String phase, String trace, String detail, String result, long next) {
        String key = row.orderKey();
        String digest = "SUCCEEDED".equals(phase) ? checksum(key, row.ruleCode(), trace, result) : null;
        // A reader may have marked the deadline while HTTP was in flight. Retain a late trace,
        // but only a verified success can resolve REVIEW automatically.
        execute("UPDATE orders SET phase=?,trace_id=?,detail=?,result=?,result_digest=?,next_at=? WHERE order_key=?"
                        + " AND (phase IN ('QUEUED','POLLING','FETCHING_RESULT') OR (phase='REVIEW' AND ?='SUCCEEDED'))",
                phase, trace, detail, result, digest, next, key, phase);
        if (trace != null) execute("UPDATE orders SET trace_id=? WHERE order_key=? AND phase='REVIEW' AND trace_id IS NULL", trace, key);
    }

    synchronized Row quarantineResult(String key) {
        // A broken binding makes the stored trace unsuitable for lookup. Keep the encrypted raw result for investigation.
        execute("UPDATE orders SET phase='REVIEW',trace_id=NULL,detail=?,next_at=? WHERE order_key=? AND phase='SUCCEEDED'",
                "本地结果与订单的绑定无法验证，请按原订单号核实", Long.MAX_VALUE, key);
        return query("SELECT * FROM orders WHERE order_key=?", key);
    }

    private static String checksum(String key, String rule, String trace, String result) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            for (String field : new String[]{key, rule, trace, result}) {
                byte[] utf8 = field.getBytes(StandardCharsets.UTF_8);
                digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(utf8.length).array());
                digest.update(utf8);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("JVM 缺少 SHA-256", error);
        }
    }

    private Row query(String sql, Object... args) {
        try (var statement = prepare(sql, args); ResultSet row = statement.executeQuery()) {
            return row.next() ? new Row(row.getString("order_key"), row.getString("rule_code"), row.getString("body"),
                    row.getString("phase"), row.getString("trace_id"), row.getLong("deadline"), row.getInt("attempts"),
                    row.getObject("first_send", Long.class), row.getString("detail"), row.getString("result"),
                    row.getString("result_digest")) : null;
        } catch (SQLException error) { throw unavailable(); }
    }

    private void execute(String sql, Object... args) {
        try (var statement = prepare(sql, args)) {
            statement.executeUpdate();
        } catch (SQLException error) { throw unavailable(); }
    }

    private PreparedStatement prepare(String sql, Object[] args) throws SQLException {
        PreparedStatement statement = db.prepareStatement(sql);
        for (int i = 0; i < args.length; i++) statement.setObject(i + 1, args[i]);
        return statement;
    }

    private static PlatformException unavailable() {
        return new PlatformException(PlatformCode.SERVICE_UNAVAILABLE, "本地订单库不可用，受理状态未确认，请保留原订单号查询或重试");
    }

    @Override public synchronized void close() {
        try { db.close(); } catch (SQLException error) { throw unavailable(); }
    }
}
