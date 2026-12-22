package com.hengshucredit.rule.server.ruletest;

import com.hengshucredit.rule.model.dto.RuleResult;
import com.hengshucredit.rule.model.dto.RuleTestSchema;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.auth.CredentialCipher;
import com.hengshucredit.rule.server.security.ConsoleDataPermissionHandler;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import java.nio.charset.StandardCharsets;
import java.util.function.Supplier;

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
                Snapshot snapshot, Map<String,Object> header, String leaseOwner) {}

    /** 同时保存真正执行的材料和摘要。审批通过不会写业务配置，也不触发订单执行。 */
    String create(TestRunRequest request, RuleTestSchema schema, String name, long owner, String applicant, String lease) {
        String id = UUID.randomUUID().toString();
        String payload = CanonicalJson.write(new Snapshot(request, schema));
        if (payload.length() > 12_000_000) throw new IllegalArgumentException("输入过大，请拆分批次");
        jdbc.update("""
                INSERT INTO rule_test_run(id,project_id,target_type,target_id,target_name,actor_user_id,applicant,
                    mode,batch,row_count,request_digest,target_digest,snapshot_cipher,status,started_at,lease_owner,lease_until)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,CASE WHEN ? IS NULL THEN NULL ELSE TIMESTAMPADD(SECOND,60,NOW(6)) END)
                """, id, request.projectId(), request.targetType(), request.targetId(), name, owner, applicant,
                request.mode(), request.batch(), request.rows().size(), TestRunCodec.digest(request),
                TestRunCodec.identity(schema), cipher.encrypt(payload), request.offline() ? "RUNNING" : "PENDING",
                request.offline() ? LocalDateTime.now() : null,lease,lease);
        return id;
    }

    private static final String HEAD = """
            SELECT t.id, t.target_type, t.target_id, t.target_name, t.project_id, t.actor_user_id, t.applicant,
                   t.reviewer, t.review_comment, t.mode, t.batch, t.row_count, t.lease_owner, t.error_message,
                   CASE WHEN t.status='RUNNING' AND t.lease_until <= NOW(6)
                        THEN CASE WHEN t.mode='OFFLINE' THEN 'FAILED'
                             WHEN EXISTS (SELECT 1 FROM rule_test_result pending WHERE pending.run_id=t.id
                                 AND pending.recovery_status NOT IN ('SUCCEEDED','FAILED_FINAL','UNKNOWN'))
                             THEN 'INTERRUPTED' ELSE 'COMPLETED' END
                        ELSE t.status END AS status,
                   CASE WHEN t.mode='PRODUCTION' AND (t.status IN ('COMPLETED','INTERRUPTED')
                         OR (t.status='RUNNING' AND t.lease_until<=NOW(6)))
                        THEN EXISTS (SELECT 1 FROM rule_test_result unresolved
                                     WHERE unresolved.run_id=t.id AND unresolved.recovery_status='UNKNOWN')
                        ELSE FALSE END AS has_unknown,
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
        if (row.getBoolean("has_unknown")) values.put("hasUnknown",true);
        values.put("error",row.getString("error_message"));
        values.put("createdAt",row.getString("created_at"));
        values.put("reviewedAt",row.getString("reviewed_at"));
        values.put("startedAt",row.getString("started_at"));
        return values;
    }

    /** 摘要查询不加载订单内容，审批人只能进入待处理生产申请。 */
    Map<String,Object> list(long owner, boolean review, int page, int size, Long projectId, String traceId) {
        String where = " FROM rule_test_run t WHERE " + (review
                ? "t.status='PENDING' AND t.mode='PRODUCTION'" : "t.actor_user_id=?");
        List<Object> args = new ArrayList<>();
        if (!review) args.add(owner);
        if (projectId != null) {
            where += " AND t.project_id=?";
            args.add(projectId);
        }
        if (traceId != null && !traceId.isBlank()) {
            where += " AND t.mode='PRODUCTION' AND EXISTS (SELECT 1 FROM rule_test_result x"
                    + " WHERE x.run_id=t.id AND x.trace_id=?)";
            args.add(traceId.strip().getBytes(StandardCharsets.UTF_8));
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
                        TestRunCodec.read(cipher.decrypt(row.getString("snapshot_cipher")), Snapshot.class),header(row),row.getString("lease_owner")), id);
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

    /** 领取与全批追踪号登记同一事务，不能出现已经消耗审批却找不到原订单的窗口。 */
    @Transactional
    public void claim(Task task, long applicant, String lease, Supplier<String> traces) {
        requireChange(jdbc.update("""
                UPDATE rule_test_run SET status='RUNNING',started_at=NOW(6),
                    lease_owner=?,lease_until=TIMESTAMPADD(SECOND,60,NOW(6))
                WHERE id=? AND actor_user_id=? AND mode='PRODUCTION' AND status='APPROVED'
                  AND request_digest=? AND target_digest=? AND reviewer_id IS NOT NULL
                """, lease,task.id(),applicant,task.requestDigest(),task.targetDigest()));
        String empty = cipher.encrypt("{}");
        var orders = new ArrayList<Object[]>();
        for (int i = 0; i < task.snapshot.request.rows().size(); i++) {
            orders.add(new Object[]{task.id(), i+1, traces.get().getBytes(StandardCharsets.UTF_8), empty});
        }
        jdbc.batchUpdate("""
                INSERT INTO rule_test_result(run_id,row_no,trace_id,started_at,success,result_cipher,recovery_status)
                VALUES(?,?,?,NOW(6),0,?,'QUEUED')
                """,orders);
    }

    /** 同一批次一次只允许一个恢复者；上一领取标识防止并发确认重用陈旧页面。 */
    void reclaim(Task task, long owner, String lease) {
        requireChange(jdbc.update("""
                UPDATE rule_test_run SET status='RUNNING',error_message=NULL,summary_cipher=NULL,lease_owner=?,
                    lease_until=TIMESTAMPADD(SECOND,60,NOW(6))
                WHERE id=? AND actor_user_id=? AND mode='PRODUCTION' AND reviewer_id IS NOT NULL
                  AND lease_owner=? AND request_digest=? AND target_digest=?
                  AND (status='INTERRUPTED' OR (status='RUNNING' AND lease_until<=NOW(6)))
                """,lease,task.id(),owner,task.leaseOwner(),task.requestDigest(),task.targetDigest()));
    }

    void cancel(Task task) {
        requireChange(jdbc.update("""
                UPDATE rule_test_run SET status='CANCELLED'
                WHERE id=? AND actor_user_id=? AND (status=? OR (?='INTERRUPTED' AND status='RUNNING' AND lease_until<=NOW(6)))
                  AND status IN ('PENDING','APPROVED','RUNNING','INTERRUPTED')
                """,task.id(),task.owner(),task.status(),task.status()));
    }

    private void requireChange(int count) {
        if (count != 1) throw new IllegalArgumentException("申请状态已变更或本次授权已使用，请刷新");
    }

    /** 只为仍然有效的持有者续租，暂停过久的旧实例不能抢回已经过期的任务。 */
    boolean heartbeat(String id, String lease) {
        return jdbc.update("""
                UPDATE rule_test_run SET lease_until=TIMESTAMPADD(SECOND,60,NOW(6))
                WHERE id=? AND lease_owner=? AND status='RUNNING' AND lease_until>NOW(6)
                """, id,lease)==1;
    }

    boolean running(String id, long owner, String lease) {
        return !jdbc.query(filter.filterSql("""
                SELECT t.id FROM rule_test_run t WHERE t.id=? AND t.actor_user_id=? AND t.status='RUNNING'
                    AND t.lease_owner=? AND t.lease_until>NOW(6)
                """),(rs,i)->rs.getString(1),id,owner,lease).isEmpty();
    }

    void startRow(String id, String lease, Row row) {
        requireChange(jdbc.update("""
                UPDATE rule_test_result SET recovery_status='RUNNING',
                       started_at=CASE WHEN attempt_no=0 THEN ? ELSE started_at END,attempt_no=attempt_no+1
                WHERE run_id=? AND row_no=? AND attempt_no=? AND recovery_status=?
                  AND EXISTS(SELECT 1 FROM rule_test_run t WHERE t.id=? AND t.status='RUNNING'
                    AND t.lease_owner=? AND t.lease_until>NOW(6))
                """,LocalDateTime.now(),id,row.number(),row.attempt(),row.state(),id,lease));
    }

    /** 最终结果与摘要一起发布。取消时允许已在途的行收尾，禁止覆盖其他实例的结果。 */
    void finish(String id,String lease,String status,String error,Map<String,Object> summary) {
        jdbc.update("""
                UPDATE rule_test_run SET status=CASE WHEN status='CANCELLED' THEN status ELSE ? END,
                    error_message=?,summary_cipher=COALESCE(?,summary_cipher),lease_until=NULL
                WHERE id=? AND lease_owner=? AND (status='CANCELLED' OR (status='RUNNING' AND lease_until>NOW(6)))
                """, status,error,summary==null ? null : cipher.encrypt(CanonicalJson.write(summary)),id,lease);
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
    private String compact(RuleResult result) {
        RuleResult compact = new RuleResult();
        compact.setAttemptNo(result.getAttemptNo());
        compact.setResumed(result.isResumed());
        compact.setTraceId(result.getTraceId());
        compact.setSuccess(result.isSuccess());
        compact.setErrorMessage(result.getErrorMessage());
        compact.setResult(result.getResult());
        compact.setExecuteTimeMs(result.getExecuteTimeMs());
        compact.setExecutionStatus(result.getExecutionStatus());
        compact.setExecutionIssues(result.getExecutionIssues());
        compact.setExecutionIdentity(result.getExecutionIdentity());
        return cipher.encrypt(CanonicalJson.write(compact));
    }

    void saveOffline(String id, int row, LocalDateTime time, RuleResult result) {
        jdbc.update("""
                INSERT INTO rule_test_result(run_id,row_no,trace_id,started_at,success,result_cipher,trace_cipher)
                VALUES(?,?,?,?,?,?,?)
                """,id,row,result.getTraceId(),time,result.isSuccess(),compact(result),traceCipher(result));
    }

    private String traceCipher(RuleResult result) {
        var frames = result.getTraces();
        return frames == null || frames.isEmpty() ? null : cipher.encrypt(TestRunCodec.packTrace(frames));
    }

    /** 详情按任务和行号读取，离线自填的追踪号不能用于查询生产日志。 */
    String trace(String id, int number) {
        var rows = jdbc.query(filter.filterSql("""
                SELECT r.trace_cipher FROM rule_test_result r WHERE r.run_id=? AND r.row_no=?
                  AND r.recovery_status IN ('FINAL','SUCCEEDED','FAILED_FINAL')
                """),(rs,i) -> rs.getString(1),id,number);
        return rows.isEmpty() || rows.get(0)==null ? null : TestRunCodec.unpackTrace(cipher.decrypt(rows.get(0)));
    }

    /** 分段读取，避免一次加载数百笔包含设计快照的追踪正文。 */
    void visitOfflineRows(String id, int total, java.util.function.BiConsumer<Integer,RuleResult> visitor) {
        String sql = filter.filterSql("""
                SELECT r.row_no,r.result_cipher,r.trace_cipher FROM rule_test_result r
                WHERE r.run_id=? AND r.row_no BETWEEN ? AND ? ORDER BY r.row_no
                """);
        for (int first=1; first<=total; first+=16) {
            jdbc.query(sql, rs -> {
                var result = TestRunCodec.read(cipher.decrypt(rs.getString(2)),RuleResult.class);
                String trace = rs.getString(3);
                if (trace!=null) result.setTraces(TestRunCodec.frames(TestRunCodec.unpackTrace(cipher.decrypt(trace))));
                visitor.accept(rs.getInt(1),result);
            },id,first,first+15);
        }
    }

    void saveProduction(String id, String lease, Row row, RuleResult result, String status, boolean batch) {
        String trace = batch && ("SUCCEEDED".equals(status) || "FAILED_FINAL".equals(status)) ? traceCipher(result) : null;
        finishProductionRow(id,lease,row.number(),row.attempt()+1,result,status,trace);
    }

    /** 在恢复其他行时保留原尝试的未知回执。没有再次派发，不增加尝试次数或改写断点。 */
    void retainUnknown(String id, String lease, Row row, String reason) {
        if (!"RUNNING".equals(row.state()) || row.attempt() < 1) throw new IllegalArgumentException("原订单未派发");
        row.result().setExecutionStatus("UNKNOWN");
        row.result().setErrorMessage(reason);
        finishProductionRow(id,lease,row.number(),row.attempt(),row.result(),"UNKNOWN",null);
    }

    private void finishProductionRow(String id, String lease, int number, int attempt,
                                     RuleResult result, String status, String trace) {
        requireChange(jdbc.update("""
                UPDATE rule_test_result SET success=?,result_cipher=?,recovery_status=?,trace_cipher=?
                WHERE run_id=? AND row_no=? AND attempt_no=? AND recovery_status='RUNNING'
                  AND EXISTS (SELECT 1 FROM rule_test_run t WHERE t.id=? AND t.lease_owner=?
                          AND (t.lease_until>NOW(6) OR t.status='CANCELLED'))
                """,result.isSuccess(),compact(result),status,trace,id,number,attempt,id,lease));
    }

    /** 从已完成的离线批次派生新记录。原记录、未修改行的执行时间及追踪均保持原样。 */
    @Transactional
    public String revised(Task previous, TestRunRequest request, int number, RuleResult replacement,
                          LocalDateTime started, Map<String,Object> summary) {
        String lease = UUID.randomUUID().toString();
        String id = create(request,previous.snapshot().schema(),(String)previous.header().get("targetName"),
                previous.owner(),(String)previous.header().get("applicant"),lease);
        int offset = replacement == null ? 1 : 0;
        int copied = jdbc.update("""
                INSERT INTO rule_test_result(run_id,row_no,trace_id,started_at,success,result_cipher,trace_cipher)
                SELECT ?,r.row_no - CASE WHEN r.row_no > ? THEN ? ELSE 0 END,
                       r.trace_id,r.started_at,r.success,r.result_cipher,r.trace_cipher
                FROM rule_test_result r JOIN rule_test_run t ON t.id=r.run_id
                WHERE r.run_id=? AND r.row_no<>? AND t.actor_user_id=? AND t.mode='OFFLINE'
                  AND t.batch=1 AND t.status='COMPLETED'
                """,id,number,offset,previous.id(),number,previous.owner());
        if (copied != request.rows().size() - (replacement == null ? 0 : 1)) {
            throw new IllegalArgumentException("原批次结果不完整，请重新执行");
        }
        if (replacement != null) saveOffline(id,number,started,replacement);
        finish(id,lease,"COMPLETED",null,summary);
        return id;
    }

    record Row(int number, LocalDateTime time, RuleResult result, String traceId, String state, int attempt) {
        boolean pending() { return "QUEUED".equals(state); }
        boolean unfinished() {
            return switch (state) {
                case "QUEUED","RUNNING","INTERRUPTED","FAILED_RETRYABLE","WAITING_EXTERNAL","IN_PROGRESS" -> true;
                default -> false;
            };
        }
    }

    List<Row> results(String id) {
        return jdbc.query(filter.filterSql("""
                SELECT r.row_no,r.started_at,r.result_cipher,r.trace_id,r.recovery_status,r.attempt_no
                FROM rule_test_result r WHERE r.run_id=? ORDER BY r.row_no
                """), (rs,i) -> {
            var result = TestRunCodec.read(cipher.decrypt(rs.getString(3)),RuleResult.class);
            byte[] raw = rs.getBytes(4);
            String trace = raw==null ? null : new String(raw,StandardCharsets.UTF_8);
            result.setTraceId(trace);
            String status = rs.getString(5);
            if ("RUNNING".equals(status) || "QUEUED".equals(status)) {
                result.setAttemptNo(rs.getInt(6));
                result.setResumed(rs.getInt(6)>1);
                result.setExecutionStatus(status);
                result.setErrorMessage("RUNNING".equals(status) ? "等待核实执行结果" : "未执行");
                result.setSuccess(false);
                result.setResult(null);
            }
            return new Row(rs.getInt(1),rs.getTimestamp(2).toLocalDateTime(),result,trace,status,rs.getInt(6));
        },id);
    }
}
