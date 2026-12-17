package com.hengshucredit.rule.server.ruletest;

import com.hengshucredit.rule.model.dto.RuleResult;
import com.hengshucredit.rule.model.dto.RuleTestSchema;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.auth.CredentialCipher;
import com.hengshucredit.rule.server.security.ConsoleDataPermissionHandler;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.*;

/** 测试任务及可下载结果。状态迁移均使用数据库条件更新，多副本只能领取一次。 */
@Repository
@RequiredArgsConstructor
class TestRunStore {
    private final JdbcTemplate jdbc;
    private final ConsoleDataPermissionHandler filter;
    private final CredentialCipher cipher;

    record Snapshot(TestRunRequest request, RuleTestSchema schema) {}
    record Task(String id, Long owner, String status, String requestDigest, String targetDigest,
                Snapshot snapshot, Map<String,Object> header) {}

    /** 同时保存真正执行的材料和摘要。审批通过不会写业务配置，也不触发订单执行。 */
    String create(TestRunRequest request, RuleTestSchema schema, String name, long owner, String applicant) {
        String id = UUID.randomUUID().toString();
        String payload = CanonicalJson.write(new Snapshot(request, schema));
        if (payload.length() > 12_000_000) throw new IllegalArgumentException("输入过大，请拆分批次");
        jdbc.update("""
                INSERT INTO rule_test_run(id,project_id,target_type,target_id,target_name,actor_user_id,applicant,
                    mode,batch,row_count,request_digest,target_digest,snapshot_cipher,status,started_at)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, id, request.projectId(), request.targetType(), request.targetId(), name, owner, applicant,
                request.mode(), request.batch(), request.rows().size(), TestRunCodec.digest(request),
                TestRunCodec.identity(schema), cipher.encrypt(payload), request.offline() ? "RUNNING" : "PENDING",
                request.offline() ? LocalDateTime.now() : null);
        return id;
    }

    private static final String HEAD = """
            SELECT t.id, t.target_type, t.target_id, t.target_name, t.project_id, t.actor_user_id, t.applicant,
                   t.reviewer, t.review_comment, t.mode, t.batch, t.row_count, t.status, t.error_message,
                   t.created_at, t.reviewed_at, t.started_at
            """;

    private Map<String,Object> header(java.sql.ResultSet row) throws java.sql.SQLException {
        Map<String,Object> values = new LinkedHashMap<>();
        values.put("id",row.getString("id"));
        values.put("targetType",row.getString("target_type"));
        values.put("targetId",row.getString("target_id"));
        values.put("targetName",row.getString("target_name"));
        values.put("projectId",row.getString("project_id"));
        values.put("applicant",row.getString("applicant"));
        values.put("reviewer",row.getString("reviewer"));
        values.put("comment",row.getString("review_comment"));
        values.put("mode",row.getString("mode"));
        values.put("batch",row.getBoolean("batch"));
        values.put("rowCount",row.getInt("row_count"));
        values.put("status",row.getString("status"));
        values.put("error",row.getString("error_message"));
        values.put("createdAt",row.getString("created_at"));
        values.put("reviewedAt",row.getString("reviewed_at"));
        values.put("startedAt",row.getString("started_at"));
        return values;
    }

    /** 摘要查询不加载订单内容，审批人只能进入待处理生产申请。 */
    Map<String,Object> list(long owner, boolean review, int page, int size, Long projectId) {
        String where = " FROM rule_test_run t WHERE " + (review
                ? "t.status='PENDING' AND t.mode='PRODUCTION'" : "t.actor_user_id=?");
        List<Object> args = new ArrayList<>();
        if (!review) args.add(owner);
        if (projectId != null) {
            where += " AND t.project_id=?";
            args.add(projectId);
        }
        Long count = jdbc.queryForObject(filter.filterSql("SELECT COUNT(*)" + where),Long.class,args.toArray());
        args.add(size);
        args.add((long)(page - 1) * size);
        var rows = jdbc.query(filter.filterSql(HEAD + where + " ORDER BY t.created_at DESC,t.id DESC LIMIT ? OFFSET ?"),
                (rs, index) -> header(rs), args.toArray());
        return Map.of("records",rows,"total",Objects.requireNonNullElse(count,0L));
    }

    Task load(String id) {
        var rows = jdbc.query(filter.filterSql(HEAD + ",t.snapshot_cipher,t.request_digest,t.target_digest FROM rule_test_run t WHERE t.id=?"),
                (row,index) -> new Task(row.getString("id"),row.getLong("actor_user_id"),row.getString("status"),
                        row.getString("request_digest"),row.getString("target_digest"),
                        TestRunCodec.read(cipher.decrypt(row.getString("snapshot_cipher")), Snapshot.class),header(row)), id);
        if (rows.size()!=1) throw new IllegalArgumentException("测试任务不存在或无权查看");
        return rows.get(0);
    }

    /** 审批只允许从待审状态开始。禁止重复通过已经领用的申请。 */
    void review(String id, String next, long reviewer, String operator, String comment) {
        requireChange(jdbc.update("""
                UPDATE rule_test_run SET status=?,reviewer_id=?,reviewer=?,review_comment=?,reviewed_at=NOW(6)
                WHERE id=? AND status='PENDING' AND mode='PRODUCTION'
                """, next, reviewer, operator, comment, id));
    }

    void claim(Task task, long applicant) {
        requireChange(jdbc.update("""
                UPDATE rule_test_run SET status='RUNNING',started_at=NOW(6)
                WHERE id=? AND actor_user_id=? AND mode='PRODUCTION' AND status='APPROVED'
                  AND request_digest=? AND target_digest=? AND reviewer_id IS NOT NULL
                """, task.id(),applicant,task.requestDigest(),task.targetDigest()));
    }

    void cancel(Task task) {
        requireChange(jdbc.update("""
                UPDATE rule_test_run SET status='CANCELLED'
                WHERE id=? AND actor_user_id=? AND status=? AND status IN ('PENDING','APPROVED','RUNNING')
                """,task.id(),task.owner(),task.status()));
    }

    private void requireChange(int count) {
        if (count != 1) throw new IllegalArgumentException("申请状态已变更或本次授权已使用，请刷新");
    }

    boolean running(String id, long owner) {
        return !jdbc.query(filter.filterSql("SELECT t.id FROM rule_test_run t WHERE t.id=? AND t.actor_user_id=? AND t.status='RUNNING'"),
                (rs,i)->rs.getString(1),id,owner).isEmpty();
    }

    void finish(String id, String status, String error) {
        jdbc.update("UPDATE rule_test_run SET status=?,error_message=? WHERE id=? AND status='RUNNING'",
                status,error,id);
    }

    /** 每批仅保留合并后的统计结果，不保存单笔轨迹、触发条件原值或请求报文。 */
    void saveSummary(String id, long owner, Map<String,Object> summary) {
        jdbc.update("UPDATE rule_test_run SET summary_cipher=? WHERE id=? AND actor_user_id=?",
                cipher.encrypt(CanonicalJson.write(summary)),id,owner);
    }

    Object summary(String id, long owner) {
        String value = jdbc.queryForObject(filter.filterSql(
                "SELECT t.summary_cipher FROM rule_test_run t WHERE t.id=? AND t.actor_user_id=?"),
                String.class,id,owner);
        return value == null ? null : TestRunCodec.read(cipher.decrypt(value),Object.class);
    }

    void expire(Task task) {
        jdbc.update("UPDATE rule_test_run SET status='EXPIRED' WHERE id=? AND status IN ('PENDING','APPROVED')",task.id());
    }

    /** 逐行只保存导出所需的执行结果。真实调用明细另由现有生产执行链记录。 */
    void save(String id, int row, LocalDateTime time, RuleResult result) {
        RuleResult compact = new RuleResult();
        compact.setTraceId(result.getTraceId());
        compact.setSuccess(result.isSuccess());
        compact.setErrorMessage(result.getErrorMessage());
        compact.setResult(result.getResult());
        compact.setExecuteTimeMs(result.getExecuteTimeMs());
        compact.setExecutionStatus(result.getExecutionStatus());
        compact.setExecutionIssues(result.getExecutionIssues());
        compact.setExecutionIdentity(result.getExecutionIdentity());
        jdbc.update("""
                INSERT INTO rule_test_result(run_id,row_no,trace_id,started_at,success,result_cipher)
                VALUES(?,?,?,?,?,?)
                """,id,row,result.getTraceId(),time,result.isSuccess(),cipher.encrypt(CanonicalJson.write(compact)));
    }

    record Row(int number, LocalDateTime time, RuleResult result) {}

    List<Row> results(String id) {
        return jdbc.query(filter.filterSql("""
                SELECT r.row_no,r.started_at,r.result_cipher FROM rule_test_result r WHERE r.run_id=? ORDER BY r.row_no
                """), (rs,i) -> new Row(rs.getInt(1),rs.getTimestamp(2).toLocalDateTime(),
                TestRunCodec.read(cipher.decrypt(rs.getString(3)),RuleResult.class)),id);
    }
}
