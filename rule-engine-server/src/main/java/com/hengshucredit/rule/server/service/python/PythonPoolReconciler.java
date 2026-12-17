package com.hengshucredit.rule.server.service.python;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.hengshucredit.rule.model.ApiResponse;
import com.hengshucredit.rule.model.entity.RuleModel;
import com.hengshucredit.rule.server.model.ModelFileFormat;
import com.hengshucredit.rule.server.python.protocol.ModelKey;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import com.hengshucredit.rule.server.security.RequirePermission;
import com.hengshucredit.rule.server.service.RuleModelService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.io.Reader;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** 核验撤回或驳回的 Python 草稿是否仍有引用。只有审批归属、签名身份与保留记录均已查清时，才允许节点回收空闲进程。 */
@RestController
@RequestMapping("/api/rule/model")
public class PythonPoolReconciler {
    private static final Logger LOG = LoggerFactory.getLogger(PythonPoolReconciler.class);
    private static final ObjectMapper JSON = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private final JdbcTemplate jdbc;
    private final PythonRuntimeClient runtime;
    private final ConsoleProjectAccess access;
    private final RuleModelService models;
    private final int idleMillis;

    /**
     * 装配退池所需的治理查询与授权服务，限制最短空闲时间在一天以内。
     *
     * @param jdbc 查询和写入业务库的JDBC模板
     * @param runtime 调用受管Python运行时的客户端
     * @param access 项目与账户权限校验器
     * @param models 模型配置和版本服务
     * @param idleMillis 允许退池前的最短空闲毫秒数
     */
    public PythonPoolReconciler(JdbcTemplate jdbc, PythonRuntimeClient runtime, ConsoleProjectAccess access,
                                RuleModelService models, @Value("${RULE_PYTHON_DRAFT_MIN_IDLE_MS:60000}") int idleMillis) {
        if (idleMillis < 0 || idleMillis > 86_400_000) throw new IllegalArgumentException("空闲时间超出支持范围");
        this.jdbc = jdbc;
        this.runtime = runtime;
        this.access = access;
        this.models = models;
        this.idleMillis = idleMillis;
    }

    /**
     * 指定审批单内要核验的唯一执行版本。
     *
     * @param executionDigest 模型冻结执行摘要
     */
    public record Request(String executionDigest) {}
    /**
     * 锁定治理资源后保存审批归属，供查验历史引用。
     *
     * @param id 治理资源表主键
     * @param project 所属项目主键，全局范围为空
     */
    private record Resource(long id, Long project) {}
    /**
     * 读取审批终态和两份候选快照，回收前还需核实申请人身份。
     *
     * @param status 审批单当前状态
     * @param project 所属项目主键，全局范围为空
     * @param actor 申请人的稳定账户主键
     * @param draft 编辑阶段的模型快照
     * @param submitted 送审时的模型快照
     */
    private record Draft(String status, Long project, Long actor, Stored draft, Stored submitted) {}
    /**
     * 仅保留核验历史执行身份需要的字段，避免反序列化大文件。
     *
     * @param id 快照内可选的模型主键
     * @param projectId 所属项目主键，全局资源为空
     * @param modelFormat 模型格式
     * @param modelFileName 用于识别旧格式的文件名
     * @param modelDigest 模型包内容摘要
     * @param modelConfig 含执行身份与签名的模型配置
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    private record Stored(Long id, Long projectId, String modelFormat, String modelFileName,
                          String modelDigest, JsonNode modelConfig) {}
    /**
     * 从历史执行快照提取模型部分参与引用保护。
     *
     * @param model 冻结的模型身份与配置
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    private record Execution(Stored model) {}

    /**
     * 按治理写入顺序加锁，核对申请人、项目、审批终态及签名执行摘要，排除其他引用后才通知运行时。
     *
     * @param id 模型主键
     * @param draftId 模型草稿所属审批单主键
     * @param request 待回收的执行摘要
     * @return 各节点的已回收、已冷却、仍在使用或不可用状态
     */
    @PostMapping("/{id}/python-drafts/{draftId}/retire-pool")
    @RequirePermission("model:python-code")
    @Transactional(isolation = Isolation.READ_COMMITTED, timeout = 15)
    public ApiResponse<List<Map<String,Object>>> retire(@PathVariable Long id, @PathVariable Long draftId, @RequestBody Request request) {
        models.requirePythonManagement();
        if (id == null || id <= 0 || draftId == null || draftId <= 0 || request == null
                || request.executionDigest() == null || !request.executionDigest().matches("[0-9a-f]{64}"))
            throw new IllegalArgumentException("需要模型 ID、撤回草稿 ID 和精确执行摘要");
        // Same lock order as GovernanceApprovalService.requireMutableRequest and final publication.
        var resources = jdbc.query("""
                SELECT id,project_id FROM governed_resource WHERE resource_type='MODEL' AND resource_id=? FOR UPDATE
                """, (rs, n) -> new Resource(rs.getLong("id"), rs.getObject("project_id", Long.class)), id);
        if (resources.size() != 1) throw unknown();
        Resource owner = resources.get(0);
        access.requireScope(owner.project == null ? "GLOBAL" : "PROJECT", owner.project);
        access.requirePermission("model:python-code", owner.project);
        access.requirePermission("model:approve", owner.project);
        access.requirePermission("approval:approve", owner.project);
        if (owner.project == null) access.requireGlobalEditable();
        var requests = jdbc.query("""
                SELECT project_id,actor_user_id,status,draft_snapshot_json,submitted_snapshot_json FROM governance_approval_request
                WHERE id=? AND resource_type='MODEL' AND resource_id=? FOR UPDATE
                """, (rs, n) -> new Draft(rs.getString("status"), rs.getObject("project_id", Long.class),
                rs.getObject("actor_user_id", Long.class),
                read(rs.getCharacterStream("draft_snapshot_json"), Stored.class),
                read(rs.getCharacterStream("submitted_snapshot_json"), Stored.class)), draftId, id);
        if (requests.size() != 1) throw unknown();
        Draft draft = requests.get(0);
        var actor = access.current();
        if (actor == null || draft.actor == null || !Objects.equals(actor.userId(), draft.actor) && !actor.globalCan("account:cross-record-view"))
            throw unknown();
        if (!Objects.equals(owner.project, draft.project) || !List.of("CANCELLED", "REJECTED").contains(draft.status))
            throw new IllegalArgumentException("仅能回收本项目已撤回或已驳回的模型草稿");
        ModelKey key = key(draft.draft, id, owner.project);
        if (key == null || !key.getExecutionDigest().equals(request.executionDigest())) {
            key = key(draft.submitted, id, owner.project);
            if (key == null || !key.getExecutionDigest().equals(request.executionDigest()))
                throw new IllegalArgumentException("草稿不包含指定的签名执行版本");
        }
        requireUnreferenced(owner, id, draftId, key);
        var states = runtime.retireWithdrawn(key, idleMillis);
        LOG.info("已检查撤回 Python 草稿的常驻进程 项目={} 模型={} 审批单={} 执行摘要={} 节点={}",
                owner.project, id, draftId, key.getExecutionDigest(), states);
        return ApiResponse.ok(states);
    }

    /**
     * 加锁检查当前配置、历史版本、其他有效申请和发布作业，仍有引用或无法证明安全时阻止回收。
     *
     * @param owner 已锁定的治理资源
     * @param model 模型主键
     * @param draft 已选定并排除的审批单主键
     * @param target 待回收的完整执行身份
     */
    private void requireUnreferenced(Resource owner, long model, long draft, ModelKey target) {
        jdbc.query("SELECT project_id,model_format,model_file_name,model_digest,model_config FROM rule_model WHERE id=? FOR UPDATE",
                (RowCallbackHandler) rs -> {
                    if (!Objects.equals(owner.project, rs.getObject("project_id", Long.class))) throw unknown();
                    protect(columns(rs), model, owner.project, target);
                }, model);
        jdbc.query("""
                SELECT model_format,model_file_name,model_digest,model_config,execution_snapshot_json
                FROM rule_model_version WHERE model_id=? FOR UPDATE
                """, (RowCallbackHandler) rs -> {
            protect(columns(rs), model, owner.project, target);
            Execution execution = read(rs.getCharacterStream("execution_snapshot_json"), Execution.class);
            if (execution != null) {
                if (execution.model == null) throw unknown();
                protect(execution.model, model, owner.project, target);
            }
        }, model);
        jdbc.query("SELECT snapshot_json FROM governed_resource_version WHERE governed_resource_id=? FOR UPDATE",
                (RowCallbackHandler) rs -> protect(read(rs.getCharacterStream(1), Stored.class), model, owner.project, target), owner.id);
        jdbc.query("""
                SELECT draft_snapshot_json,submitted_snapshot_json FROM governance_approval_request
                WHERE resource_type='MODEL' AND resource_id=? AND id<>? AND status NOT IN ('CANCELLED','REJECTED') FOR UPDATE
                """, (RowCallbackHandler) rs -> {
            protect(read(rs.getCharacterStream(1), Stored.class), model, owner.project, target);
            Stored submitted = read(rs.getCharacterStream(2), Stored.class);
            if (submitted != null) protect(submitted, model, owner.project, target);
        }, model, draft);
        if (!jdbc.queryForList("""
                SELECT state FROM rule_python_model_rollout WHERE model_id=? AND execution_digest=?
                AND state NOT IN ('FAILED','INVALID') FOR UPDATE
                """, String.class, model, target.getExecutionDigest()).isEmpty()) throw referenced();
    }

    /**
     * 从当前模型或历史版本查询结果中提取签名核验所需列。
     *
     * @param rs 已定位到目标记录的结果集
     * @return 未附加外部归属的模型记录
     * @throws SQLException 查询模型运行数据失败
     */
    private static Stored columns(ResultSet rs) throws SQLException {
        return new Stored(null, null, rs.getString("model_format"), rs.getString("model_file_name"),
                rs.getString("model_digest"), read(rs.getCharacterStream("model_config"), JsonNode.class));
    }

    /**
     * 将保留记录与待退池版本比较，身份不明或命中同一版本时终止回收。
     *
     * @param stored 从历史记录提取的模型字段
     * @param id 模型主键
     * @param project 所属项目主键，全局范围为空
     * @param target 待回收的完整执行身份
     */
    private void protect(Stored stored, long id, Long project, ModelKey target) {
        if (stored == null) throw unknown();
        if (target.equals(key(stored, id, project))) throw referenced();
    }

    /**
     * 核对模型归属、格式及签名，拒绝身份不确定的旧记录。
     *
     * @param stored 从历史记录提取的模型字段
     * @param id 模型主键
     * @param project 所属项目主键，全局范围为空
     * @return 经验证的 Python 执行身份，空记录或已知非 Python 模型返回空
     */
    private ModelKey key(Stored stored, long id, Long project) {
        if (stored == null) return null;
        String format = stored.modelFormat;
        if (format == null || format.isBlank()) format = ModelFileFormat.detect(stored.modelFileName);
        if ("PMML".equals(format) || "ONNX".equals(format)) return null;
        if (!ModelFileFormat.PYTHON.equals(format) || stored.modelConfig == null || stored.modelConfig.isNull()
                || stored.id != null && stored.id != id || stored.projectId != null && !Objects.equals(stored.projectId, project))
            throw unknown();
        RuleModel bound = new RuleModel();
        bound.setId(id);
        bound.setProjectId(project);
        bound.setModelDigest(stored.modelDigest);
        bound.setModelConfig(stored.modelConfig.isTextual() ? stored.modelConfig.textValue() : stored.modelConfig.toString());
        return runtime.boundKey(bound);
    }

    /**
     * 从数据库字符流读取核验需要的字段并关闭流，损坏的历史记录阻止回收。
     *
     * @param <T> 模型配置或快照的目标类型
     * @param source 数据库返回的字符流
     * @param type 投影使用的目标类
     * @return 解析结果，无输入流时为空
     */
    private static <T> T read(Reader source, Class<T> type) {
        if (source == null) return null;
        // Jackson skips unrelated package bodies and dependency payloads without materializing them.
        try (source) {
            return JSON.readValue(source, type);
        } catch (IOException invalid) {
            throw new IllegalArgumentException("历史模型记录无法验证，保留常驻版本", invalid);
        }
    }

    /**
     * 遇到来源或归属无法验证的记录时保留进程。
     *
     * @return 向调用者说明无法核实历史身份的异常
     */
    private static IllegalArgumentException unknown() {
        return new IllegalArgumentException("模型归属或历史执行身份无法确认，保留常驻版本");
    }
    /**
     * 检测到有效引用时中止退池流程。
     *
     * @return 说明已有资源仍在使用该版本的异常
     */
    private static IllegalArgumentException referenced() {
        return new IllegalArgumentException("模型生效配置、历史、其他草稿或发布作业仍引用此版本");
    }
}
