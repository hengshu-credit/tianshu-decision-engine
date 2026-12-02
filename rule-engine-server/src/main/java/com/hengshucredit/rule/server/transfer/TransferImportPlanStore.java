package com.hengshucredit.rule.server.transfer;

import com.hengshucredit.rule.server.artifact.CanonicalJson;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;

import java.io.*;
import java.nio.file.*;
import java.sql.Statement;
import java.util.Map;

@Repository
class TransferImportPlanStore {
    private static final String COLUMNS =
            "id,actor_user_id,approval_request_id,package_digest,review_digest,package_size,plan_json,status,result_json";
    private final JdbcTemplate db;

    TransferImportPlanStore(JdbcTemplate db) {
        this.db = db;
    }

    record Plan(
            long id,
            long actor,
            Long approval,
            String fileDigest,
            String reviewDigest,
            int size,
            Map<String, Object> intent,
            String status,
            Map<String, Object> result) {}

    Plan find(long id, boolean lock) {
        return db
                .query(
                        "SELECT "
                                + COLUMNS
                                + " FROM offline_import_plan WHERE id=?"
                                + (lock ? " FOR UPDATE" : ""),
                        (rs, i) ->
                                new Plan(
                                        rs.getLong(1),
                                        rs.getLong(2),
                                        rs.getObject(3, Long.class),
                                        rs.getString(4),
                                        rs.getString(5),
                                        rs.getInt(6),
                                        CanonicalJson.readMap(rs.getString(7)),
                                        rs.getString(8),
                                        rs.getString(9) == null
                                                ? Map.of()
                                                : CanonicalJson.readMap(rs.getString(9))),
                        id)
                .stream()
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("迁移方案不存在"));
    }

    Long previous(String submission) {
        return db
                .queryForList(
                        "SELECT id FROM offline_import_plan WHERE submission_key=?",
                        Long.class,
                        submission)
                .stream()
                .findFirst()
                .orElse(null);
    }

    long create(
            String submission,
            long actor,
            String fileDigest,
            String reviewDigest,
            Map<String, Object> intent,
            Path archive)
            throws IOException {
        var keys = new GeneratedKeyHolder();
        int size = Math.toIntExact(Files.size(archive));
        if (size <= 0 || size > TransferTaskStore.MAX_SIZE)
            throw new IllegalArgumentException("迁移制品大小超出范围");
        db.update(
                c -> {
                    var stmt =
                            c.prepareStatement(
                                    "INSERT INTO"
                                        + " offline_import_plan(submission_key,actor_user_id,package_digest,review_digest,package_size,plan_json,status)"
                                        + " VALUES(?,?,?,?,?,?,'PENDING') ON DUPLICATE KEY UPDATE"
                                        + " id=LAST_INSERT_ID(id)",
                                    Statement.RETURN_GENERATED_KEYS);
                    stmt.setString(1, submission);
                    stmt.setLong(2, actor);
                    stmt.setString(3, fileDigest);
                    stmt.setString(4, reviewDigest);
                    stmt.setInt(5, size);
                    stmt.setString(6, CanonicalJson.write(intent));
                    return stmt;
                },
                keys);
        if (keys.getKey() == null) throw new IllegalStateException("迁移方案创建失败");
        long id = keys.getKey().longValue();
        if (find(id, true).approval() != null) return id;
        db.update(
                "INSERT INTO offline_import_plan_progress(plan_id,percent,message) VALUES(?,0,?)",
                id,
                "等待迁移审批");
        for (Object project : (java.util.List<?>) intent.get("targetProjects"))
            db.update(
                    "INSERT INTO offline_import_plan_scope(plan_id,target_project_id) VALUES(?,?)",
                    id,
                    Long.valueOf(project.toString()));
        try (var input = Files.newInputStream(archive)) {
            int part = 0;
            for (byte[] block;
                    (block = input.readNBytes(TransferTaskStore.PART_SIZE)).length > 0; ) {
                db.update(
                        "INSERT INTO offline_import_plan_part(plan_id,part_index,content)"
                            + " VALUES(?,?,?)",
                        id,
                        part++,
                        block);
            }
        }
        return id;
    }

    void attach(long id, long approval) {
        if (db.update(
                        "UPDATE offline_import_plan SET approval_request_id=? WHERE id=? AND"
                            + " approval_request_id IS NULL",
                        approval,
                        id)
                != 1) throw new IllegalStateException("迁移方案已经提交审批");
    }

    void ensureProgress(long id) {
        db.update(
                "INSERT INTO offline_import_plan_progress(plan_id,percent,message) SELECT id,0,?"
                    + " FROM offline_import_plan WHERE id=? ON DUPLICATE KEY UPDATE"
                    + " plan_id=offline_import_plan_progress.plan_id",
                "等待执行",
                id);
    }

    @org.springframework.transaction.annotation.Transactional(
            propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
    public void progress(long id, int percent, String message) {
        db.update(
                "UPDATE offline_import_plan_progress SET percent=?,message=? WHERE plan_id=?",
                Math.min(100, Math.max(0, percent)),
                message.length() > 512 ? message.substring(0, 512) : message,
                id);
    }

    Map<String, Object> progress(long id) {
        return db
                .queryForList(
                        "SELECT percent,message,update_time AS updateTime FROM"
                            + " offline_import_plan_progress WHERE plan_id=?",
                        id)
                .stream()
                .findFirst()
                .orElse(Map.of());
    }

    void status(long id, String state, Map<String, Object> result) {
        db.update(
                "UPDATE offline_import_plan SET status=?,result_json=? WHERE id=?",
                state,
                CanonicalJson.write(result),
                id);
    }

    void writeFile(Plan plan, Path archive) throws IOException {
        try (var out = Files.newOutputStream(archive)) {
            int count =
                    (plan.size() + TransferTaskStore.PART_SIZE - 1) / TransferTaskStore.PART_SIZE;
            for (int i = 0; i < count; i++) {
                byte[] content =
                        db.queryForObject(
                                "SELECT content FROM offline_import_plan_part WHERE plan_id=? AND"
                                    + " part_index=?",
                                byte[].class,
                                plan.id(),
                                i);
                if (content == null) throw new IllegalStateException("迁移制品缺少分块");
                out.write(content);
            }
        }
        if (Files.size(archive) != plan.size()) throw new IllegalStateException("迁移制品长度已变化");
    }
}
