package com.hengshucredit.rule.server.service.python;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.hengshucredit.rule.model.dto.GovernanceDraftRequest;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.governance.*;
import com.hengshucredit.rule.server.security.ConsoleAccessDeniedException;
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

    /**
     * 读取部署预批准清单，启动时拒绝不完整的环境版本标识。
     *
     * @param jdbc 查询和写入业务库的JDBC模板
     * @param projects 项目范围和操作权限校验器
     * @param preapproved 以逗号分隔的完整环境版本标识
     */
    public PythonEnvironmentRegistry(JdbcTemplate jdbc, ConsoleProjectAccess projects,
            @Value("${RULE_PYTHON_PREAPPROVED_ENVIRONMENTS:}") String preapproved) {
        this.jdbc = jdbc;
        this.projects = projects;
        this.preapproved = Arrays.stream(preapproved.split(",")).map(String::trim).filter(s -> !s.isEmpty()).collect(Collectors.toUnmodifiableSet());
        if (this.preapproved.stream().anyMatch(id -> !id.matches("[0-9a-f]{64}"))) throw new IllegalArgumentException("受管 Python 环境预批准配置须为完整版本标识");
    }
    /**
     * 保存运行时清单与治理状态的对应关系，用于判定模型能否绑定该版本。
     *
     * @param id 环境治理资源主键
     * @param projectId 所属项目主键，全局资源为空
     * @param key 环境版本的完整标识
     * @param env 环境内容摘要
     * @param base 运行基座摘要
     * @param manifest 持久化的规范JSON清单
     * @param state BUILT/ACTIVE/RETIRED治理状态
     * @param deleted 统一治理流程已删除此登记，冻结制品仍可供历史执行使用
     */
    private record Version(long id, Long projectId, String key, String env, String base, String manifest, String state,
                           boolean deleted) {}
    private static final String COLUMNS = """
            id,project_id,version_key,env_digest,base_digest,manifest_json,state,
            EXISTS (SELECT 1 FROM governed_resource g WHERE g.resource_type='PYTHON_ENVIRONMENT'
                AND g.resource_id=rule_python_environment_version.id AND g.effective_status='DELETED')
            """;
    private static final org.springframework.jdbc.core.RowMapper<Version> ROW = (r,n) ->
            new Version(r.getLong(1), r.getObject(2,Long.class), r.getString(3), r.getString(4), r.getString(5), r.getString(6), r.getString(7), r.getBoolean(8));

    /**
     * 对照运行时目录登记首次发现的版本，核对项目和冻结摘要后筛选可见记录。
     *
     * @param owner 所属项目主键，全局环境为空
     * @param catalog 运行时返回的原始环境目录
     * @param candidates 是否保留非生效版本并附加审批信息
     * @return 附有治理主键和状态的环境清单
     */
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
            JSONObject item = JSON.parseObject(version.manifest);
            long revision = manifest.getLongValue("catalogRevision");
            if (revision > item.getLongValue("catalogRevision")) {
                version = recordRebuild(version, revision);
            }
            if (version.deleted || !candidates && !"ACTIVE".equals(version.state)) continue;
            item.remove("catalogRevision");
            item.put("resourceId",version.id);
            item.put("state",version.state);
            output.add(item);
        }
        if (candidates && !output.isEmpty()) attachApprovals(output, owner);
        return output;
    }

    /** 按治理锁顺序串行处理重建和删除。旧目录、旧任务均不能恢复删除记录或覆盖较新的登记。 */
    private Version recordRebuild(Version version, long revision) {
        var states = jdbc.queryForList("SELECT effective_status FROM governed_resource WHERE resource_type=? AND resource_id=? FOR UPDATE",
                String.class, TYPE, version.id);
        Version current = jdbc.queryForObject("SELECT " + COLUMNS + " FROM rule_python_environment_version WHERE id=? FOR UPDATE",
                ROW, version.id);
        JSONObject manifest = JSON.parseObject(current.manifest);
        if (revision <= manifest.getLongValue("catalogRevision")) return current;
        manifest.put("catalogRevision", revision);
        // 仅删除后的重建重新成为候选。保留全部历史修订，不沿用删除审批作为新草稿的生效版本。
        boolean recreated = states.contains("DELETED");
        jdbc.update("UPDATE rule_python_environment_version SET manifest_json=?,state=? WHERE id=?",
                CanonicalJson.write(manifest), recreated ? "BUILT" : current.state, version.id);
        if (recreated) jdbc.update("""
                UPDATE governed_resource SET effective_status='DRAFT',effective_version_id=NULL,effective_version_no=0,
                    lock_version=lock_version+1 WHERE resource_type=? AND resource_id=? AND effective_status='DELETED'
                """, TYPE, version.id);
        return get(version.id);
    }

    /**
     * 幂等登记运行时构建结果，仅全局且没有额外依赖的预批准版本可直接生效。
     *
     * @param manifest 运行时生成的环境清单
     * @param owner 所属项目主键，全局环境为空
     * @return 重新读取的环境登记记录
     */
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

    /**
     * 为调用者可见的环境补充审批单主键和待办状态，跨账户记录需单独授权。
     *
     * @param rows 需要原地补充审批信息的环境列表
     * @param owner 所属项目主键，全局环境为空
     */
    private void attachApprovals(JSONArray rows, Long owner) {
        var scope = projects.current();
        if (scope == null || scope.userId() == null) return;
        var visible = new LinkedHashMap<Long,JSONObject>();
        rows.forEach(value -> { var row=(JSONObject)value; visible.put(row.getLong("resourceId"),row); });
        jdbc.query("""
                SELECT r.id,r.resource_id,r.status,r.action FROM governance_approval_request r
                WHERE r.resource_type=? AND (r.project_id IS NULL OR r.project_id=0 OR r.project_id=?)
                AND (? OR r.actor_user_id=?) AND r.status IN ('EDITING','PENDING','APPROVED') ORDER BY r.id
                """, rs -> {
            JSONObject row = visible.get(rs.getLong(2));
            if (row != null) {
                row.put("requestId",rs.getLong(1)); row.put("approvalRequestId",rs.getLong(1));
                if (!"APPROVED".equals(rs.getString(3))) {
                    row.put("state",rs.getString(3));
                    row.put("approvalAction",rs.getString(4));
                }
            }
        },TYPE,owner,scope.globalCan("account:cross-record-view"),scope.userId());
    }

    /**
     * 按运行时版本标识读取唯一登记行，记录缺失时拒绝后续操作。
     *
     * @param key 环境版本的完整标识
     * @return 包含清单与发布状态的登记记录
     */
    private Version get(String key) {
        var rows = jdbc.query("SELECT " + COLUMNS + " FROM rule_python_environment_version WHERE version_key=?",ROW,key);
        if (rows.size()!=1 || rows.get(0).deleted) throw new IllegalArgumentException("未登记或已删除的 Python 环境版本");
        return rows.get(0);
    }
    /**
     * 按治理资源主键查找环境，用于审批快照的加载和应用。
     *
     * @param id 环境治理资源主键
     * @return 唯一的环境登记记录
     */
    private Version get(long id) {
        var rows = jdbc.query("SELECT " + COLUMNS + " FROM rule_python_environment_version WHERE id=?",ROW,id);
        if (rows.size()!=1) throw new IllegalArgumentException("未登记的 Python 环境治理资源");
        return rows.get(0);
    }

    /**
     * 新模型绑定前确认所选版本已发布、项目匹配且当前账户可见。
     *
     * @param modelOwner 模型所属项目主键，全局模型为空
     * @param key 环境版本的完整标识
     */
    public void requireActive(Long modelOwner, String key) {
        requireActive(modelOwner,get(key));
    }

    /**
     * 导出资源列表时检查调用者对环境所属范围的模型查看权限。
     *
     * @param owner 所属项目主键，全局环境为空
     * @return 是否可以向当前调用者展示该范围内的环境
     */
    public boolean visibleForTransfer(Long owner) {
        if (projects.current() == null) return false;
        try {
            projects.requirePermission("model:view", owner); // 审批执行时还要检查迁移申请人。
            return true;
        } catch (ConsoleAccessDeniedException denied) {
            return false;
        }
    }

    /** 迁移预检只读目录与登记的交集，不通过 observe 登记、恢复或更新版本。 */
    public List<JSONObject> transferCatalog(Long owner, JSONArray catalog) {
        if (catalog.isEmpty() || !visibleForTransfer(owner)) return List.of();
        var live = new LinkedHashMap<String, JSONObject>();
        for (int i = 0; i < catalog.size(); i++) {
            if (!(catalog.get(i) instanceof Map<?, ?>)) continue;
            var row = catalog.getJSONObject(i);
            if (row.get("id") instanceof String id)
                live.put(id, live.containsKey(id) ? null : row); // 不接受目录中身份不唯一的版本。
        }
        var result = new java.util.ArrayList<JSONObject>();
        for (var version : jdbc.query("SELECT " + COLUMNS + """
                 FROM rule_python_environment_version
                 WHERE (project_id IS NULL OR project_id=?) AND state IN ('ACTIVE','BUILT','RETIRED')
                """, ROW, owner != null && owner > 0 ? owner : null)) {
            var row = live.get(version.key);
            // 清单必须和受管构建时冻结的内容一致，包括依赖、设备及 catalogRevision，不能只信运行端声明的摘要。
            if (row == null || version.deleted || !visibleForTransfer(version.projectId)
                    || !Objects.equals(Objects.toString(version.projectId, null), row.getString("projectId"))
                    || !version.env.equals(row.get("envDigest")) || !version.base.equals(row.get("baseProfileDigest"))
                    || !CanonicalJson.sameDocument(version.manifest, CanonicalJson.write(row))) continue;
            var item = new JSONObject();
            for (String field : List.of("id", "name", "projectId", "envDigest", "baseProfileDigest", "pythonVersion", "profile",
                    "requirements", "dependencies")) item.put(field, row.get(field));
            item.put("state", version.state);
            result.add(item);
        }
        return result;
    }

    /**
     * 导出已发布环境前校验项目范围、迁移导出及模型下载权限。
     *
     * @param key 环境版本的完整标识
     * @return 补齐环境与基座摘要的环境清单
     */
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

    /**
     * 只供本机导出器选取可移植字段。模型可使用同项目或全局的冻结环境。
     *
     * @param owner 所属项目主键，全局环境为空
     * @param key 环境版本的完整标识
     * @param envDigest 冻结的环境内容摘要
     * @param baseDigest 冻结的运行基座摘要
     * @return 按冻结摘要核对后的原始环境清单
     */
    public Map<String, Object> transferManifest(Long owner, String key, String envDigest, String baseDigest) {
        var version = get(key);
        projects.requirePermission("model:view", version.projectId);
        projects.requirePermission("model:download", version.projectId);
        if (version.projectId != null && !Objects.equals(version.projectId, owner)
                || !version.env.equals(envDigest) || !version.base.equals(baseDigest))
            throw new IllegalArgumentException("Python 环境归属或冻结摘要不匹配");
        return CanonicalJson.readMap(version.manifest);
    }

    /**
     * 导入模型时只匹配已审批且环境和基座摘要均一致的版本，优先原标识，再选项目专属环境。
     *
     * @param modelOwner 模型所属项目主键，全局模型为空
     * @param sourceKey 来源环境版本标识
     * @param envDigest 冻结的环境内容摘要
     * @param baseDigest 冻结的运行基座摘要
     * @return 可在目标项目重新绑定的环境版本标识
     */
    public String transferEnvironment(Long modelOwner, String sourceKey, String envDigest, String baseDigest) {
        var scope = projects.current();
        projects.requirePermission("model:view", modelOwner);
        return jdbc.query("SELECT " + COLUMNS + """
                 FROM rule_python_environment_version
                 WHERE state='ACTIVE' AND env_digest=? AND base_digest=? AND (project_id=? OR project_id IS NULL)
                 ORDER BY (version_key=?) DESC, (project_id IS NOT NULL) DESC, id
                """, ROW, envDigest, baseDigest, modelOwner, sourceKey).stream()
                .filter(version -> !version.deleted && (scope == null || visibleForTransfer(version.projectId)))
                .map(Version::key)
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("目标项目缺少已发布且依赖、运行基座摘要匹配的 Python 环境"));
    }

    /** 在导入事务内锁住唯一选中的登记行，复核发布状态、权限和本次运行目录所见的不可变身份。 */
    public void lockTransferEnvironment(Long owner, String key, String envDigest, String baseDigest) {
        projects.requirePermission("model:view", owner);
        var rows = jdbc.query("SELECT " + COLUMNS + " FROM rule_python_environment_version WHERE version_key=? FOR UPDATE", ROW, key);
        if (rows.size() != 1 || !rows.get(0).env.equals(envDigest) || !rows.get(0).base.equals(baseDigest))
            throw new IllegalArgumentException("目标 Python 环境已变化，请重新预检");
        requireActive(owner, rows.get(0));
    }

    /**
     * 查询环境引用前检查该版本所属范围和模型查看权限。
     *
     * @param key 环境版本的完整标识
     */
    public void requireVisible(String key) {
        var version = get(key);
        projects.requireScope(version.projectId == null ? "GLOBAL" : "PROJECT", version.projectId);
        projects.requirePermission("model:view",version.projectId);
    }

    /**
     * 保存迁移草稿时用共享锁复核目标环境，防止审批退役并发改变可用性。
     *
     * @param modelOwner 模型所属项目主键，全局模型为空
     * @param key 环境版本的完整标识
     */
    void requireActiveForDraft(Long modelOwner, String key) {
        var rows = jdbc.query("SELECT " + COLUMNS + " FROM rule_python_environment_version WHERE version_key=? FOR SHARE", ROW, key);
        if (rows.size() != 1) throw new IllegalArgumentException("未登记的 Python 环境版本");
        requireActive(modelOwner,rows.get(0));
    }

    /**
     * 校验登记记录已生效且属于模型项目或全局，并检查查看权限。
     *
     * @param modelOwner 模型所属项目主键，全局模型为空
     * @param version 已登记的环境记录
     */
    private void requireActive(Long modelOwner, Version version) {
        if (version.deleted || !"ACTIVE".equals(version.state) || version.projectId != null && !Objects.equals(version.projectId,modelOwner))
            throw new IllegalArgumentException("请选择已发布且属于当前项目或全局的 Python 环境版本");
        projects.requirePermission("model:view", version.projectId);
    }

    /**
     * 生效事务内与退役互斥。历史已发布执行身份可在退役后恢复和重放。
     *
     * @param model 绑定冻结执行身份的模型
     */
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

    /**
     * 根据当前状态创建发布、重新启用或退役草稿，同一申请人相同动作可复用已有审批单。
     *
     * @param key 环境版本的完整标识
     * @param owner 所属项目主键，全局环境为空
     * @param retire 为真时申请退役，否则申请发布或重新启用
     * @return 创建或找到的环境审批记录
     */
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

    /**
     * 将运行时清单补齐为治理快照，区分资源主键与环境版本标识。
     *
     * @param version 已登记的环境记录
     * @return 带治理生效状态的规范快照
     */
    private ResourceSnapshot snapshot(Version version) {
        JSONObject data=JSON.parseObject(version.manifest);
        data.remove("catalogRevision");
        data.put("environmentVersionId",version.key); data.put("id",version.id);
        data.put("scope",version.projectId == null ? "GLOBAL":"PROJECT");
        return new ResourceSnapshot(CanonicalJson.write(data),switch(version.state) {
            case "ACTIVE" -> "ACTIVE"; case "RETIRED" -> "DISABLED"; default -> "DRAFT";
        },null,null);
    }
    /**
     * 供审批适配器注册表按资源类型选择本实现。
     *
     * @return Python 环境资源类型标识
     */
    @Override public String resourceType() { return TYPE; }
    /**
     * 校验当前账户可见性后加载环境最新的持久化状态。
     *
     * @param id 环境治理资源主键
     * @return 由登记清单生成的治理快照
     */
    @Override public ResourceSnapshot loadEffective(Long id) {
        Version version = get(id.longValue());
        projects.requirePermission("model:view",version.projectId);
        if (version.deleted) throw new IllegalArgumentException("环境版本已删除");
        return snapshot(version);
    }
    /**
     * 对比提交内容与受管构建清单，拒绝改写所属项目或环境内容。
     *
     * @param draft 治理流程提交的环境快照
     * @return 沿用存储清单并保留申请目标状态的快照
     */
    @Override public ResourceSnapshot normalizeDraft(ResourceSnapshot draft) {
        var submitted = JSON.parseObject(draft.snapshotJson());
        if (submitted.getLong("id") == null) throw new IllegalArgumentException("请选择受管构建生成的环境版本");
        ResourceSnapshot stored = loadEffective(submitted.getLong("id"));
        if (!CanonicalJson.sameDocument(stored.snapshotJson(),draft.snapshotJson())) throw new IllegalArgumentException("不允许改写已构建环境的清单或所属项目");
        return new ResourceSnapshot(stored.snapshotJson(), draft.effectiveStatus(),null,null);
    }
    /**
     * 送审前复用草稿规范化检查，非法改写会直接抛出异常。
     *
     * @param draft 治理流程提交的环境快照
     * @return 校验通过时的空问题列表
     */
    @Override public List<GovernanceIssue> validate(ResourceSnapshot draft) { normalizeDraft(draft); return List.of(); }

    @Override public List<GovernanceIssue> validate(ResourceSnapshot draft, String action) {
        normalizeDraft(draft);
        if ("DELETE".equals(action)) {
            Version version = get(JSON.parseObject(draft.snapshotJson()).getLongValue("id"));
            String issue = deletionIssue(version, false);
            if (issue != null) return List.of(GovernanceIssue.error("ENVIRONMENT_DELETE_BLOCKED", issue, TYPE, version.id, "$"));
        }
        return List.of();
    }

    /** 检查所有项目的冻结引用，只返回是否占用，不能按申请人的模型列表范围漏掉其他项目的引用。 */
    private String deletionIssue(Version version, boolean draft) {
        if (!(draft ? "BUILT" : "RETIRED").equals(version.state)) return "仅可删除未发布或已退役的环境，已发布环境请先退役";
        if (!jdbc.queryForList("SELECT 1 FROM rule_model_version WHERE python_environment_version_key=? LIMIT 1",
                Integer.class, version.key).isEmpty()) return "环境仍被模型版本引用，无法删除";
        return null;
    }
    /**
     * 环境的依赖由运行时锁文件冻结，无需额外引用治理资源。
     *
     * @param draft 治理流程提交的环境快照
     * @return 空的治理依赖列表
     */
    @Override public List<ResourceDependencyRef> collectDependencies(ResourceSnapshot draft) { return List.of(); }
    /**
     * 审批展示时按 JSON 内容比较前后两个环境快照。
     *
     * @param left 变更前快照
     * @param right 变更后快照
     * @return 供审批查看的字段差异
     */
    @Override public ResourceDiff diff(ResourceSnapshot left,ResourceSnapshot right) { return JsonResourceDiff.compare(left,right); }
    /**
     * 生效事务内复核资源身份、不可变清单及代码管理权限，按审批动作有条件地更新环境状态。
     *
     * @param context 含动作与目标资源快照的生效上下文
     * @return 已应用的资源主键、治理版本号及生效状态
     */
    @Override public AppliedResource apply(ApprovalApplyContext context) {
        if (context.resourceId() == null || !context.resourceId().equals(JSON.parseObject(context.snapshot().snapshotJson()).getLong("id")))
            throw new IllegalArgumentException("环境审批单与目标资源不一致");
        normalizeDraft(context.snapshot());
        projects.requirePermission("model:python-code",0L);
        if ("DRAFT_DELETE".equals(context.action()) || "DELETE".equals(context.action())) {
            Version version = get(context.resourceId().longValue());
            String issue = deletionIssue(version, "DRAFT_DELETE".equals(context.action()));
            if (issue != null) throw new IllegalArgumentException(issue);
            // 由审批服务在同一事务中写入 governed_resource 的 DELETED 状态，保留共享的锁文件和 Wheel。
            return new AppliedResource(version.id,context.nextVersionNo(),"DELETED",null);
        }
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
            default -> throw new IllegalArgumentException("不支持的环境版本操作");
        }
        if (jdbc.update("UPDATE rule_python_environment_version SET state=? WHERE id=? AND state=?",after,context.resourceId(),before)!=1)
            throw new IllegalStateException("环境发布状态已变化，请刷新后重试");
        return new AppliedResource(context.resourceId(),context.nextVersionNo(),"ACTIVE".equals(after)?"ACTIVE":"DISABLED",null);
    }
}
