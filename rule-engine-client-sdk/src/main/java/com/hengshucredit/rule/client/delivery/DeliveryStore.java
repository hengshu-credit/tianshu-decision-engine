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

/**
 * 单实例独占的加密本地订单库。利用 JDBC 自动提交和即时写盘保存受理状态、发送进度及上游结果。
 */
final class DeliveryStore implements AutoCloseable {
    private final Connection db;

    /**
     * 投递任务一次读取的订单快照，用原始请求和订单身份核对幂等重试与执行回执。
     *
     * @param orderKey 调用方提供的稳定幂等键
     * @param ruleCode 原始规则调用编码
     * @param body 按字段名整理后的请求 JSON
     * @param phase 本地投递处理阶段
     * @param traceId 上游确认的追踪号
     * @param deadline 停止自动处理的毫秒时间戳
     * @param attempts 已记录的尝试次数
     * @param firstSend 首次可能已发送的时刻，未发送时为 null
     * @param detail 最近的状态或错误说明
     * @param result 已确认的结果 JSON 原文
     * @param resultDigest 绑定订单、规则、追踪号及结果原文的校验值
     */
    record Row(String orderKey, String ruleCode, String body, String phase, String traceId,
               long deadline, int attempts, Long firstSend, String detail, String result, String resultDigest) {
        /**
         * 决定后台任务是否还需处理此订单。
         *
         * @return 已成功、已失败或需要人工核实时为 true
         */
        boolean terminal() {
            return "SUCCEEDED".equals(phase) || "FAILED".equals(phase) || "REVIEW".equals(phase);
        }

        /**
         * 在交付结果前重新核对原文、订单、规则和追踪号的绑定。
         *
         * @return 必要字段齐全且重新计算的摘要一致时为 true
         */
        boolean verifiedResult() {
            return traceId != null && result != null && resultDigest != null
                    && resultDigest.equals(checksum(orderKey, ruleCode, traceId, result));
        }
    }

    /**
     * 独占打开加密订单库，初始化表结构并核对持久化的上游身份。
     *
     * @param directory 本地订单文件所在目录
     * @param key 独立的 32 字节存储密钥
     * @param destination 由上游地址与调用身份组成的绑定值
     * @throws IllegalStateException 已有库绑定了其他上游身份
     * @throws PlatformException 无法打开或初始化订单库
     */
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

    /**
     * 按订单号幂等受理并持久化首次请求。相同内容重试时保留原截止时间。
     *
     * @param key 调用方订单号
     * @param rule 原始规则编码
     * @param body 规范化后的请求 JSON
     * @param now 当前毫秒时间戳
     * @param deadline 停止自动投递的毫秒时间戳
     * @return 已有订单或新建的排队记录
     * @throws PlatformException 同一订单号绑定了其他规则或请求，或本地库不可用
     */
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

    /**
     * 查询订单时一并检查期限，发生状态变更后重新读取。
     *
     * @param key 调用方订单号
     * @param now 当前毫秒时间戳
     * @return 最新订单记录，不存在时为 null
     */
    synchronized Row get(String key, long now) {
        Row row = query("SELECT * FROM orders WHERE order_key=?", key);
        if (row != null && !row.terminal() && expireIfDue(row, now)) {
            return query("SELECT * FROM orders WHERE order_key=?", key);
        }
        return row;
    }

    /**
     * 结束超期订单。确定未发送的订单标为失败，可能已发送或发送后时钟回退的订单转人工核实。
     *
     * @param row 尚未结束的订单
     * @param now 当前毫秒时间戳
     * @return 已按期限或时钟异常处理时为 true
     */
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

    /**
     * 按下次尝试时间和订单号选取一笔到期任务，发起网络调用前持久化尝试次数及首次发送时间。
     *
     * @param now 当前毫秒时间戳
     * @return 更新计数前的订单快照，无任务或本笔已超期时为 null
     */
    synchronized Row next(long now) {
        Row row = query("SELECT * FROM orders WHERE next_at<=? AND phase IN ('QUEUED','POLLING','FETCHING_RESULT') "
                + "ORDER BY next_at,order_key LIMIT 1", now);
        if (row == null) return null;
        if (expireIfDue(row, now)) return null;
        execute("UPDATE orders SET attempts=attempts+1, first_send=CASE WHEN phase='QUEUED' THEN COALESCE(first_send,?)"
                + " ELSE first_send END WHERE order_key=?", now, row.orderKey());
        return row;
    }

    /**
     * 首次排队请求确认未发出时撤销预记的发送时间，保留尝试次数。
     *
     * @param row 本次网络尝试前的订单快照
     */
    synchronized void unsentOnFirstAttempt(Row row) {
        if (row.firstSend() == null && "QUEUED".equals(row.phase())) {
            execute("UPDATE orders SET first_send=NULL WHERE order_key=?", row.orderKey());
        }
    }

    /**
     * 持久化投递结果或下一步计划。迟到的追踪号可以补记，仅确认成功的结果可自动解除待核实状态。
     *
     * @param row 本次尝试对应的订单
     * @param phase 下一阶段或终态
     * @param trace 上游追踪号，可为空
     * @param detail 状态说明
     * @param result 确认成功的完整结果 JSON，其他状态传 null
     * @param next 下次尝试的毫秒时间戳，终态传 Long.MAX_VALUE
     */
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

    /**
     * 将无法核实的成功记录转为待核实并清除追踪号，保留加密原文供排查。
     *
     * @param key 本地订单号
     * @return 更新后重新读取的订单
     */
    synchronized Row quarantineResult(String key) {
        // A broken binding makes the stored trace unsuitable for lookup. Keep the encrypted raw result for investigation.
        execute("UPDATE orders SET phase='REVIEW',trace_id=NULL,detail=?,next_at=? WHERE order_key=? AND phase='SUCCEEDED'",
                "本地结果与订单的绑定无法验证，请按原订单号核实", Long.MAX_VALUE, key);
        return query("SELECT * FROM orders WHERE order_key=?", key);
    }

    /**
     * 逐字段写入长度及 UTF-8 字节，防止订单身份与结果拼接时产生歧义。
     *
     * @param key 订单号
     * @param rule 规则编码
     * @param trace 上游追踪号
     * @param result 完整结果原文
     * @return 十六进制 SHA-256 校验值
     */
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

    /**
     * 读取查询命中的首笔订单并还原可为空的首次发送时间。
     *
     * @param sql 返回订单各列的参数化查询
     * @param args 按占位符顺序排列的参数
     * @return 订单快照，无记录时为 null
     */
    private Row query(String sql, Object... args) {
        try (var statement = prepare(sql, args); ResultSet row = statement.executeQuery()) {
            return row.next() ? new Row(row.getString("order_key"), row.getString("rule_code"), row.getString("body"),
                    row.getString("phase"), row.getString("trace_id"), row.getLong("deadline"), row.getInt("attempts"),
                    row.getObject("first_send", Long.class), row.getString("detail"), row.getString("result"),
                    row.getString("result_digest")) : null;
        } catch (SQLException error) { throw unavailable(); }
    }

    /**
     * 在当前订单库连接上执行单次写入，失败时统一报告受理状态未确认。
     *
     * @param sql 参数化写入语句
     * @param args 按占位符顺序排列的参数
     */
    private void execute(String sql, Object... args) {
        try (var statement = prepare(sql, args)) {
            statement.executeUpdate();
        } catch (SQLException error) { throw unavailable(); }
    }

    /**
     * 依次绑定订单查询或写入语句的参数。
     *
     * @param sql 包含占位符的 SQL
     * @param args 绑定值数组
     * @return 由调用方执行并关闭的预编译语句
     * @throws SQLException 准备语句或绑定参数失败
     */
    private PreparedStatement prepare(String sql, Object[] args) throws SQLException {
        PreparedStatement statement = db.prepareStatement(sql);
        for (int i = 0; i < args.length; i++) statement.setObject(i + 1, args[i]);
        return statement;
    }

    /**
     * 将本地存储故障转换为可供调用方据原订单号查询或重试的错误。
     *
     * @return 状态为 SERVICE_UNAVAILABLE 的平台异常
     */
    private static PlatformException unavailable() {
        return new PlatformException(PlatformCode.SERVICE_UNAVAILABLE, "本地订单库不可用，受理状态未确认，请保留原订单号查询或重试");
    }

    /**
     * 后台任务停止后关闭连接并释放订单库的独占访问权。
     */
    @Override public synchronized void close() {
        try { db.close(); } catch (SQLException error) { throw unavailable(); }
    }
}
