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

/** 展示当前发布版本及历史版本的环境引用。批量迁移只为选中的当前版本另建审批草稿，预热与落库之间会再次核对来源。 */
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

    /**
     * 建立可重复读的引用查询事务和读已提交的草稿写入事务，避免预热期间持续持有行锁。
     *
     * @param jdbc 查询和写入业务库的JDBC模板
     * @param transactions 管理读写事务的事务管理器
     */
    public PythonEnvironmentMigrations(JdbcTemplate jdbc, PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        read = new TransactionTemplate(transactions);
        read.setReadOnly(true);
        read.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        write = new TransactionTemplate(transactions);
        write.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    /**
     * 记录一个模型版本对源环境的引用，供列表展示和判断是否允许迁移。
     *
     * @param modelId 模型主键
     * @param modelCode 冻结的模型编码
     * @param modelName 冻结的模型名称
     * @param projectId 所属项目主键，全局资源为空
     * @param scope 全局或项目范围
     * @param version 模型内部版本号
     * @param businessVersion 控制台展示的业务版本号
     * @param executionDigest 模型冻结执行摘要
     * @param current 是否为当前生效的已发布版本
     */
    public record Reference(Long modelId, String modelCode, String modelName, Long projectId, String scope,
                            Integer version, Integer businessVersion, String executionDigest, boolean current) {}
    /**
     * 固定用户选择时的执行摘要，可附带版本号防止提交过期选择。
     *
     * @param modelId 模型主键
     * @param executionDigest 模型冻结执行摘要
     * @param version 模型内部版本号
     */
    public record Choice(Long modelId, String executionDigest, Integer version) {}
    /**
     * 描述一次批量迁移，源环境由请求路径指定。
     *
     * @param targetEnvironmentVersionId 目标环境版本标识，必须与来源不同
     * @param models 互不重复的当前模型集合，最多50个
     */
    public record Migration(String targetEnvironmentVersionId, List<Choice> models) {}
    /**
     * 记录单个模型的迁移结果，调用方可据此继续处理其他模型。
     *
     * @param modelId 模型主键
     * @param executionDigest 模型冻结执行摘要
     * @param status 创建成功或被拒绝等处理状态
     * @param draftId 创建成功时的草稿主键
     * @param message 面向申请人的结果说明
     */
    public record Outcome(Long modelId,String executionDigest,String status,Long draftId,String message) {}
    /**
     * 汇总一次批量申请的逐项结果。
     *
     * @param items 与请求选择顺序一致的迁移结果
     */
    public record Result(List<Outcome> items) {}
    /**
     * 保存预热开始前的版本依据，写入草稿时用来检测并发修改。
     *
     * @param head 生效治理版本主键
     * @param digest 完整生效快照的SHA-256摘要
     * @param fileVersion 保存模型文件内容的版本主键
     * @param model 待切换环境并预热的模型副本
     */
    private record Source(long head, String digest, long fileVersion, RuleModel model) {}

    /**
     * 在同一只读事务内统计并分页查询引用，历史版本还须通过记录归属和冻结项目范围检查。
     *
     * @param source 原环境版本标识
     * @param projectId 可选的所属项目筛选条件
     * @param pageNum 从1开始的页码
     * @param pageSize 每页记录数，最大100条
     * @return 按当前版本优先排列的引用页
     */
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

    /**
     * 校验整批选择的数量、身份和唯一性，再按选择顺序独立迁移各模型。
     *
     * @param source 原环境版本标识
     * @param request 目标环境和模型选择列表
     * @return 逐项迁移结果，单个模型失败不回滚其他已创建草稿
     */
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

    /**
     * 先取得来源快照，在事务外预热目标环境，再独立提交本模型的审批草稿。
     *
     * @param source 原环境版本标识
     * @param target 拟迁入的环境版本标识
     * @param item 待迁移模型的选择记录
     * @param actor 当前操作人
     * @return 草稿创建结果或权限、并发冲突与预热失败信息
     */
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

    /**
     * 预热前检查当前发布版本、执行摘要和目标环境，已有活动草稿时拒绝迁移。
     *
     * @param source 原环境版本标识
     * @param target 拟迁入的环境版本标识
     * @param item 待迁移模型的选择记录
     * @return 供写入阶段比对的来源快照及版本主键
     */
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

    /**
     * 持有治理行锁时复核原始版本、快照、权限与活动申请，复用原文件内容创建更新草稿。
     *
     * @param source 原环境版本标识
     * @param target 拟迁入的环境版本标识
     * @param item 待迁移模型的选择记录
     * @param captured 预热前采集的版本依据及已预热模型
     * @param actor 当前操作人
     * @return 新建的审批草稿主键
     */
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

    /**
     * 读取来源及保存草稿时均检查目标模型的编辑与替换权限。
     *
     * @param modelId 模型主键
     */
    private void authorize(long modelId) {
        resources.require("MODEL",modelId,"edit");
        resources.require("MODEL",modelId,"replace");
    }
    /**
     * 读取当前生效的治理版本，没有唯一生效记录时报告迁移冲突。
     *
     * @param id 治理资源关联的模型主键
     * @param lock 保存前设为真以锁定治理行
     * @return 生效治理版本主键
     */
    private long head(long id,boolean lock) {
        var rows = jdbc.queryForList("SELECT effective_version_id FROM governed_resource WHERE resource_type='MODEL' "
                + "AND resource_id=? AND effective_status='ACTIVE' AND effective_version_id IS NOT NULL" + (lock ? " FOR UPDATE" : ""), Long.class,id);
        if (rows.size()!=1) throw conflict("模型没有当前生效的治理版本");
        return rows.get(0);
    }
    /**
     * 防止环境迁移合并或覆盖该模型已有的编辑中、待审批草稿。
     *
     * @param id 治理资源关联的模型主键
     */
    private void requireNoDraft(long id) {
        if (!jdbc.queryForList("SELECT id FROM governance_approval_request WHERE resource_type='MODEL' AND resource_id=? "
                + "AND status IN ('EDITING','PENDING') LIMIT 1",Long.class,id).isEmpty()) throw conflict("模型已有编辑或待审批申请");
    }
    /**
     * 为来源过期或已有草稿等情况构造统一的治理异常。
     *
     * @param message 可向申请人展示的冲突原因
     * @return 带模型环境迁移冲突码的异常
     */
    private static GovernanceApprovalService.GovernanceStateException conflict(String message) {
        return new GovernanceApprovalService.GovernanceStateException("PYTHON_MIGRATION_CONFLICT",message);
    }
}
