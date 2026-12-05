package com.hengshucredit.rule.server.service.python;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.hengshucredit.rule.model.dto.GovernanceDraftRequest;
import com.hengshucredit.rule.model.entity.RuleModel;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.artifact.Sha256Digests;
import com.hengshucredit.rule.server.governance.GovernanceApprovalService;
import com.hengshucredit.rule.server.governance.GovernedResourceAdapterRegistry;
import com.hengshucredit.rule.server.governance.ResourceSnapshot;
import com.hengshucredit.rule.server.model.ModelFileFormat;
import com.hengshucredit.rule.server.security.ConsoleAccessDeniedException;
import com.hengshucredit.rule.server.security.ConsoleDataPermissionHandler;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import com.hengshucredit.rule.server.security.ConsoleResourceAccess;
import com.hengshucredit.rule.server.service.ConsoleOperatorResolver;
import com.hengshucredit.rule.server.service.RuleModelService;
import jakarta.annotation.Resource;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

/** 当前版本与历史引用一起展示；批量迁移只能为被选中的当前版本新建普通审批草稿。 */
@Service
public class PythonEnvironmentMigrations {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate read, write;
    @Resource private PythonEnvironmentRegistry environments;
    @Resource private GovernedResourceAdapterRegistry adapters;
    @Resource private ConsoleDataPermissionHandler permissions;
    @Resource private ConsoleResourceAccess resources;
    @Resource private ConsoleProjectAccess projects;
    @Resource private RuleModelService models;
    @Resource private ConsoleOperatorResolver operators;
    @Resource private GovernanceApprovalService approvals;

    public PythonEnvironmentMigrations(JdbcTemplate jdbc, PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        read = new TransactionTemplate(transactions);
        read.setReadOnly(true);
        read.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        write = new TransactionTemplate(transactions);
        write.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    public record Reference(Long modelId, String modelCode, String modelName, Long projectId, String scope,
                            Integer version, Integer businessVersion, String executionDigest, boolean current) {}
    public record Choice(Long modelId, String executionDigest, Integer version) {}
    public record Migration(String targetEnvironmentVersionId, List<Choice> models) {}
    public record Outcome(Long modelId,String executionDigest,String status,Long draftId,String message) {}
    public record Result(List<Outcome> items) {}
    private record Source(long head, String digest, long fileVersion, RuleModel model) {}

    public IPage<Reference> references(String source, Long projectId, int pageNum, int pageSize) {
        if (pageNum < 1 || pageSize < 1 || pageSize > 100) throw new IllegalArgumentException("关联模型分页参数无效");
        environments.requireVisible(source);
        if (projectId != null) {
            if (projectId <= 0) throw new IllegalArgumentException("无效的所属项目");
            projects.requireScope("PROJECT",projectId);
            projects.requirePermission("model:view",projectId);
        }
        String current = "(m.status=1 AND m.model_format='PYTHON_PACKAGE' AND m.published_version=v.version)";
        // 当前行按资源查看权限；历史另外经过历史记录归属和当时冻结的项目范围。查询只返回摘要和标签。
        String query = """
                FROM (SELECT v.model_id, v.version, COALESCE(v.business_version,v.version) AS business_version,
                        JSON_UNQUOTE(JSON_EXTRACT(v.model_config,'$.executionDigest')) AS execution_digest,
                        JSON_UNQUOTE(JSON_EXTRACT(v.execution_snapshot_json,'$.model.modelCode')) AS model_code,
                        JSON_UNQUOTE(JSON_EXTRACT(v.execution_snapshot_json,'$.model.modelName')) AS model_name,
                        JSON_UNQUOTE(JSON_EXTRACT(v.execution_snapshot_json,'$.model.scope')) AS scope,
                        CAST(NULLIF(JSON_UNQUOTE(JSON_EXTRACT(v.execution_snapshot_json,'$.model.projectId')),'null') AS SIGNED) AS project_id,
                """ + current + """
                         AS is_current
                    FROM rule_model_version v JOIN rule_model m ON m.id=v.model_id
                    WHERE v.python_environment_version_key=? AND v.status=1 AND m.status<>-1
                    AND JSON_UNQUOTE(JSON_EXTRACT(v.execution_snapshot_json,'$.model.publishedVersion'))=CAST(v.version AS CHAR)
                    AND (
                """ + permissions.predicate("rule_model","m") + ") AND (" + current + " OR ("
                + permissions.predicate("rule_model_version","v") + "))) r WHERE ("
                + permissions.predicate("rule_model","r") + ")" + (projectId == null ? "" : " AND r.project_id=?");
        List<Object> args = new ArrayList<>();
        args.add(source);
        if (projectId != null) args.add(projectId);
        return read.execute(tx -> {
            Long count = jdbc.queryForObject("SELECT COUNT(*) " + query, Long.class, args.toArray());
            var page = new Page<Reference>(pageNum,pageSize,count == null ? 0 : count);
            if (page.offset() >= page.getTotal()) return page;
            args.add(pageSize); args.add(page.offset());
            var rows = jdbc.query("SELECT r.* " + query + " ORDER BY r.is_current DESC,r.model_id,r.version DESC LIMIT ? OFFSET ?",
                    (rs,n) -> new Reference(rs.getLong("model_id"),rs.getString("model_code"),rs.getString("model_name"),
                            rs.getObject("project_id",Long.class),rs.getString("scope"),rs.getInt("version"),
                            rs.getInt("business_version"),rs.getString("execution_digest"),rs.getBoolean("is_current")),args.toArray());
            return page.setRecords(rows);
        });
    }

    public Result migrate(String source, Migration request) {
        models.requirePythonManagement();
        environments.requireVisible(source);
        if (request == null || request.targetEnvironmentVersionId() == null || !request.targetEnvironmentVersionId().matches("[0-9a-f]{64}")
                || source.equals(request.targetEnvironmentVersionId()) || request.models() == null || request.models().isEmpty()
                || request.models().size() > 50) throw new IllegalArgumentException("请选择不同的目标环境和 1 至 50 个当前模型");
        var ids = new HashSet<Long>();
        for (Choice item : request.models()) {
            if (item == null || item.modelId() == null || item.modelId() <= 0 || !ids.add(item.modelId())
                    || item.executionDigest() == null || !item.executionDigest().matches("[0-9a-f]{64}")
                    || item.version() != null && item.version() <= 0) throw new IllegalArgumentException("无效或重复的模型迁移选择");
        }
        String actor = operators.resolve();
        List<Outcome> outcomes = new ArrayList<>();
        for (Choice item : request.models()) outcomes.add(migrateOne(source, request.targetEnvironmentVersionId(),item,actor));
        return new Result(List.copyOf(outcomes));
    }

    private Outcome migrateOne(String source, String target, Choice item, String actor) {
        String failure = "无法读取所选模型或目标环境";
        try {
            Source captured = read.execute(tx -> capture(source,target,item));
            failure = "目标环境的模型预热、用例或字段契约检查未通过";
            models.preparePythonEnvironmentChange(captured.model,target);
            failure = "保存迁移草稿失败，原模型仍使用原环境";
            Long id = write.execute(tx -> save(source,target,item,captured,actor));
            return new Outcome(item.modelId(),item.executionDigest(),"CREATED",id,"已创建待审草稿");
        } catch (ConsoleAccessDeniedException denied) {
            return new Outcome(item.modelId(),item.executionDigest(),"DENIED",null,"未获该模型或环境的操作权限");
        } catch (GovernanceApprovalService.GovernanceStateException conflict) {
            return new Outcome(item.modelId(),item.executionDigest(),"CONFLICT",null,conflict.getMessage());
        } catch (TransientDataAccessException changed) {
            return new Outcome(item.modelId(),item.executionDigest(),"CONFLICT",null,"模型正在被其他操作更新，请刷新重试");
        } catch (RuntimeException error) {
            return new Outcome(item.modelId(),item.executionDigest(),"FAILED",null,failure);
        }
    }

    private Source capture(String source,String target,Choice item) {
        authorize(item.modelId());
        long head = head(item.modelId(),false);
        requireNoDraft(item.modelId());
        ResourceSnapshot base = adapters.require("MODEL").loadEffective(item.modelId());
        var value = JSON.parseObject(base.snapshotJson());
        RuleModel model = value.toJavaObject(RuleModel.class);
        var config = model.getModelConfig() == null ? new JSONObject() : JSON.parseObject(model.getModelConfig());
        Long fileVersion = value.getLong("_modelContentVersionId");
        if (!"ACTIVE".equals(base.effectiveStatus()) || fileVersion == null || !item.modelId().equals(model.getId())
                || !ModelFileFormat.PYTHON.equals(model.getModelFormat()) || !Integer.valueOf(1).equals(model.getStatus())
                || model.getPublishedVersion() == null || !model.getPublishedVersion().equals(model.getCurrentVersion())
                || item.version() != null && !item.version().equals(model.getPublishedVersion())
                || !source.equals(config.getString("environmentVersionId")) || !item.executionDigest().equals(config.getString("executionDigest")))
            throw conflict("所选来源已不是模型的当前发布版本");
        environments.requireActive(model.getProjectId(),target);
        return new Source(head,Sha256Digests.text(base.snapshotJson()),fileVersion,model);
    }

    private Long save(String source,String target,Choice item,Source captured,String actor) {
        authorize(item.modelId());
        // 所有治理写入均锁同一 governed_resource 行。先等待行锁，再复核所有项目可见性、
        // 生产版本头、完整快照和活动申请，确保当前账户的已有草稿也不能被 createDraft 合并。
        if (head(item.modelId(),true) != captured.head) throw conflict("预热期间模型生效版本已变化");
        requireNoDraft(item.modelId());
        var latest = adapters.require("MODEL").loadEffective(item.modelId());
        if (!captured.digest.equals(Sha256Digests.text(latest.snapshotJson()))) throw conflict("预热期间模型设置或字段绑定已变化");
        environments.requireVisible(source);
        environments.requireActiveForDraft(captured.model.getProjectId(),target);
        var snapshot = CanonicalJson.readMap(CanonicalJson.write(captured.model));
        snapshot.remove("modelContent");
        snapshot.put("_modelContentVersionId",captured.fileVersion);
        var draft = new GovernanceDraftRequest();
        draft.setResourceType("MODEL"); draft.setResourceId(item.modelId()); draft.setProjectId(captured.model.getProjectId());
        draft.setAction("UPDATE"); draft.setSnapshotJson(CanonicalJson.write(snapshot));
        draft.setChangeSummary("迁移 Python 模型环境");
        return approvals.createDraft(draft,actor).getId();
    }

    private void authorize(long modelId) {
        resources.require("MODEL",modelId,"edit");
        resources.require("MODEL",modelId,"replace");
    }
    private long head(long id,boolean lock) {
        var rows = jdbc.queryForList("SELECT effective_version_id FROM governed_resource WHERE resource_type='MODEL' "
                + "AND resource_id=? AND effective_status='ACTIVE' AND effective_version_id IS NOT NULL" + (lock ? " FOR UPDATE" : ""), Long.class,id);
        if (rows.size()!=1) throw conflict("模型没有当前生效的治理版本");
        return rows.get(0);
    }
    private void requireNoDraft(long id) {
        if (!jdbc.queryForList("SELECT id FROM governance_approval_request WHERE resource_type='MODEL' AND resource_id=? "
                + "AND status IN ('EDITING','PENDING') LIMIT 1",Long.class,id).isEmpty()) throw conflict("模型已有编辑或待审批申请");
    }
    private static GovernanceApprovalService.GovernanceStateException conflict(String message) {
        return new GovernanceApprovalService.GovernanceStateException("PYTHON_MIGRATION_CONFLICT",message);
    }
}
