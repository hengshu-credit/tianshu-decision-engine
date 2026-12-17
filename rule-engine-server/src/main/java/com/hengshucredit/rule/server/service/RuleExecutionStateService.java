package com.hengshucredit.rule.server.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import com.hengshucredit.rule.server.service.VariableResolutionInvocationCache.SourceStep;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.alibaba.fastjson.JSON;
import org.springframework.stereotype.Service;

import jakarta.annotation.Resource;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 跨请求、跨节点的规则恢复状态。该表保存检查点和状态，不替代执行日志。
 */
@Service
public class RuleExecutionStateService {
    @Resource
    private JdbcTemplate jdbcTemplate;
    @Resource private ExecutionOrderLifetime lifetime = ExecutionOrderLifetime.DEFAULT;
    static final String RESULT_EXPIRY = "COALESCE(GREATEST(expire_time,http_receipt_until),http_receipt_until,expire_time)";

    /**
     * 验证已保存结果的完整性，旧快照缺少空值或含序列化引用时仅允许从同一成功尝试的物理日志恢复业务输出。
     *
     * @param state 当前订单在数据库中的状态快照
     * @return 核验后的公开结果，不能确认归属时拒绝返回
     */
    public com.alibaba.fastjson.JSONObject publicResult(State state) {
        com.alibaba.fastjson.JSONObject stored;
        try {
            stored = JSON.parseObject(ExecutionOrderResult.verified(state.resultJson()), com.alibaba.fastjson.parser.Feature.DisableSpecialKeyDetect);
            if ("SUCCEEDED".equals(state.status())) {
                ExecutionOrderResult.verifySuccess(stored, state.rootTraceId(), "traceId");
                if (stored.get("revisionId") != null && state.currentRevisionId() != null && !state.currentRevisionId().equals(stored.getLong("revisionId"))
                        || stored.get("artifactDigest") != null && state.artifactDigest() != null && !state.artifactDigest().equals(stored.getString("artifactDigest")))
                    throw ExecutionOrderResult.invalidSnapshot();
                if (!stored.containsKey("success")) stored.put("success",true);
            }
        } catch (com.alibaba.fastjson.JSONException | NumberFormatException invalid) { throw ExecutionOrderResult.invalidSnapshot(); }
        stored.remove("experimentResolvedParams");
        var version = stored.remove("snapshotVersion");
        if (Integer.valueOf(2).equals(version) || Integer.valueOf(3).equals(version)
                || jdbcTemplate == null
                || !"SUCCEEDED".equals(state.status())) return stored;
        var outputs =
                jdbcTemplate.queryForList(
                        "SELECT output_result FROM rule_execution_log_current WHERE trace_id=? "
                                + "AND success=1 AND execution_project_id <=> ? AND root_rule_id=? AND COALESCE(attempt_no,1)=? "
                                + "AND revision_id <=> ? AND artifact_digest <=> ? AND output_result IS NOT NULL",
                        String.class,
                        state.rootTraceId(),
                        state.projectId(),
                        state.definitionId(),
                        state.attemptNo(),
                        state.currentRevisionId(),
                        state.artifactDigest());
        if (outputs.size() == 1)
            stored.put(
                    "result",
                    JSON.parse(
                            outputs.get(0),
                            com.alibaba.fastjson.parser.Feature.DisableSpecialKeyDetect));
        return stored;
    }

    /**
     * 从已核实快照恢复领域对象，并单独还原业务结果和轨迹以保留空值。
     *
     * @param state 当前订单在数据库中的状态快照
     * @return 可安全重放的成功执行结果
     */
    public com.hengshucredit.rule.model.dto.RuleResult completedResult(State state) {
        var snapshot = publicResult(state);
        com.hengshucredit.rule.model.dto.RuleResult result;
        try { result = snapshot.toJavaObject(com.hengshucredit.rule.model.dto.RuleResult.class); }
        catch (com.alibaba.fastjson.JSONException | IllegalArgumentException invalid) { throw ExecutionOrderResult.invalidSnapshot(); }
        // FastJSON's bean coercion round-trips Object properties without null map values.
        // Keep the business subtree exactly as it will be returned by the /result endpoint.
        result.setResult(snapshot.get("result"));
        if (snapshot.get("traces") instanceof java.util.List<?> traces) result.setTraces(new java.util.ArrayList<>(traces));
        return result;
    }

    /**
     * 按执行项目、规则和请求键摘要定位当前订单。
     *
     * @param projectId 当前业务所属项目主键
     * @param definitionId 规则定义主键
     * @param keyHash 用于定位幂等记录的请求键摘要
     * @return 匹配的规则执行状态，未找到时为空
     */
    public State find(Long projectId, Long definitionId, String keyHash) {
        List<State> rows = jdbcTemplate.query(
                "SELECT id, project_id, definition_id, rule_code, idempotency_key_hash, request_digest, "
                        + "root_trace_id, status, attempt_no, initial_revision_id, current_revision_id, "
                        + "current_artifact_digest, checkpoint_json, result_json, lease_owner, lease_until, error_message, " + RESULT_EXPIRY + " AS expire_time, dispatch_json "
                        + "FROM rule_execution_state WHERE project_id = ? AND definition_id = ? "
                        + "AND idempotency_key_hash = ? LIMIT 1",
                stateRowMapper(),
                projectId, definitionId, keyHash);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /**
     * 按根追踪号查找跨节点执行进度。
     *
     * @param rootTraceId 同一次逻辑执行共用的根追踪号
     * @return 对应订单状态，未命中时为空
     */
    public State findByRootTraceId(String rootTraceId) {
        if (rootTraceId == null || rootTraceId.isBlank()) return null;
        List<State> rows = jdbcTemplate.query(
                "SELECT id, project_id, definition_id, rule_code, idempotency_key_hash, request_digest, "
                        + "root_trace_id, status, attempt_no, initial_revision_id, current_revision_id, "
                        + "current_artifact_digest, checkpoint_json, result_json, lease_owner, lease_until, error_message, " + RESULT_EXPIRY + " AS expire_time, dispatch_json "
                        + "FROM rule_execution_state WHERE root_trace_id = ? LIMIT 1",
                stateRowMapper(), rootTraceId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /**
     * 将当前鉴权主体与接单时保存的调用身份核对。
     *
     * @param auth 已验证的业务凭据及项目授权
     * @param state 当前订单在数据库中的状态快照
     * @return 确认同一调用方时为 true
     */
    public boolean sameCaller(com.hengshucredit.rule.server.auth.ProjectAuthContext auth, State state) {
        if (auth.isGlobalAccess()) return true;
        try {
            var saved = JSON.parseObject(state.dispatchJson());
            if (saved != null && saved.getString("parentExperimentTrace") != null
                    && saved.get("authId") == null && saved.get("institutionId") == null && saved.get("globalKeyId") == null) {
                var parents = jdbcTemplate.query("SELECT project_id,dispatch_json FROM rule_experiment_execution_state "
                                + "WHERE experiment_trace_id=?", (rs, row) ->
                                java.util.Objects.equals(state.projectId(), rs.getObject(1, Long.class))
                                && ExecutionDispatch.sameCaller(auth, rs.getString(2)), saved.getString("parentExperimentTrace"));
                if (!parents.isEmpty()) return parents.get(0);
            }
            return ExecutionDispatch.matchesOwner(auth, saved);
        } catch (com.alibaba.fastjson.JSONException | NumberFormatException invalid) {
            return false;
        }
    }

    /**
     * 统一解析按业务键与追踪号查询到的状态行。
     *
     * @return 可还原规则状态、租约与分派信息的行映射器
     */
    private RowMapper<State> stateRowMapper() {
        return (rs, rowNum) -> new State(rs.getLong("id"), rs.getObject("project_id", Long.class),
                rs.getLong("definition_id"), rs.getString("rule_code"),
                rs.getString("idempotency_key_hash"), rs.getString("request_digest"),
                rs.getString("root_trace_id"), rs.getString("status"), rs.getInt("attempt_no"),
                rs.getObject("initial_revision_id", Long.class),
                rs.getObject("current_revision_id", Long.class),
                rs.getString("current_artifact_digest"), rs.getString("checkpoint_json"), rs.getString("result_json"),
                rs.getString("lease_owner"), rs.getObject("lease_until", LocalDateTime.class),
                rs.getString("error_message"), rs.getObject("expire_time", LocalDateTime.class), rs.getString("dispatch_json"));
    }

    /**
     * 使用默认保留时限尝试登记首个执行租约，兼容未携带分派信息的调用。
     *
     * @param projectId 当前业务所属项目主键
     * @param definitionId 规则定义主键
     * @param ruleCode 规则原始编码
     * @param keyHash 用于定位幂等记录的请求键摘要
     * @param requestDigest 本次原始请求内容的摘要
     * @param rootTraceId 同一次逻辑执行共用的根追踪号
     * @param revisionId 规则修订主键
     * @param artifactDigest 执行制品的内容摘要
     * @param owner 当前尝试的租约持有者标识
     * @param leaseSeconds 本次领取的租约秒数
     * @return 实际订单及是否由本次创建的标记
     */
    public Creation create(Long projectId, Long definitionId, String ruleCode, String keyHash,
                        String requestDigest, String rootTraceId, Long revisionId, String artifactDigest,
                        String owner, int leaseSeconds) {
        return create(projectId, definitionId, ruleCode, keyHash, requestDigest, rootTraceId,
                revisionId, artifactDigest, owner, leaseSeconds, 86400);
    }

    /**
     * 按显式保留期创建执行记录，沿用未持久化调用分派信息的入口。
     *
     * @param projectId 当前业务所属项目主键
     * @param definitionId 规则定义主键
     * @param ruleCode 规则原始编码
     * @param keyHash 用于定位幂等记录的请求键摘要
     * @param requestDigest 本次原始请求内容的摘要
     * @param rootTraceId 同一次逻辑执行共用的根追踪号
     * @param revisionId 规则修订主键
     * @param artifactDigest 执行制品的内容摘要
     * @param owner 当前尝试的租约持有者标识
     * @param leaseSeconds 本次领取的租约秒数
     * @param retentionSeconds 本次执行状态的保留秒数
     * @return 新建或已存在的状态及插入标记
     */
    public Creation create(Long projectId, Long definitionId, String ruleCode, String keyHash,
                        String requestDigest, String rootTraceId, Long revisionId, String artifactDigest,
                        String owner, int leaseSeconds, int retentionSeconds) {
        return create(projectId, definitionId, ruleCode, keyHash, requestDigest, rootTraceId, revisionId, artifactDigest,
                owner, leaseSeconds, retentionSeconds, null);
    }

    /**
     * 创建绑定输入摘要、规则修订和执行身份的订单，遇到重复业务键时复查原记录。
     *
     * @param projectId 当前业务所属项目主键
     * @param definitionId 规则定义主键
     * @param ruleCode 规则原始编码
     * @param keyHash 用于定位幂等记录的请求键摘要
     * @param requestDigest 本次原始请求内容的摘要
     * @param rootTraceId 同一次逻辑执行共用的根追踪号
     * @param revisionId 规则修订主键
     * @param artifactDigest 执行制品的内容摘要
     * @param owner 当前尝试的租约持有者标识
     * @param leaseSeconds 本次领取的租约秒数
     * @param retentionSeconds 本次执行状态的保留秒数
     * @param dispatch 冻结的调用身份与分派策略
     * @return 可用于幂等分派的订单和首次插入标记
     */
    Creation create(Long projectId, Long definitionId, String ruleCode, String keyHash, String requestDigest,
                    String rootTraceId, Long revisionId, String artifactDigest, String owner,
                    int leaseSeconds, int retentionSeconds, String dispatch) {
        int inserted = jdbcTemplate.update(
                    "INSERT IGNORE INTO rule_execution_state "
                            + "(project_id, definition_id, rule_code, idempotency_key_hash, request_digest, "
                            + "root_trace_id, status, attempt_no, initial_revision_id, current_revision_id, "
                            + "current_artifact_digest, lease_owner, lease_until, expire_time, create_time, update_time, dispatch_json) "
                    + "VALUES (?, ?, ?, ?, ?, ?, 'RUNNING', 1, ?, ?, ?, ?, DATE_ADD(NOW(6), INTERVAL ? SECOND), "
                    + "DATE_ADD(NOW(6), INTERVAL ? SECOND), NOW(6), NOW(6), ?)",
                    projectId, definitionId, ruleCode, keyHash, requestDigest, rootTraceId,
                    revisionId, revisionId, artifactDigest, owner, leaseSeconds, retentionSeconds, dispatch);
        State state = find(projectId, definitionId, keyHash);
        if (state == null) throw new IllegalStateException("无法创建或读取规则执行状态");
        return new Creation(state, inserted == 1);
    }

    /**
     * 将已受理的业务输入和执行配置登记为待处理订单，供后台按同一追踪号领取。
     *
     * @param projectId 当前业务所属项目主键
     * @param definitionId 规则定义主键
     * @param ruleCode 规则原始编码
     * @param key 业务请求键的摘要
     * @param digest 原始请求内容摘要
     * @param trace 关联执行请求的根追踪号
     * @param revision 当时的规则修订主键
     * @param artifact 当时使用的制品摘要
     * @param ttl 订单保留期限，单位为秒
     * @param checkpoint 已完成步骤的初始检查点
     * @param dispatch 冻结的调用身份与分派策略
     */
    public void enqueue(Long projectId, Long definitionId, String ruleCode, String key, String digest,
                        String trace, Long revision, String artifact, int ttl, String checkpoint, ExecutionDispatch dispatch) {
        jdbcTemplate.update("INSERT INTO rule_execution_state (project_id,definition_id,rule_code,idempotency_key_hash,request_digest,"
                        + "root_trace_id,status,attempt_no,initial_revision_id,current_revision_id,current_artifact_digest,checkpoint_json,dispatch_json,expire_time) "
                        + "VALUES (?,?,?,?,?,?,'QUEUED',0,?,?,?,?,?,DATE_ADD(NOW(6),INTERVAL ? SECOND)) ON DUPLICATE KEY UPDATE id=id",
                projectId, definitionId, ruleCode, key, digest, trace, revision, revision, artifact, checkpoint, CanonicalJson.write(dispatch), ttl);
    }

    /**
     * 按规则业务键清理符合到期条件的原订单及关联信息。
     *
     * @param projectId 当前业务所属项目主键
     * @param definitionId 规则定义主键
     * @param keyHash 用于定位幂等记录的请求键摘要
     */
    @org.springframework.transaction.annotation.Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public void deleteExpired(Long projectId, Long definitionId, String keyHash) {
        deleteExpiredBusinessKey(false, projectId, definitionId, keyHash);
    }

    /**
     * 在相同业务键下区分实验与规则订单，按可回收条件处理已到期的执行身份。
     *
     * @param experiment 是否处理实验订单
     * @param projectId 当前业务所属项目主键
     * @param resourceId 规则定义或实验主键
     * @param keyHash 用于定位幂等记录的请求键摘要
     */
    @org.springframework.transaction.annotation.Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public void deleteExpiredBusinessKey(boolean experiment, Long projectId, Long resourceId, String keyHash) {
        String table = experiment ? "rule_experiment_execution_state" : "rule_execution_state";
        String key = experiment ? "request_key_hash" : "idempotency_key_hash";
        String resource = experiment ? "experiment_id" : "definition_id";
        String trace = experiment ? "experiment_trace_id" : "root_trace_id";
        String expired = " WHERE project_id=? AND " + resource + "=? AND " + key + "=? AND expire_time<=NOW(6)";
        // 业务键可以重新接单，原追踪号和 HTTP 幂等键仍指向同一个旧结果。R+主键与业务键命名空间不相交。
        jdbcTemplate.update("UPDATE " + table + " SET " + key + "=CONCAT('R',LPAD(HEX(id),63,'0'))" + expired
                        + " AND status='SUCCEEDED' AND http_receipt_until>NOW(6)", projectId, resourceId, keyHash);
        var traces = jdbcTemplate.queryForList("SELECT " + trace + " FROM " + table + expired
                        + " AND (http_receipt_until IS NULL OR http_receipt_until<=NOW(6)) "
                        + "AND (status='SUCCEEDED' OR dispatch_json IS NULL AND status NOT IN ('RUNNING','QUEUED','FAILED_FINAL','OUTCOME_UNKNOWN')) "
                        + "AND (lease_until IS NULL OR lease_until<=NOW(6)) FOR UPDATE",
                String.class, projectId, resourceId, keyHash);
        deleteTraces(experiment, traces);
    }

    /**
     * 使用现有执行身份尝试获取订单租约，保留期沿用租约时长。
     *
     * @param id 规则执行状态主键
     * @param owner 当前尝试的租约持有者标识
     * @param leaseSeconds 本次领取的租约秒数
     * @return 成功占有执行权时为 true
     */
    public boolean claim(Long id, String owner, int leaseSeconds) {
        return claim(id, owner, leaseSeconds, null, null);
    }

    /**
     * 按给定修订与摘要尝试接管可恢复订单，同步更新执行目标。
     *
     * @param id 规则执行状态主键
     * @param owner 当前尝试的租约持有者标识
     * @param leaseSeconds 本次领取的租约秒数
     * @param currentRevisionId 当前执行目标的修订主键
     * @param currentArtifactDigest 当前发布制品的摘要
     * @return 当前调用成功取得租约时为 true
     */
    public boolean claim(Long id, String owner, int leaseSeconds,
                         Long currentRevisionId, String currentArtifactDigest) {
        return claim(id, owner, leaseSeconds, leaseSeconds, currentRevisionId, currentArtifactDigest);
    }

    /**
     * 按独立的租约和保留期限领取可重试状态，未额外限定尝试序号。
     *
     * @param id 规则执行状态主键
     * @param owner 当前尝试的租约持有者标识
     * @param leaseSeconds 本次领取的租约秒数
     * @param retentionSeconds 本次执行状态的保留秒数
     * @param currentRevisionId 当前执行目标的修订主键
     * @param currentArtifactDigest 当前发布制品的摘要
     * @return 已有订单成功转为本次运行时为 true
     */
    public boolean claim(Long id, String owner, int leaseSeconds, int retentionSeconds,
                         Long currentRevisionId, String currentArtifactDigest) {
        return claimAttempt(id,owner,leaseSeconds,retentionSeconds,currentRevisionId,currentArtifactDigest,null,false);
    }

    /**
     * 原子校验执行窗口、父订单、租约与预期尝试，领取成功时递增次数、清空旧结果并更新版本。
     *
     * @param id 规则执行状态主键
     * @param owner 当前尝试的租约持有者标识
     * @param leaseSeconds 本次领取的租约秒数
     * @param retentionSeconds 本次执行状态的保留秒数
     * @param currentRevisionId 当前执行目标的修订主键
     * @param currentArtifactDigest 当前发布制品的摘要
     * @param expectedAttempt 调用方读取的原尝试序号，空值不额外比较
     * @param queuedOnly 是否限定队列可领取的状态
     * @return 仅条件更新命中一行时为 true
     */
    boolean claimAttempt(Long id, String owner, int leaseSeconds, int retentionSeconds, Long currentRevisionId,
                         String currentArtifactDigest, Integer expectedAttempt, boolean queuedOnly) {
        return jdbcTemplate.update(
                "UPDATE rule_execution_state SET lease_owner = ?, lease_until = DATE_ADD(NOW(6), INTERVAL ? SECOND), "
                        + "attempt_no = attempt_no + 1, status = 'RUNNING', "
                        + "current_revision_id = COALESCE(?, current_revision_id), "
                        + "current_artifact_digest = COALESCE(?, current_artifact_digest), "
                        + "expire_time = DATE_ADD(NOW(6), INTERVAL ? SECOND), result_json = NULL, "
                        + "finish_time = NULL, update_time = NOW(6) "
                        + "WHERE id = ? AND (status <> 'SUCCEEDED' OR NOT (current_revision_id <=> ? AND current_artifact_digest <=> ?)) "
                        + ExecutionOrderLifetime.RECLAIMABLE + lifetime.withinWindow()
                        + " AND NOT " + ExecutionOrderLifetime.STOPPED_PARENT
                        + " AND (lease_owner IS NULL OR lease_until <= NOW(6) OR lease_owner = ?) "
                        + "AND (? IS NULL OR attempt_no=?) AND (NOT ? OR status IN ('QUEUED','RUNNING') OR status='WAITING_EXTERNAL' AND lease_until<=NOW(6))",
                owner, leaseSeconds, currentRevisionId, currentArtifactDigest, retentionSeconds, id,
                currentRevisionId, currentArtifactDigest, owner, expectedAttempt, expectedAttempt, queuedOnly) == 1;
    }

    /**
     * 按当前持有者写入阶段、来源进度及实际修订，使用默认租约策略。
     *
     * @param id 规则执行状态主键
     * @param owner 当前尝试的租约持有者标识
     * @param status 本次需要记录的订单阶段
     * @param checkpointJson 供后续恢复使用的检查点 JSON
     * @param currentRevisionId 当前执行目标的修订主键
     * @param currentArtifactDigest 当前发布制品的摘要
     * @param errorMessage 失败原因，成功时可为空
     */
    public void checkpoint(Long id, String owner, String status, String checkpointJson,
                           Long currentRevisionId, String currentArtifactDigest, String errorMessage) {
        checkpoint(id, owner, status, checkpointJson, currentRevisionId, currentArtifactDigest,
                errorMessage, 120);
    }

    /**
     * 在有效租约下更新恢复检查点及错误原因，并按指定时限处理租约。
     *
     * @param id 规则执行状态主键
     * @param owner 当前尝试的租约持有者标识
     * @param status 本次需要记录的订单阶段
     * @param checkpointJson 供后续恢复使用的检查点 JSON
     * @param currentRevisionId 当前执行目标的修订主键
     * @param currentArtifactDigest 当前发布制品的摘要
     * @param errorMessage 失败原因，成功时可为空
     * @param leaseSeconds 本次领取的租约秒数
     */
    @org.springframework.transaction.annotation.Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public void checkpoint(Long id, String owner, String status, String checkpointJson,
                           Long currentRevisionId, String currentArtifactDigest, String errorMessage,
                           int leaseSeconds) {
        int effectiveLeaseSeconds = Math.max(30, Math.min(3600, leaseSeconds));
        int changed = jdbcTemplate.update(
                "UPDATE rule_execution_state SET status = ?, checkpoint_json = ?, "
                        + "current_revision_id = ?, current_artifact_digest = ?, error_message = LEFT(?,1024), update_time = NOW(6) "
                        + ", lease_until = DATE_ADD(NOW(6), INTERVAL ? SECOND) "
                        + "WHERE id = ? AND lease_owner = ?" + lifetime.liveLease() + " AND NOT " + ExecutionOrderLifetime.STOPPED_PARENT,
                status, checkpointJson, currentRevisionId, currentArtifactDigest, errorMessage,
                effectiveLeaseSeconds, id, owner);
        if (changed != 1) throw new IllegalStateException("执行租约已失效，已停止写入旧断点");
        persistCheckpoint(id);
    }

    /**
     * 将状态表中的检查点同步到根步骤，重复写入按追踪号和根步骤更新。
     *
     * @param stateId 订单持久化状态主键
     */
    private void persistCheckpoint(Long stateId) {
        jdbcTemplate.update(
                "INSERT INTO rule_execution_checkpoint "
                        + "(root_trace_id, step_id, step_type, step_status, source_revision_id, "
                        + "source_artifact_digest, resolved_value, update_time, create_time) "
                        + "SELECT root_trace_id,'__ROOT__','ROOT',status,current_revision_id,current_artifact_digest,checkpoint_json,NOW(6),NOW(6) "
                        + "FROM rule_execution_state WHERE id=? "
                        + "ON DUPLICATE KEY UPDATE step_status = VALUES(step_status), "
                        + "source_revision_id = VALUES(source_revision_id), "
                        + "source_artifact_digest = VALUES(source_artifact_digest), "
                        + "resolved_value = VALUES(resolved_value), update_time = NOW(6)",
                stateId);
    }

    /**
     * 按根追踪及来源步骤保存已解析结果、输入摘要和快照身份。
     *
     * @param rootTraceId 同一次逻辑执行共用的根追踪号
     * @param step 已取得进度或结果的来源步骤
     * @param revisionId 规则修订主键
     * @param artifactDigest 执行制品的内容摘要
     */
    public void persistSourceStep(String rootTraceId, SourceStep step,
                                  Long revisionId, String artifactDigest) {
        writeStep(null, null, rootTraceId, step, revisionId, artifactDigest, false);
    }

    /**
     * 按步骤主键首次写入或更新结果及尝试记录，指定执行者时要求有效租约，过期回写会失败。
     *
     * @param stateId 订单持久化状态主键
     * @param owner 当前尝试的租约持有者标识
     * @param rootTraceId 同一次逻辑执行共用的根追踪号
     * @param step 已取得进度或结果的来源步骤
     * @param revisionId 规则修订主键
     * @param artifactDigest 执行制品的内容摘要
     * @param experiment 是否处理实验订单
     */
    private void writeStep(Long stateId, String owner, String rootTraceId, SourceStep step, Long revisionId, String artifactDigest, boolean experiment) {
        if (rootTraceId == null || step == null || step.getSourceKey() == null) return;
        var args = new java.util.ArrayList<>(java.util.Arrays.asList(rootTraceId, step.getSourceKey(), step.getSourceType(),
                step.getStatus(), step.getInputDigest(), step.getDependencyDigest(), revisionId, artifactDigest,
                "MODEL".equals(step.getSourceType()) ? null : JSON.toJSONString(step.getValue()), encodeResponse(step), stepDetails(step)));
        String source = " SELECT ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NOW(6), NOW(6)";
        if (stateId != null) {
            source += (experiment ? " FROM rule_experiment_execution_state" : " FROM rule_execution_state")
                    + " WHERE id=? AND lease_owner=?" + lifetime.liveLease()
                    + (experiment ? "" : " AND NOT " + ExecutionOrderLifetime.STOPPED_PARENT) + " FOR SHARE";
            args.add(stateId); args.add(owner);
        }
        int changed = jdbcTemplate.update(
                "INSERT INTO rule_execution_checkpoint "
                        + "(root_trace_id, step_id, step_type, step_status, input_digest, dependency_digest, "
                        + "source_revision_id, source_artifact_digest, resolved_value, external_result, attempt_history, update_time, create_time) "
                        + source + " ON DUPLICATE KEY UPDATE step_type = VALUES(step_type), step_status = VALUES(step_status), "
                        + "input_digest = VALUES(input_digest), dependency_digest = VALUES(dependency_digest), "
                        + "source_revision_id = VALUES(source_revision_id), source_artifact_digest = VALUES(source_artifact_digest), "
                        + "resolved_value = VALUES(resolved_value), external_result = VALUES(external_result), "
                        + "attempt_history = VALUES(attempt_history), update_time = NOW(6)",
                args.toArray());
        if (stateId != null && changed == 0) throw new IllegalStateException("订单执行租约已失效，无法记录外数步骤");
    }

    /**
     * 按来源类型编码恢复信息，外数保留步骤元数据，其他来源附带配置摘要和状态。
     *
     * @param step 已取得进度或结果的来源步骤
     * @return 检查点中用于还原尝试过程的 JSON 文本
     */
    private static String stepDetails(SourceStep step) {
        if ("EXTERNAL_API".equals(step.getSourceType())) return CanonicalJson.write(step.getMetadata());
        var details = new java.util.LinkedHashMap<String,Object>();
        details.put("format", 1);
        details.put("configDigest", step.getConfigDigest());
        details.put("sourceStates", step.getSourceStates());
        details.put("metadata", step.getMetadata());
        return CanonicalJson.write(details);
    }

    /**
     * 将来源响应编码到检查点，外数使用专用回执格式以保留原始取值。
     *
     * @param step 已取得进度或结果的来源步骤
     * @return 可用于后续恢复的响应文本
     */
    private static String encodeResponse(SourceStep step) {
        return "EXTERNAL_API".equals(step.getSourceType()) ? ExternalResponseReceipt.encode(step.getResponse())
                : JSON.toJSONString(step.getResponse());
    }

    /**
     * 在规则订单有效租约下登记已完成的来源步骤及对应修订摘要。
     *
     * @param stateId 订单持久化状态主键
     * @param owner 当前尝试的租约持有者标识
     * @param trace 关联执行请求的根追踪号
     * @param step 已取得进度或结果的来源步骤
     * @param revision 当时的规则修订主键
     * @param digest 执行内容的摘要
     */
    void persistLeasedStep(Long stateId, String owner, String trace, SourceStep step, Long revision, String digest) {
        writeStep(stateId, owner, trace, step, revision, digest, false);
    }

    /**
     * 向实验订单保存路由阶段的来源步骤，写入时核实实验租约。
     *
     * @param stateId 订单持久化状态主键
     * @param owner 当前尝试的租约持有者标识
     * @param trace 关联执行请求的根追踪号
     * @param step 已取得进度或结果的来源步骤
     */
    void persistExperimentStep(Long stateId, String owner, String trace, SourceStep step) {
        writeStep(stateId, owner, trace, step, null, null, true);
    }

    /**
     * 合并各并行供应商在最近一次根检查点之后单独写入的外数回执。
     *
     * @param traceId 本次调用的追踪号
     * @return 按步骤标识索引的可恢复结果
     */
    public java.util.Map<String, Object> externalSteps(String traceId) {
        java.util.Map<String, Object> steps = new java.util.LinkedHashMap<>();
        jdbcTemplate.query("SELECT step_id,step_type,step_status,input_digest,dependency_digest,resolved_value,external_result,attempt_history "
                        + "FROM rule_execution_checkpoint WHERE root_trace_id=? AND step_type IN ('EXTERNAL_API','VARIABLE','MODEL')", rs -> {
            String key = ExternalApiRequestPlan.checkpointIdentity(rs.getString("step_id"));
            String type = rs.getString("step_type");
            var step = new java.util.LinkedHashMap<String,Object>();
            step.put("sourceType", type);
            step.put("status", rs.getString("step_status"));
            var details = JSON.parseObject(rs.getString("attempt_history"));
            if ("EXTERNAL_API".equals(type)) {
                step.put("response", ExternalResponseReceipt.decode(rs.getString("external_result")));
                step.put("metadata", details);
            } else {
                // Older variable rows lack fingerprints. Their complete root snapshot remains authoritative.
                if (details == null || details.getIntValue("format") != 1) return;
                step.putAll(details);
                step.put("inputDigest", rs.getString("input_digest"));
                step.put("dependencyDigest", rs.getString("dependency_digest"));
                step.put("value", JSON.parse(rs.getString("resolved_value")));
                step.put("response", JSON.parse(rs.getString("external_result")));
            }
            steps.put(key, step);
        }, traceId);
        return steps;
    }

    /**
     * 以默认保留策略提交订单结果及检查点，结束本次执行。
     *
     * @param id 规则执行状态主键
     * @param owner 当前尝试的租约持有者标识
     * @param status 本次需要记录的订单阶段
     * @param checkpointJson 供后续恢复使用的检查点 JSON
     * @param resultJson 已序列化的执行结果快照
     * @param errorMessage 失败原因，成功时可为空
     */
    @org.springframework.transaction.annotation.Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public void finish(Long id, String owner, String status, String checkpointJson, String resultJson,
                       String errorMessage) {
        finish(id, owner, status, checkpointJson, resultJson, errorMessage, false, 86400);
    }

    /**
     * 检查父子追踪下是否有可继续轮询的外数任务，排除失败、未知和需人工重试的步骤。
     *
     * @param trace 关联执行请求的根追踪号
     * @param child 待核对的子规则追踪号
     * @return 存在可继续查询的原任务且没有阻断步骤时为 true
     */
    boolean canPollOriginal(String trace, String child) {
        return Boolean.TRUE.equals(jdbcTemplate.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM rule_execution_checkpoint WHERE root_trace_id IN (?,?) AND step_type='EXTERNAL_API' "
                        + "AND step_status='WAITING_EXTERNAL' AND JSON_EXTRACT(attempt_history,'$.blockedStepId') IS NULL "
                        + "AND COALESCE(JSON_EXTRACT(attempt_history,'$.manualRetry'),false)=false "
                        + "AND (JSON_LENGTH(attempt_history,'$.completedStepIds')>0 OR JSON_LENGTH(attempt_history,'$.registrations')>0)) "
                        + "AND NOT EXISTS(SELECT 1 FROM rule_execution_checkpoint WHERE root_trace_id IN (?,?) AND step_type='EXTERNAL_API' "
                        + "AND (step_status IN ('UNKNOWN','FAILED') OR JSON_EXTRACT(attempt_history,'$.blockedStepId') IS NOT NULL))",
                Boolean.class, trace, child, trace, child));
    }

    /**
     * 在租约仍有效且父订单未停止时提交结果，更新保留期限和已绑定回执，释放执行者并同步根检查点。
     *
     * @param id 规则执行状态主键
     * @param owner 当前尝试的租约持有者标识
     * @param status 本次需要记录的订单阶段
     * @param checkpointJson 供后续恢复使用的检查点 JSON
     * @param resultJson 已序列化的执行结果快照
     * @param errorMessage 失败原因，成功时可为空
     * @param pollOriginal 是否为继续轮询原外数任务保留短暂等待期
     * @param retentionSeconds 本次执行状态的保留秒数
     */
    @org.springframework.transaction.annotation.Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public void finish(Long id, String owner, String status, String checkpointJson, String resultJson, String errorMessage,
                       boolean pollOriginal, int retentionSeconds) {
        int changed = jdbcTemplate.update(
                "UPDATE rule_execution_state SET status = ?, checkpoint_json = ?, result_json = ?, error_message = LEFT(?,1024), "
                        + "lease_owner=NULL,lease_until=CASE WHEN ? THEN DATE_ADD(NOW(6),INTERVAL 30 SECOND) ELSE NULL END, "
                        + "expire_time=TIMESTAMPADD(SECOND,?,NOW(6)), " + lifetime.renewBoundReceipt()
                        + ", finish_time = NOW(6), update_time = NOW(6) "
                        + "WHERE id = ? AND lease_owner = ?" + lifetime.liveLease() + " AND NOT " + ExecutionOrderLifetime.STOPPED_PARENT,
                status, checkpointJson, resultJson, errorMessage, pollOriginal, retentionSeconds, id, owner);
        if (changed != 1) throw new IllegalStateException("执行租约已失效，无法提交旧尝试结果");
        persistCheckpoint(id);
    }

    /**
     * 先锁定已过保留期的成功订单，同事务删除回执。未完成实验的子策略仍可能用于恢复。
     *
     * @param experiment 是否处理实验订单
     */
    @org.springframework.transaction.annotation.Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public void purgeCompleted(boolean experiment) {
        String table = experiment ? "rule_experiment_execution_state" : "rule_execution_state";
        String traceColumn = experiment ? "experiment_trace_id" : "root_trace_id";
        String parentCheck = experiment ? "" : " AND NOT EXISTS (SELECT 1 FROM rule_experiment_execution_state parent "
                + "WHERE parent.experiment_trace_id=JSON_UNQUOTE(JSON_EXTRACT(s.dispatch_json,'$.parentExperimentTrace')) "
                + "AND (parent.status<>'SUCCEEDED' OR parent.expire_time>NOW(6) OR parent.http_receipt_until>NOW(6)))";
        var traces = jdbcTemplate.queryForList("SELECT " + traceColumn + " FROM " + table + " s WHERE s.expire_time<=NOW(6) "
                + "AND (s.http_receipt_until IS NULL OR s.http_receipt_until<=NOW(6)) "
                + "AND s.status='SUCCEEDED' AND s.dispatch_json IS NOT NULL" + parentCheck
                + " ORDER BY s.http_receipt_until,s.expire_time LIMIT 16 FOR UPDATE SKIP LOCKED", String.class);
        deleteTraces(experiment, traces);
    }

    /**
     * 按已锁定的追踪号集合清理可回收订单及其关联记录。
     *
     * @param experiment 是否处理实验订单
     * @param traces 本次确认可清理的根追踪号列表
     */
    void deleteTraces(boolean experiment, List<String> traces) {
        if (traces.isEmpty()) return;
        String table = experiment ? "rule_experiment_execution_state" : "rule_execution_state";
        String traceColumn = experiment ? "experiment_trace_id" : "root_trace_id";
        String placeholders = String.join(",", java.util.Collections.nCopies(traces.size(), "?"));
        jdbcTemplate.update("DELETE FROM rule_execution_checkpoint WHERE root_trace_id IN (" + placeholders + ")", traces.toArray());
        jdbcTemplate.update("DELETE FROM " + table + " WHERE " + traceColumn + " IN (" + placeholders + ")", traces.toArray());
    }

    /**
     * 跨节点规则执行的持久化状态，关联幂等请求、实际修订、来源检查点、回执与当前租约。
     *
     * @param id 规则执行状态主键
     * @param projectId 当前业务所属项目主键
     * @param definitionId 规则定义主键
     * @param ruleCode 规则原始编码
     * @param keyHash 用于定位幂等记录的请求键摘要
     * @param requestDigest 本次原始请求内容的摘要
     * @param rootTraceId 同一次逻辑执行共用的根追踪号
     * @param status 本次需要记录的订单阶段
     * @param attemptNo 本次执行尝试的序号
     * @param initialRevisionId 首次受理执行时的规则修订主键
     * @param currentRevisionId 当前执行目标的修订主键
     * @param artifactDigest 执行制品的内容摘要
     * @param checkpointJson 供后续恢复使用的检查点 JSON
     * @param resultJson 已序列化的执行结果快照
     * @param leaseOwner 本次执行持有的租约标识
     * @param leaseUntil 本次执行租约的截止时刻
     * @param errorMessage 失败原因，成功时可为空
     * @param expireTime 执行状态过期时间
     * @param dispatchJson 序列化保存的分派信息
     */
    public record State(Long id, Long projectId, Long definitionId, String ruleCode,
                        String keyHash, String requestDigest, String rootTraceId, String status,
                        int attemptNo, Long initialRevisionId, Long currentRevisionId,
                        String artifactDigest, String checkpointJson, String resultJson, String leaseOwner,
                        LocalDateTime leaseUntil, String errorMessage, LocalDateTime expireTime, String dispatchJson) {
        /**
         * 兼容没有分派信息的历史规则状态，其余订单字段按已保存值恢复。
         *
         * @param id 规则执行状态主键
         * @param projectId 当前业务所属项目主键
         * @param definitionId 规则定义主键
         * @param ruleCode 规则原始编码
         * @param keyHash 用于定位幂等记录的请求键摘要
         * @param requestDigest 本次原始请求内容的摘要
         * @param rootTraceId 同一次逻辑执行共用的根追踪号
         * @param status 本次需要记录的订单阶段
         * @param attemptNo 本次执行尝试的序号
         * @param initialRevisionId 首次受理执行时的规则修订主键
         * @param currentRevisionId 当前执行目标的修订主键
         * @param artifactDigest 执行制品的内容摘要
         * @param checkpointJson 供后续恢复使用的检查点 JSON
         * @param resultJson 已序列化的执行结果快照
         * @param leaseOwner 本次执行持有的租约标识
         * @param leaseUntil 本次执行租约的截止时刻
         * @param errorMessage 失败原因，成功时可为空
         * @param expireTime 执行状态过期时间
         */
        public State(Long id, Long projectId, Long definitionId, String ruleCode, String keyHash, String requestDigest,
                     String rootTraceId, String status, int attemptNo, Long initialRevisionId, Long currentRevisionId,
                     String artifactDigest, String checkpointJson, String resultJson, String leaseOwner, LocalDateTime leaseUntil,
                     String errorMessage, LocalDateTime expireTime) {
            this(id, projectId, definitionId, ruleCode, keyHash, requestDigest, rootTraceId, status, attemptNo, initialRevisionId,
                    currentRevisionId, artifactDigest, checkpointJson, resultJson, leaseOwner, leaseUntil, errorMessage, expireTime, null);
        }
        /**
         * 从子策略的分派记录回查实验订单。
         *
         * @return 所属实验的追踪号，非实验子策略时为空
         */
        public String parentExperimentTrace() {
            return dispatchJson == null ? null : JSON.parseObject(dispatchJson).getString("parentExperimentTrace");
        }

        /**
         * 为恢复实验子策略重建分组、试算、外数和名单匹配时点等取值选项。
         *
         * @return 实验分组对应的解析配置，缺少实验上下文时为空
         */
        public VariableResolveOptions groupOptions() {
            if (parentExperimentTrace() == null) return null;
            var saved = JSON.parseObject(dispatchJson);
            var group = saved.getObject("experimentGroup", VariableResolveOptions.ExperimentGroup.class);
            if (group == null) return null;
            var options = VariableResolveOptions.defaults();
            options.setExperimentGroup(group);
            options.setDryRun(saved.getBooleanValue("dryRun"));
            options.setSkipApiSources(saved.getBooleanValue("skipApiSources"));
            String at = saved.getString("listMatchTime");
            if (at != null) options.setListMatchTime(LocalDateTime.parse(at));
            return options;
        }

        /**
         * 仅对顶层规则还原原始执行分派信息。
         *
         * @return 请求分派信息，旧记录或实验子策略返回 null
         */
        public ExecutionDispatch dispatch() { return dispatchJson == null || JSON.parseObject(dispatchJson).containsKey("parentExperimentTrace") ? null : JSON.parseObject(dispatchJson, ExecutionDispatch.class); }
    }

    /**
     * 首次受理时的状态写入结果，供调用方区分首次执行与业务键重放。
     *
     * @param state 新建或已存在的订单状态
     * @param inserted 是否由本事务成功插入
     */
    public record Creation(State state, boolean inserted) { }
}
