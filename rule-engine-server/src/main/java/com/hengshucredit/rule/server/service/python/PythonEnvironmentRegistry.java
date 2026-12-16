package com.hengshucredit.rule.server.service.python;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.hengshucredit.rule.model.dto.GovernanceDraftRequest;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.governance.*;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import com.hengshucredit.rule.server.service.ConsoleOperatorResolver;
import jakarta.annotation.Resource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/** 运行端证明制品已构建，MySQL 的治理状态单独决定新模型是否可以绑定它。 */
@Service
public class PythonEnvironmentRegistry implements GovernedResourceAdapter {
    static final String TYPE = GovernanceResourceTypes.PYTHON_ENVIRONMENT;
    private final JdbcTemplate jdbc;
    private final ConsoleProjectAccess projects;
    private final Set<String> preapproved;
    @Resource @Lazy private GovernanceApprovalService approvals;
    @Resource @Lazy private GovernanceResourceBootstrapService bootstrap;
    @Resource private ConsoleOperatorResolver operators;

    public PythonEnvironmentRegistry(JdbcTemplate jdbc, ConsoleProjectAccess projects,
            @Value("${RULE_PYTHON_PREAPPROVED_ENVIRONMENTS:}") String preapproved) {
        this.jdbc = jdbc;
        this.projects = projects;
        this.preapproved = Arrays.stream(preapproved.split(",")).map(String::trim).filter(s -> !s.isEmpty()).collect(Collectors.toUnmodifiableSet());
        if (this.preapproved.stream().anyMatch(id -> !id.matches("[0-9a-f]{64}"))) throw new IllegalArgumentException("受管 Python 环境预批准配置须为完整版本标识");
    }
    private record Version(long id, Long projectId, String key, String env, String base, String manifest, String state) {}
    private static final String COLUMNS = "id,project_id,version_key,env_digest,base_digest,manifest_json,state";
    private static final org.springframework.jdbc.core.RowMapper<Version> ROW = (r,n) ->
            new Version(r.getLong(1), r.getObject(2,Long.class), r.getString(3), r.getString(4), r.getString(5), r.getString(6), r.getString(7));

    @Transactional
    public JSONArray observe(Long owner, JSONArray catalog, boolean candidates) {
        Map<String,Version> known = new LinkedHashMap<>();
        for (Version version : jdbc.query("SELECT " + COLUMNS + " FROM rule_python_environment_version WHERE project_id IS NULL OR project_id=?", ROW, owner))
            known.put(version.key,version);
        JSONArray output = new JSONArray();
        for (int i=0; i<catalog.size(); i++) {
            JSONObject manifest = catalog.getJSONObject(i);
            String key = manifest.getString("id");
            Long project = manifest.getLong("projectId");
            if (project != null && (!Objects.equals(project,owner) || project <= 0)) continue;
            var scope = projects.current();
            if (scope != null && !scope.can("model:view",project)) continue;
            Version version = known.get(key);
            if (version == null) version = register(manifest,project);
            if (!Objects.equals(version.projectId,project) || !version.env.equals(manifest.getString("envDigest"))
                    || !version.base.equals(manifest.getString("baseProfileDigest"))) throw new IllegalStateException("环境版本标识与已登记清单不一致");
            if (!candidates && !"ACTIVE".equals(version.state)) continue;
            JSONObject item = JSON.parseObject(version.manifest);
            item.put("resourceId",version.id);
            item.put("state",version.state);
            output.add(item);
        }
        if (candidates && !output.isEmpty()) attachApprovals(output, owner);
        return output;
    }

    private Version register(JSONObject manifest, Long owner) {
        String key = manifest.getString("id"), env = manifest.getString("envDigest"), base = manifest.getString("baseProfileDigest");
        for (String digest : new String[]{key,env,base})
            if (digest == null || !digest.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("环境清单缺少有效的 SHA256 标识");
        boolean provisioned = owner == null && preapproved.contains(key) && manifest.get("requirements") instanceof List<?> requirements && requirements.isEmpty();
        jdbc.update("""
                INSERT INTO rule_python_environment_version(version_key,project_id,scope,env_digest,base_digest,manifest_json,state)
                VALUES (?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE version_key=version_key
                """, key,owner,owner == null ? "GLOBAL" : "PROJECT",env,base,CanonicalJson.write(manifest),provisioned ? "ACTIVE":"BUILT");
        Version version = get(key);
        if ("BUILT".equals(version.state)) {
            jdbc.update("""
                    INSERT INTO governed_resource(resource_type,resource_id,project_id,effective_version_no,effective_status)
                    VALUES (?,?,?,0,'DRAFT') ON DUPLICATE KEY UPDATE resource_id=resource_id
                    """,TYPE,version.id,owner);
        } else if (provisioned && bootstrap != null) bootstrap.ensure(TYPE,version.id);
        return version;
    }

    private void attachApprovals(JSONArray rows, Long owner) {
        var scope = projects.current();
        if (scope == null || scope.userId() == null) return;
        var visible = new LinkedHashMap<Long,JSONObject>();
        rows.forEach(value -> { var row=(JSONObject)value; visible.put(row.getLong("resourceId"),row); });
        jdbc.query("""
                SELECT r.id,r.resource_id,r.status FROM governance_approval_request r
                WHERE r.resource_type=? AND (r.project_id IS NULL OR r.project_id=0 OR r.project_id=?)
                AND (? OR r.actor_user_id=?) AND r.status IN ('EDITING','PENDING','APPROVED') ORDER BY r.id
                """, rs -> {
            JSONObject row = visible.get(rs.getLong(2));
            if (row != null) {
                row.put("requestId",rs.getLong(1)); row.put("approvalRequestId",rs.getLong(1));
                if (!"APPROVED".equals(rs.getString(3))) row.put("state",rs.getString(3));
            }
        },TYPE,owner,scope.globalCan("account:cross-record-view"),scope.userId());
    }

    private Version get(String key) {
        var rows = jdbc.query("SELECT " + COLUMNS + " FROM rule_python_environment_version WHERE version_key=?",ROW,key);
        if (rows.size()!=1) throw new IllegalArgumentException("未登记的 Python 环境版本");
        return rows.get(0);
    }
    private Version get(long id) {
        var rows = jdbc.query("SELECT " + COLUMNS + " FROM rule_python_environment_version WHERE id=?",ROW,id);
        if (rows.size()!=1) throw new IllegalArgumentException("未登记的 Python 环境治理资源");
        return rows.get(0);
    }

    public void requireActive(Long modelOwner, String key) {
        requireActive(modelOwner,get(key));
    }

    public boolean visibleForTransfer(Long owner) {
        var scope = projects.current();
        return scope != null && scope.can("model:view", owner);
    }

    public Map<String, Object> publishedTransferManifest(String key) {
        var version = get(key);
        projects.requireScope(version.projectId == null ? "GLOBAL" : "PROJECT", version.projectId);
        for (String permission : List.of("transfer:export", "model:view", "model:download"))
            projects.requirePermission(permission, version.projectId);
        if (!"ACTIVE".equals(version.state)) throw new IllegalArgumentException("只能导出已发布的 Python 环境");
        var result = CanonicalJson.readMap(version.manifest);
        result.put("envDigest", version.env);
        result.put("baseProfileDigest", version.base);
        return result;
    }

    /** 只供本机导出器选取可移植字段。模型可使用同项目或全局的冻结环境。 */
    public Map<String, Object> transferManifest(Long owner, String key, String envDigest, String baseDigest) {
        var version = get(key);
        projects.requirePermission("model:view", version.projectId);
        projects.requirePermission("model:download", version.projectId);
        if (version.projectId != null && !Objects.equals(version.projectId, owner)
                || !version.env.equals(envDigest) || !version.base.equals(baseDigest))
            throw new IllegalArgumentException("Python 环境归属或冻结摘要不匹配");
        return CanonicalJson.readMap(version.manifest);
    }

    /** Rebind only to an approved target environment with the exact frozen dependency and base digests. */
    public String transferEnvironment(Long modelOwner, String sourceKey, String envDigest, String baseDigest) {
        var scope = projects.current();
        return jdbc.query("SELECT " + COLUMNS + """
                 FROM rule_python_environment_version
                 WHERE state='ACTIVE' AND env_digest=? AND base_digest=? AND (project_id=? OR project_id IS NULL)
                 ORDER BY (version_key=?) DESC, (project_id IS NOT NULL) DESC, id
                """, ROW, envDigest, baseDigest, modelOwner, sourceKey).stream()
                .filter(version -> scope == null || scope.can("model:view", version.projectId))
                .map(Version::key)
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("目标项目缺少已发布且依赖、运行基座摘要匹配的 Python 环境"));
    }

    public void requireVisible(String key) {
        var version = get(key);
        projects.requireScope(version.projectId == null ? "GLOBAL" : "PROJECT", version.projectId);
        projects.requirePermission("model:view",version.projectId);
    }

    void requireActiveForDraft(Long modelOwner, String key) {
        var rows = jdbc.query("SELECT " + COLUMNS + " FROM rule_python_environment_version WHERE version_key=? FOR SHARE", ROW, key);
        if (rows.size() != 1) throw new IllegalArgumentException("未登记的 Python 环境版本");
        requireActive(modelOwner,rows.get(0));
    }

    private void requireActive(Long modelOwner, Version version) {
        if (!"ACTIVE".equals(version.state) || version.projectId != null && !Objects.equals(version.projectId,modelOwner))
            throw new IllegalArgumentException("请选择已发布且属于当前项目或全局的 Python 环境版本");
        projects.requirePermission("model:view", version.projectId);
    }

    /** 生效事务内与退役互斥。历史已发布执行身份可在退役后恢复和重放。 */
    public void requirePublication(com.hengshucredit.rule.model.entity.RuleModel model) {
        JSONObject config = JSON.parseObject(model.getModelConfig());
        var versions = jdbc.query("SELECT " + COLUMNS + " FROM rule_python_environment_version WHERE version_key=? FOR SHARE",
                ROW, config.getString("environmentVersionId"));
        if (versions.size() != 1) throw new IllegalArgumentException("Python 环境版本未登记");
        var env = versions.get(0);
        if (env.projectId != null && !Objects.equals(env.projectId,model.getProjectId()) || !env.env.equals(config.getString("envDigest"))
                || !env.base.equals(config.getString("baseProfileDigest"))) throw new IllegalArgumentException("冻结环境不属于该模型或其摘要不匹配");
        if ("ACTIVE".equals(env.state)) return;
        Integer historical = jdbc.queryForObject("""
                SELECT COUNT(*) FROM rule_model_version WHERE model_id=? AND status=1 AND model_format='PYTHON_PACKAGE'
                AND model_digest=? AND JSON_UNQUOTE(JSON_EXTRACT(model_config,'$.executionDigest'))=?
                AND JSON_UNQUOTE(JSON_EXTRACT(execution_snapshot_json,'$.model.publishedVersion'))=CAST(version AS CHAR)
                """, Integer.class,model.getId(),model.getModelDigest(),config.getString("executionDigest"));
        if (!"RETIRED".equals(env.state) || historical == null || historical == 0)
            throw new IllegalArgumentException("环境已退役，不能新发布依赖该环境的执行版本");
    }

    @Transactional
    public GovernanceRequestView request(String key, Long owner, boolean retire) {
        Version version = get(key);
        if (!Objects.equals(owner,version.projectId)) throw new IllegalArgumentException("环境所属项目与请求不一致");
        projects.requirePermission("model:python-code",0L);
        projects.requirePermission("model:view",owner);
        String actor = operators.resolve();
        List<Long> open = jdbc.queryForList("SELECT id FROM governance_approval_request WHERE active_resource_key=?",Long.class,TYPE+":"+version.id);
        if (!open.isEmpty()) {
            var view = approvals.detail(open.get(0)).request();
            if (!approvals.ownsRequest(actor,view.applicant())) throw new IllegalArgumentException("当前环境已有另一位申请人的审批单");
            if (retire != "DISABLE".equals(view.action())) throw new IllegalArgumentException("当前环境已有其他审批动作");
            return view;
        }
        if (!retire && "ACTIVE".equals(version.state)) {
            var previous = jdbc.queryForList("""
                    SELECT id FROM governance_approval_request WHERE resource_type=? AND resource_id=? AND status='APPROVED'
                    ORDER BY id DESC LIMIT 1
                    """, Long.class,TYPE,version.id);
            if (!previous.isEmpty()) return approvals.detail(previous.get(0)).request();
            throw new IllegalArgumentException("该环境已由部署预批准");
        }
        if (retire && !"ACTIVE".equals(version.state)) throw new IllegalArgumentException("仅可退役已发布的环境版本");
        var draft = new GovernanceDraftRequest();
        draft.setResourceType(TYPE); draft.setResourceId(version.id); draft.setProjectId(owner);
        draft.setAction(retire ? "DISABLE" : "RETIRED".equals(version.state) ? "ENABLE" : "CREATE");
        draft.setSnapshotJson(snapshot(version).snapshotJson());
        draft.setChangeSummary(retire ? "退役 Python 环境版本" : "发布已验证的 Python 环境版本");
        return GovernanceRequestView.from(approvals.createDraft(draft,actor));
    }

    private ResourceSnapshot snapshot(Version version) {
        JSONObject data=JSON.parseObject(version.manifest);
        data.put("environmentVersionId",version.key); data.put("id",version.id);
        data.put("scope",version.projectId == null ? "GLOBAL":"PROJECT");
        return new ResourceSnapshot(CanonicalJson.write(data),switch(version.state) {
            case "ACTIVE" -> "ACTIVE"; case "RETIRED" -> "DISABLED"; default -> "DRAFT";
        },null,null);
    }
    @Override public String resourceType() { return TYPE; }
    @Override public ResourceSnapshot loadEffective(Long id) {
        Version version = get(id.longValue());
        projects.requirePermission("model:view",version.projectId);
        return snapshot(version);
    }
    @Override public ResourceSnapshot normalizeDraft(ResourceSnapshot draft) {
        var submitted = JSON.parseObject(draft.snapshotJson());
        if (submitted.getLong("id") == null) throw new IllegalArgumentException("请选择受管构建生成的环境版本");
        ResourceSnapshot stored = loadEffective(submitted.getLong("id"));
        if (!CanonicalJson.sameDocument(stored.snapshotJson(),draft.snapshotJson())) throw new IllegalArgumentException("不允许改写已构建环境的清单或所属项目");
        return new ResourceSnapshot(stored.snapshotJson(), draft.effectiveStatus(),null,null);
    }
    @Override public List<GovernanceIssue> validate(ResourceSnapshot draft) { normalizeDraft(draft); return List.of(); }
    @Override public List<ResourceDependencyRef> collectDependencies(ResourceSnapshot draft) { return List.of(); }
    @Override public ResourceDiff diff(ResourceSnapshot left,ResourceSnapshot right) { return JsonResourceDiff.compare(left,right); }
    @Override public AppliedResource apply(ApprovalApplyContext context) {
        if (context.resourceId() == null || !context.resourceId().equals(JSON.parseObject(context.snapshot().snapshotJson()).getLong("id")))
            throw new IllegalArgumentException("环境审批单与目标资源不一致");
        normalizeDraft(context.snapshot());
        projects.requirePermission("model:python-code",0L);
        String before,after;
        switch(context.action()) {
            case "CREATE" -> { before="BUILT"; after="ACTIVE"; }
            case "ENABLE" -> { before="RETIRED"; after="ACTIVE"; }
            case "DISABLE" -> { before="ACTIVE"; after="RETIRED"; }
            case "RESTORE", "PROJECTION_RESTORE" -> {
                before = get(context.resourceId().longValue()).state;
                after = switch (context.snapshot().effectiveStatus()) {
                    case "ACTIVE" -> "ACTIVE";
                    case "DISABLED" -> "RETIRED";
                    default -> throw new IllegalArgumentException("历史环境版本的发布状态不可恢复");
                };
            }
            default -> throw new IllegalArgumentException("环境版本仅支持发布及退役");
        }
        if (jdbc.update("UPDATE rule_python_environment_version SET state=? WHERE id=? AND state=?",after,context.resourceId(),before)!=1)
            throw new IllegalStateException("环境发布状态已变化，请刷新后重试");
        return new AppliedResource(context.resourceId(),context.nextVersionNo(),"ACTIVE".equals(after)?"ACTIVE":"DISABLED",null);
    }
}
