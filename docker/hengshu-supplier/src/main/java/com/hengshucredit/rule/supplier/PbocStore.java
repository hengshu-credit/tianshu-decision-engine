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

final class PbocStore {
    static final long POLL_DELAY = 1200;
    private static final SecureRandom RANDOM = new SecureRandom();
    private final SupplierContext context;

    PbocStore(SupplierContext context) {
        this.context = context;
    }

    record Claim(
            String serial, String tenant, String lease, int attempt, Map<String, String> request) {}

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

    // One supervised HTTP process owns this installation's asynchronous workers.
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

    private static String tokenHash(String token) {
        return ApplicationMaterials.digest(token.getBytes(StandardCharsets.US_ASCII));
    }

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
                                    "SELECT serial,request_digest FROM supplier_pboc_application"
                                        + " WHERE tenant=? AND request_id=? FOR UPDATE",
                                    tenant,
                                    request.get("request_id"));
                    var rs = ps.executeQuery()) {
                if (!rs.next()) throw new SQLException("missing application after insert");
                if (!hash.equals(rs.getString(2)))
                    throw new PbocApi.Problem(409, "REQUEST_CONFLICT");
                String serial = rs.getString(1);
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

    private static int update(Connection db, String sql, Object... args) throws SQLException {
        try (var ps = query(db, sql, args)) {
            return ps.executeUpdate();
        }
    }
}
