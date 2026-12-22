package com.hengshucredit.rule.supplier;

import com.fasterxml.jackson.core.type.TypeReference;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/**
 * 供应商征信订单的持久化入口，协调令牌、任务租约、材料快照、计费回执和冻结评分结果。
 */
final class PbocStore {
    static final long POLL_DELAY = 1200;
    private static final SecureRandom RANDOM = new SecureRandom();
    private final SupplierContext context;

    /**
     * 将征信持久化操作绑定到供应商数据库和 JSON 配置。
     *
     * @param context 供应商服务运行上下文
     */
    PbocStore(SupplierContext context) {
        this.context = context;
    }

    /**
     * 后台核验线程取得的一笔申请，提交结果时须携带同一次领取的租约。
     *
     * @param serial 申请流水号
     * @param tenant 所属机构
     * @param lease 本次领取标识
     * @param attempt 从一开始的处理次数
     * @param request 受理时保存的业务字段及材料位置
     */
    record Claim(
            String serial, String tenant, String lease, int attempt, Map<String, String> request) {}

    /**
     * 在机构范围内联查出的申请处理状态、征信报告和原始模型参数，供轮询及评分使用。
     *
     * @param serial 申请流水号
     * @param state 当前处理阶段
     * @param error 终态错误码，未失败时为空
     * @param reportReady 报告最早可交付的毫秒时间戳，尚未发起交付时为空
     * @param report 已保存的报告字段
     * @param found 是否命中报告
     * @param billable 本次查询是否计费
     * @param weights 受理时冻结的评分参数
     * @param reportVersion 报告版本标识
     * @param deliveryFailed 是否模拟报告交付失败
     * @param scoreFailed 是否模拟评分失败
     * @param score 已确认的评分结果，未评分时为空
     */
    record Order(
            String serial,
            String state,
            String error,
            Long reportReady,
            Map<String, Object> report,
            boolean found,
            boolean billable,
            CreditModel.Weights weights,
            String reportVersion,
            boolean deliveryFailed,
            boolean scoreFailed,
            CreditModel.Result score) {}

    // 同一部署中的异步处理线程由唯一的 HTTP 服务进程管理。
    /**
     * 服务启动时为旧申请补齐原始 V1 权重快照，并重新排队上次中断的处理任务。
     *
     * @throws Exception 无法读取初始模型或恢复申请状态
     */
    void recoverWorkers() throws Exception {
        try (var db = context.db()) {
            // Upgrade orders written by the initial V1 schema, which stored only the report.
            // Keep the original V1 weights even if a later installation selects a new model.
            try (var input = CreditModel.class.getResourceAsStream("/pboc-model-v1.json")) {
                if (input == null) throw new IllegalStateException("Missing V1 migration model");
                update(
                        db,
                        """
INSERT INTO supplier_pboc_model_snapshot(serial,model_json,report_version,delivery_failed,score_failed)
SELECT a.serial,?,'1',LOCATE('DEMO-PBOC-BILLED-FAIL',a.request_id)>0,LOCATE('DEMO-PBOC-SCORE-FAIL',a.request_id)>0
FROM supplier_pboc_application a LEFT JOIN supplier_pboc_model_snapshot m ON m.serial=a.serial
WHERE m.serial IS NULL""",
                        new String(input.readAllBytes(), StandardCharsets.UTF_8));
            }
            update(
                    db,
                    "UPDATE supplier_pboc_application SET claim_id=NULL,next_check=? WHERE"
                        + " state='PENDING' AND claim_id IS NOT NULL",
                    System.currentTimeMillis());
        }
    }

    /**
     * 清理过期凭据并登记新令牌摘要及五分钟有效期。
     *
     * @param tenant 已验证的机构标识
     * @return 仅本次签发时返回的令牌原文
     * @throws SQLException 登记令牌失败
     */
    String token(String tenant) throws SQLException {
        byte[] raw = new byte[32];
        RANDOM.nextBytes(raw);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        long now = System.currentTimeMillis();
        try (Connection db = context.db()) {
            update(db, "DELETE FROM supplier_pboc_token WHERE expires_at<=? LIMIT 100", now);
            update(
                    db,
                    "INSERT INTO supplier_pboc_token(token_digest,tenant,expires_at) VALUES(?,?,?)",
                    tokenHash(token),
                    tenant,
                    now + 300000);
        }
        return token;
    }

    /**
     * 核对收到的征信令牌摘要和有效期。
     *
     * @param token 收到的令牌文本
     * @return 经认证的机构标识，令牌无效时为 null
     * @throws SQLException 查询认证记录失败
     */
    String authenticate(String token) throws SQLException {
        if (token == null || !token.matches("[A-Za-z0-9_-]{43}")) return null;
        try (var db = context.db();
                var ps =
                        query(
                                db,
                                "SELECT tenant FROM supplier_pboc_token WHERE token_digest=? AND"
                                    + " expires_at>?",
                                tokenHash(token),
                                System.currentTimeMillis());
                var rs = ps.executeQuery()) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    /**
     * 将临时访问令牌转换为数据库查找使用的摘要。
     *
     * @param token 原始访问令牌
     * @return ASCII 令牌的 SHA-256 十六进制值
     */
    private static String tokenHash(String token) {
        return ApplicationMaterials.digest(token.getBytes(StandardCharsets.US_ASCII));
    }

    /**
     * 在同一事务中按机构与业务请求号受理申请，核对重复内容摘要并仅在首次保存冻结模型。
     *
     * @param tenant 已验证的机构标识
     * @param request 已通过格式校验的申请字段
     * @return 已受理的原始或新建流水号
     * @throws Exception 同号请求内容冲突或申请持久化失败
     */
    String submit(String tenant, Map<String, String> request) throws Exception {
        String json = context.json().writeValueAsString(new TreeMap<>(request));
        String hash = ApplicationMaterials.digest(json.getBytes(StandardCharsets.UTF_8));
        long now = System.currentTimeMillis();
        try (var db = context.db()) {
            db.setAutoCommit(false);
            update(
                    db,
                    "INSERT INTO"
                        + " supplier_pboc_application(serial,tenant,request_id,request_digest,request_json,state,next_check,created_at)"
                        + " VALUES(?,?,?,?,?,'PENDING',?,?) ON DUPLICATE KEY UPDATE"
                        + " attempts=supplier_pboc_application.attempts",
                    UUID.randomUUID().toString().replace("-", ""),
                    tenant,
                    request.get("request_id"),
                    hash,
                    json,
                    now + POLL_DELAY,
                    now);
            try (var ps =
                            query(
                                    db,
                                    "SELECT serial,request_digest,state,error_code FROM supplier_pboc_application"
                                        + " WHERE tenant=? AND request_id=? FOR UPDATE",
                                    tenant,
                                    request.get("request_id"));
                    var rs = ps.executeQuery()) {
                if (!rs.next()) throw new SQLException("missing application after insert");
                if (!hash.equals(rs.getString(2)))
                    throw new PbocApi.Problem(409, "REQUEST_CONFLICT");
                String serial = rs.getString(1);
                // 只在原申请被明确再次提交、请求完全一致、未产生回执时修复模拟样例。保留流水和冻结模型。
                if ("ERROR".equals(rs.getString(3)) && DemoMaterials.enabled()
                        && DemoMaterials.recoverable(tenant, request, rs.getString(4))) {
                    context.files().provisionDemoMaterials();
                    update(db,"UPDATE supplier_pboc_application SET state='PENDING',error_code=NULL,"
                                    + " claim_id=NULL,next_check=? WHERE serial=? AND tenant=? AND state='ERROR'"
                                    + " AND NOT EXISTS (SELECT 1 FROM supplier_pboc_receipt WHERE serial=?)",
                            now + POLL_DELAY, serial, tenant, serial);
                }
                try (var snapshot =
                                query(
                                        db,
                                        "SELECT serial FROM supplier_pboc_model_snapshot WHERE"
                                            + " serial=?",
                                        serial);
                        var existing = snapshot.executeQuery()) {
                    if (!existing.next()) {
                        var scenario = CreditModel.scenario(request.get("request_id"));
                        update(
                                db,
                                "INSERT INTO"
                                    + " supplier_pboc_model_snapshot(serial,model_json,report_version,delivery_failed,score_failed)"
                                    + " VALUES(?,?,'1',?,?)",
                                serial,
                                context.json().writeValueAsString(CreditModel.current()),
                                scenario.deliveryFailed(),
                                scenario.scoreFailed());
                    }
                }
                db.commit();
                return serial;
            }
        }
    }

    /**
     * 跳过其他事务已锁定的记录，领取最早到期的一笔材料检查并分配九十秒租期。
     *
     * @return 含租约及尝试次数的待办，无可领取记录时为 null
     * @throws Exception 读取申请或登记租约失败
     */
    Claim claim() throws Exception {
        long now = System.currentTimeMillis();
        try (var db = context.db()) {
            db.setAutoCommit(false);
            try (var ps =
                            query(
                                    db,
                                    "SELECT serial,tenant,request_json,attempts FROM"
                                        + " supplier_pboc_application WHERE state='PENDING' AND"
                                        + " next_check<=? ORDER BY next_check,serial LIMIT 1 FOR"
                                        + " UPDATE SKIP LOCKED",
                                    now);
                    var rs = ps.executeQuery()) {
                if (!rs.next()) {
                    db.commit();
                    return null;
                }
                String lease = UUID.randomUUID().toString(), serial = rs.getString(1);
                Claim item =
                        new Claim(
                                serial,
                                rs.getString(2),
                                lease,
                                rs.getInt(4) + 1,
                                context.json()
                                        .readValue(
                                                rs.getString(3),
                                                new TypeReference<Map<String, String>>() {}));
                update(
                        db,
                        "UPDATE supplier_pboc_application SET"
                            + " claim_id=?,next_check=?,attempts=attempts+1 WHERE serial=?",
                        lease,
                        now + 90000,
                        serial);
                db.commit();
                return item;
            }
        }
    }

    /**
     * 仅由当前租约持有者更新失败状态，可重试时安排下一次检查。
     *
     * @param item 本轮领取的任务
     * @param reason 不可重试时记录的失败原因
     * @param retry 是否返回待处理队列
     * @throws SQLException 更新任务状态失败
     */
    void fail(Claim item, String reason, boolean retry) throws SQLException {
        try (var db = context.db()) {
            update(
                    db,
                    "UPDATE supplier_pboc_application SET"
                        + " state=?,claim_id=NULL,next_check=?,error_code=? WHERE serial=? AND"
                        + " state='PENDING' AND claim_id=?",
                    retry ? "PENDING" : "ERROR",
                    System.currentTimeMillis() + 1000,
                    retry ? null : reason,
                    item.serial(),
                    item.lease());
        }
    }

    /**
     * 在同一事务内确认当前租约并持久化材料快照与报告，成功更新申请后再登记计费回执。
     *
     * @param item 本次领取记录
     * @param snapshot 核实的材料长度与摘要
     * @param scenario 模拟报告、命中及收费情形
     * @throws Exception 快照序列化或数据库操作失败
     */
    void complete(Claim item, Map<String, Object> snapshot, CreditModel.Scenario scenario)
            throws Exception {
        try (var db = context.db()) {
            db.setAutoCommit(false);
            int rows =
                    update(
                            db,
                            "UPDATE supplier_pboc_application SET"
                                + " state='READY',claim_id=NULL,error_code=NULL,material_snapshot=?,report_json=?"
                                + " WHERE serial=? AND state='PENDING' AND claim_id=?",
                            context.json().writeValueAsString(snapshot),
                            scenario.found()
                                    ? context.json().writeValueAsString(scenario.report())
                                    : null,
                            item.serial(),
                            item.lease());
            if (rows == 1)
                update(
                        db,
                        "INSERT INTO"
                            + " supplier_pboc_receipt(serial,report_found,billable,confirmed_at)"
                            + " VALUES(?,?,?,?)",
                        item.serial(),
                        scenario.found(),
                        scenario.billable(),
                        System.currentTimeMillis());
            db.commit();
        }
    }

    /**
     * 在机构范围内按指定唯一标识联查申请、原模型快照和确认回执。
     *
     * @param tenant 已验证的机构标识
     * @param key 申请流水号或业务请求号
     * @param bySerial 是否按申请流水号查询
     * @return 可用于查询进度、报告和评分的订单
     * @throws Exception 查无该申请或读取存储内容失败
     */
    Order find(String tenant, String key, boolean bySerial) throws Exception {
        String column = bySerial ? "a.serial" : "a.request_id";
        String sql =
                """
SELECT a.serial,a.state,a.error_code,a.report_ready_at,a.report_json,r.report_found,r.billable,
       m.model_json,m.report_version,m.delivery_failed,m.score_failed,m.score_json
FROM supplier_pboc_application a
JOIN supplier_pboc_model_snapshot m ON m.serial=a.serial
LEFT JOIN supplier_pboc_receipt r ON r.serial=a.serial
WHERE a.tenant=?
"""
                        + " AND "
                        + column
                        + "=?";
        try (var db = context.db();
                var ps = query(db, sql, tenant, key);
                var r = ps.executeQuery()) {
            if (!r.next()) throw new PbocApi.Problem(404, "UNKNOWN_APPLICATION");
            String json = r.getString(5), score = r.getString(12);
            return new Order(
                    r.getString(1),
                    r.getString(2),
                    r.getString(3),
                    r.getObject(4, Long.class),
                    json == null
                            ? null
                            : context.json()
                                    .readValue(json, new TypeReference<Map<String, Object>>() {}),
                    r.getBoolean(6),
                    r.getBoolean(7),
                    context.json().readValue(r.getString(8), CreditModel.Weights.class),
                    r.getString(9),
                    r.getBoolean(10),
                    r.getBoolean(11),
                    score == null
                            ? null
                            : context.json().readValue(score, CreditModel.Result.class));
        }
    }

    /**
     * 已有确认结果直接复用，否则用该申请的冻结权重评分并仅写入空的评分栏。
     *
     * @param order 含冻结权重和报告的订单
     * @return 原有或首次计算的分数和缺失项
     * @throws Exception 计算、序列化或登记评分失败
     */
    CreditModel.Result confirmedScore(Order order) throws Exception {
        if (order.score() != null) return order.score();
        var value = CreditModel.score(order.weights(), order.report());
        try (var db = context.db()) {
            update(
                    db,
                    "UPDATE supplier_pboc_model_snapshot SET score_json=?,scored_at=? WHERE"
                        + " serial=? AND score_json IS NULL",
                    context.json().writeValueAsString(value),
                    System.currentTimeMillis(),
                    order.serial());
        }
        return value;
    }

    /**
     * 为已完成且尚未启动报告交付的申请设置首次就绪时间。
     *
     * @param tenant 已验证的机构标识
     * @param serial 机构申请的受理流水号
     * @throws SQLException 更新报告交付时间失败
     */
    void startDelivery(String tenant, String serial) throws SQLException {
        try (var db = context.db()) {
            update(
                    db,
                    "UPDATE supplier_pboc_application SET report_ready_at=? WHERE tenant=? AND"
                        + " serial=? AND state='READY' AND report_ready_at IS NULL",
                    System.currentTimeMillis() + POLL_DELAY,
                    tenant,
                    serial);
        }
    }

    /**
     * 生成旧版 SFTP 消费端可读取的精简报告，未命中时保留空报告。
     *
     * @param serial 机构申请的受理流水号
     * @param found 是否命中报告
     * @param report 已确认的征信报告字段
     * @param score 已确认分数
     * @param version 评分模型版本
     * @return 含流水号、命中标志、坏账信息和可选评分的映射
     */
    static Map<String, Object> compatibleFile(
            String serial,
            boolean found,
            Map<String, Object> report,
            Integer score,
            String version) {
        Map<String, Object> file = new LinkedHashMap<>();
        file.put("serial", serial);
        file.put("reportFound", found);
        Map<String, Object> old = new LinkedHashMap<>();
        if (found) old.put("badDebt", report.get("badDebt"));
        file.put("report", found ? old : null);
        file.put("score", score);
        file.put("modelVersion", version);
        return file;
    }

    /**
     * 依次为查询绑定实参，绑定失败时释放语句。
     *
     * @param db 当前供应商状态库连接
     * @param sql 待执行的参数化SQL
     * @param args 按占位符顺序提供的绑定值
     * @return 需由调用方关闭的预编译语句
     * @throws SQLException 准备或绑定 SQL 失败
     */
    private static PreparedStatement query(Connection db, String sql, Object... args)
            throws SQLException {
        var ps = db.prepareStatement(sql);
        try {
            for (int i = 0; i < args.length; i++) ps.setObject(i + 1, args[i]);
            return ps;
        } catch (SQLException bad) {
            ps.close();
            throw bad;
        }
    }

    /**
     * 执行参数化写入并在结束时关闭语句。
     *
     * @param db 当前供应商状态库连接
     * @param sql 待执行的参数化SQL
     * @param args 按占位符顺序提供的绑定值
     * @return 实际受影响的行数
     * @throws SQLException 写入数据库失败
     */
    private static int update(Connection db, String sql, Object... args) throws SQLException {
        try (var ps = query(db, sql, args)) {
            return ps.executeUpdate();
        }
    }
}
