package com.hengshucredit.rule.server.transfer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hengshucredit.rule.model.dto.GovernanceDraftRequest;
import com.hengshucredit.rule.model.dto.GovernanceSubmitRequest;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.artifact.Sha256Digests;
import com.hengshucredit.rule.server.service.python.PythonUploadStore;
import com.hengshucredit.rule.server.governance.*;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import com.hengshucredit.rule.server.service.OfflineTransferLogService;

import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.*;
import java.nio.file.*;
import java.security.*;
import java.util.*;

/**
 * 负责迁移方案从预检、封存到审批后执行和恢复。写入前复核目标版本与申请人权限，后续发布按确认步骤独立提交。
 */
@Service
public class TransferImportPlanService {
    public static final String TYPE = "TRANSFER_PLAN";

    /** 在既有整包审批之外，显式登记人工验证并按核准的范围切换或回滚。 */
    @Transactional(rollbackFor = Exception.class)
    public Map<String,Object> changeProduction(long id, String action, String comment, String actor) {
        var plan = store.find(id,true);
        requireReceiptAccess(plan);
        requireTargetVisibility(plan);
        if (!"APPLIED".equals(plan.status()) || !"APPROVED".equals(store.review(plan).status()))
            throw new IllegalStateException("只有已审批执行完成的方案可以切换版本");
        var result = new LinkedHashMap<>(plan.result());
        result.put("production",production.transition(result,action,comment,actor));
        store.status(id,plan.status(),result);
        return detail(id);
    }

    private final TransferImportPlanStore store;
    private final OfflineResourceTransferService transfer;
    private final OfflineResourceImportService importer;
    private final TransferProjectSetService sets;
    private final GovernanceApprovalService approvals;
    private final ConsoleProjectAccess projects;
    private final OfflineTransferLogService audit;
    private final ObjectMapper json;
    private final TransactionTemplate independent;

    @jakarta.annotation.Resource
    private com.hengshucredit.rule.server.security.ConsoleResourceAccess resourceAccess;

    @jakarta.annotation.Resource private TransferPythonModel pythonModels;
    @jakarta.annotation.Resource private TransferProduction production;
    @jakarta.annotation.Resource private TransferPlanPublication publication;
    @jakarta.annotation.Resource @Lazy private TransferTaskService tasks;

    /**
     * 装配离线审批、导入和审计能力，并准备独立事务以便分步恢复。
     *
     * @param store 迁移方案存储服务
     * @param transfer 离线资源预检与导出服务
     * @param importer 单包导入服务
     * @param sets 项目合集处理服务
     * @param approvals 统一审批服务
     * @param projects 项目权限与调用身份服务
     * @param audit 离线迁移审计服务
     * @param json 读取封存选项的对象映射器
     * @param transactions 独立阶段所用事务管理器
     */
    public TransferImportPlanService(
            TransferImportPlanStore store,
            OfflineResourceTransferService transfer,
            OfflineResourceImportService importer,
            TransferProjectSetService sets,
            @Lazy GovernanceApprovalService approvals,
            ConsoleProjectAccess projects,
            OfflineTransferLogService audit,
            ObjectMapper json,
            PlatformTransactionManager transactions) {
        this.store = store;
        this.transfer = transfer;
        this.importer = importer;
        this.sets = sets;
        this.approvals = approvals;
        this.projects = projects;
        this.audit = audit;
        this.json = json;
        independent = new TransactionTemplate(transactions);
        independent.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /**
     * 核对原包和预检基线，按申请人、文件摘要和迁移意图幂等封存方案并提交统一审批。
     *
     * @param archive 原始迁移文件
     * @param fileName 上传时的原始文件名
     * @param set 是否为项目合集
     * @param expected 客户端确认的预检摘要，合集必须提供
     * @param options 目标范围、逐项策略和显式绑定等导入选项
     * @param actor 当前操作人标识
     * @return 新建或重复提交的方案回执
     * @throws IOException 读取或归档原始文件失败
     */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> submit(
            Path archive,
            String fileName,
            boolean set,
            String expected,
            TransferImportOptions options,
            String actor)
            throws IOException {
        var scope = projects.current();
        if (scope == null || scope.userId() == null)
            throw new IllegalArgumentException("迁移审批需要已登录的控制台账户");
        if (options == null) throw new IllegalArgumentException("缺少迁移选项");
        if (options.decisions() != null
                && (options.decisions().rows() == null || options.decisions().rows().isEmpty()))
            throw new IllegalArgumentException("没有勾选需要提交的资源");
        options.requireIsolatedImport();
        var inventory = new TransferPackageInventory();
        var reviewed = review(archive, set, options, inventory);
        // 普通包的预检摘要已经覆盖整个 ZIP。合集的确认摘要另含成员目标和选择，不能当作文件摘要。
        String fileDigest = set ? digest(archive) : reviewed.digest();
        if (set && expected == null || expected != null && !expected.equals(reviewed.digest()))
            throw new IllegalArgumentException("导入目标或制品已变化，请重新预检");
        var intent = new LinkedHashMap<String, Object>();
        intent.put("set", set);
        intent.put("options", options);
        intent.put("confirmation", reviewed.digest());
        var rows = new ArrayList<Map<String, Object>>();
        var choices = new HashMap<String, Map<String, TransferImportDecisions.Row>>();
        var switchTargets = new HashSet<String>();
        if (options.decisions() != null) {
            for (var choice : options.decisions().rows())
                choices.computeIfAbsent(choice.member(), ignored -> new HashMap<>()).put(choice.key(), choice);
        }
        for (var raw : reviewed.rows()) {
            var row = CanonicalJson.readMap(CanonicalJson.write(raw));
            if (options.decisions() != null) {
                String member = Objects.toString(row.get("member"), "");
                var choice = choices.getOrDefault(member, Map.of()).get(row.get("key"));
                if (choice != null) {
                    if (choice.targetId()!=null && !"CREATE".equals(choice.action())
                            && !Objects.equals(choice.targetId().toString(),Objects.toString(row.get("targetId"),null)))
                        throw TransferPlanIssue.resource(choice,row,"targetCode","所选生产资源已变化，请重新预检");
                    if (choice.expectedTargetSnapshot() != null
                                    && !Objects.equals(
                                            choice.expectedTargetSnapshot().toString(),
                                            Objects.toString(row.get("targetSnapshotId"), null))
                            || choice.expectedTargetDigest() != null
                                    && !Objects.equals(
                                            choice.expectedTargetDigest(), row.get("targetDigest")))
                        throw TransferPlanIssue.resource(
                                choice, row, "targetVersion", "首次对照的生产版本已变化，请重新预检");
                    row.put("latestRequested", choice.latest() && choice.targetId() != null
                            && ("PUBLISH".equals(choice.delivery()) || "REUSE".equals(choice.action()))
                            && !"PROJECT".equals(row.get("resourceType")) && !Boolean.TRUE.equals(row.get("builtIn")));
                    if (Boolean.TRUE.equals(row.get("latestRequested"))) {
                        if (row.get("productionSnapshotId")==null || !Objects.equals(choice.targetId().toString(),Objects.toString(row.get("targetId"))))
                            throw TransferPlanIssue.resource(choice,row,"targetVersion","请重新核对计划切换的生产版本");
                        if (!switchTargets.add(row.get("resourceType")+":"+choice.targetId()))
                            throw TransferPlanIssue.resource(choice,row,"latest","同一资源只能选择一个待切换版本");
                        resourceAccess.requirePermission(row.get("resourceType").toString(),choice.targetId(),"transfer:overwrite");
                    }
                    row.put("plannedAction", choice.action());
                    row.put("delivery", choice.delivery());
                    row.put("plannedVersion", choice.targetVersion());
                }
            }
            rows.add(row);
        }
        intent.put("resources", reviewed.rows());
        intent.put("receiptRows", rows);
        intent.put("targetProjects", reviewed.projects());
        if (reviewed.rows().isEmpty()) throw new IllegalArgumentException("没有勾选需要提交的资源");
        requireScopes(reviewed.projects(), "transfer:import");
        requirePlannedOverwrites(rows);
        String stamp = Sha256Digests.text(CanonicalJson.write(intent));
        String key =
                Sha256Digests.text(CanonicalJson.write(List.of(scope.userId(), fileDigest, stamp)));
        Long previous;
        while ((previous = store.previous(key)) != null) {
            var earlier = store.find(previous, true);
            if (!Set.of("REJECTED", "CANCELLED").contains(earlier.status()))
                return receipt(earlier);
            key = Sha256Digests.text(key + ":" + earlier.id());
        }
        // 上传文件名不改变执行意图；同一申请重复提交保留首次归档的原名。
        intent.put("packageName",TransferPackageInventory.fileName(fileName));
        intent.put("packageEntries",inventory.bind(set,options,rows));
        long id = store.create(key, scope.userId(), fileDigest, stamp, intent, archive);
        var plan = store.find(id, true);
        if (plan.approval() != null) return receipt(plan);
        var draft = new GovernanceDraftRequest();
        draft.setResourceType(TYPE);
        draft.setAction("CREATE");
        draft.setProjectId(
                reviewed.projects().size() == 1 && reviewed.projects().get(0) > 0
                        ? reviewed.projects().get(0)
                        : 0L);
        draft.setSnapshotJson(CanonicalJson.write(snapshot(plan)));
        draft.setEffectiveStatus("ACTIVE");
        draft.setChangeSummary("离线导入 · " + reviewed.rows().size() + " 项");
        var request = approvals.createDraft(draft, actor);
        store.attach(id, request.getId());
        var submit = new GovernanceSubmitRequest();
        submit.setComment(draft.getChangeSummary());
        approvals.submit(request.getId(), submit, actor);
        return receipt(store.find(id, false));
    }

    /**
     * 提交或恢复迁移方案前取得的预检结论。
     *
     * @param digest 绑定所选配置与目标的确认摘要
     * @param rows 按资源列出的复核信息
     * @param projects 用于授权的目标项目范围
     * @param single 普通包可复用的解码结果，合集时为空
     */
    private record Review(String digest, List<?> rows, List<Long> projects, TransferBundleCodec.Decoded single) {}

    /**
     * 按项目去向拆分普通包后分别预检，汇总各成员资源、权限问题和覆盖候选。
     *
     * @param decoded 已校验的迁移包清单及附件
     * @param options 目标范围、逐项策略和显式绑定等导入选项
     * @param progress 接收阶段进度和说明的回调
     * @return 单包或多个目标的合并预检结果
     */
    Map<String, Object> previewSingle(
            TransferBundleCodec.Decoded decoded,
            TransferImportOptions options,
            TransferProgress progress) {
        var slices = TransferPackageProjects.split(decoded, options);
        if (slices.size() == 1 && slices.get(0).code().isEmpty()) {
            var slice = slices.get(0);
            var report = transfer.preview(decoded, slice.options(), progress);
            TransferPublicationCheck.check(report.get("resources"),slice.options(),false);
            return report;
        }
        var merged = new LinkedHashMap<String, Object>();
        var rows = new ArrayList<Map<String, Object>>();
        var issues = new LinkedHashSet<String>();
        var candidates = new ArrayList<Object>();
        for (var slice : slices) {
            var part = transfer.preview(slice.decoded(), slice.options(), progress, true, false);
            TransferPublicationCheck.check(part.get("resources"),slice.options(),false);
            if (part.get("versionAssociations") instanceof List<?> refs)
                for (var ref : refs) if (ref instanceof Map<?,?> binding && Boolean.FALSE.equals(binding.get("valid")))
                    issues.add(slice.code() + " · " + binding.get("path") + " " + binding.get("message"));
            for (Object raw : (List<?>) part.get("resources")) {
                var row = CanonicalJson.readMap(CanonicalJson.write(raw));
                row.put("member", slice.code());
                rows.add(row);
            }
            for (String field : List.of("permissionIssues", "missingFunctionLibraries", "missingPythonEnvironments"))
                if (part.get(field) instanceof List<?> items)
                    items.forEach(value -> issues.add(slice.code() + " · " + value));
            if (part.get("modelScanIssue") != null)
                issues.add(slice.code() + " · " + part.get("modelScanIssue"));
            candidates.addAll((List<?>) part.getOrDefault("overwriteCandidates", List.of()));
        }
        merged.put("resources", rows);
        merged.put("permissionIssues", List.copyOf(issues));
        merged.put("overwriteCandidates", candidates);
        merged.put("associations", List.of());
        merged.put("versionAssociations", List.of());
        merged.put("conflicts", List.of());
        merged.put("packageDigest", decoded.packageDigest());
        return merged;
    }

    /**
     * 提取源、目标版本、摘要和覆盖令牌等用于防止预检后变化的字段。
     *
     * @param rows 预检得到的资源明细
     * @return 按原顺序保留的目标基线
     */
    private static List<Map<String, Object>> baseline(List<?> rows) {
        var result = new ArrayList<Map<String, Object>>();
        for (var raw : rows) {
            var row = CanonicalJson.readMap(CanonicalJson.write(raw));
            var keys = new LinkedHashMap<String, Object>();
            for (String key :
                    List.of(
                            "member",
                            "key",
                            "resourceType",
                            "resourceCode",
                            "targetId",
                            "targetVersion",
                            "targetSnapshotId",
                            "targetDigest",
                            "pythonEnvironmentVersionId",
                            "productionSnapshotId",
                            "productionVersion",
                            "matchedSnapshotId",
                            "matchedDraftId",
                            "overwriteToken"))
                if (row.get(key) != null) keys.put(key, row.get(key));
            result.add(keys);
        }
        return result;
    }

    /**
     * 重新检查单包或项目合集的绑定、环境和权限要求，记录所有目标范围。
     *
     * @param file 待处理的迁移包文件
     * @param set 是否使用合集校验流程
     * @param options 目标范围、逐项策略和显式绑定等导入选项
     * @param inventory 可选的原包清单收集器
     * @return 确认摘要、资源明细、目标项目及可选的单包解码结果
     * @throws IOException 读取迁移文件失败
     */
    private Review review(Path file, boolean set, TransferImportOptions options, TransferPackageInventory inventory)
            throws IOException {
        return review(file, set, options, inventory, null);
    }

    private Review review(Path file, boolean set, TransferImportOptions options, TransferPackageInventory inventory,
                          TransferBundleCodec.Decoded verified) throws IOException {
        var targetProjects = new LinkedHashSet<Long>();
        if (options.targetProjectId() != null) targetProjects.add(options.targetProjectId());
        if (options.projectBindings() != null)
            targetProjects.addAll(options.projectBindings().values());
        targetProjects.addAll(options.setTargets().values());
        if (options.decisions() != null)
            for (var dest : options.decisions().projects().values()) {
                if ("EXISTING".equals(dest.mode())) targetProjects.add(dest.projectId());
                if ("NEW".equals(dest.mode())) targetProjects.add(-1L);
            }
        if (options.decisions() != null && options.decisions().global() != null) {
            var global = options.decisions().global();
            if ("EXISTING".equals(global.mode())) targetProjects.add(global.projectId());
            if ("NEW".equals(global.mode())) targetProjects.add(-1L);
        }
        if (set) {
            var result =
                    sets.process(
                            Files.newInputStream(file),
                            Files.size(file),
                            null,
                            null,
                            options.updateFunctions(),
                            options.setTargets(),
                            options.setOverwriteSelections(),
                            options.skipTestCases(),
                            TransferProgress.NONE,
                            options.decisions(), inventory);
            if (!result.ready())
                throw new IllegalArgumentException(
                        result.projects().stream()
                                .flatMap(p -> p.issues().stream())
                                .findFirst()
                                .orElse("请先处理项目合集的预检问题"));
            var rows = new ArrayList<Map<String, Object>>();
            for (var member : result.projects()) {
                if (!options.setTargets().containsKey(member.code())) targetProjects.add(-1L);
                if (options.decisions()==null) TransferPublicationCheck.check(member.reviewRows(),options,true);
                for (var item : member.reviewRows()) rows.add(item);
            }
            return new Review(result.digest(), rows, List.copyOf(targetProjects), null);
        }
        options.requireSinglePackageOptions();
        if (Boolean.TRUE.equals(options.createProject())) targetProjects.add(-1L);
        var decoded = verified != null ? verified
                : TransferArchivedRuleVersions.expand(new TransferBundleCodec().decodeDeferred(file));
        if (inventory != null) inventory.capture("",decoded.bundle());
        var report = previewSingle(decoded, options, TransferProgress.NONE);
        for (String field : List.of("permissionIssues", "missingFunctionLibraries", "missingPythonEnvironments"))
            if (report.get(field) instanceof List<?> issues && !issues.isEmpty())
                throw new IllegalArgumentException(String.valueOf(issues.get(0)));
        if (report.get("modelScanIssue") instanceof String error)
            throw new IllegalArgumentException(error);
        if (report.get("versionAssociations") instanceof List<?> associations)
            for (Object raw : associations) {
                if (raw instanceof Map<?, ?> row && Boolean.FALSE.equals(row.get("valid")))
                    throw new IllegalArgumentException(
                            row.get("sourceResourceKey")
                                    + " "
                                    + row.get("path")
                                    + "："
                                    + row.get("message"));
            }
        var rows = report.get("resources") instanceof List<?> list ? list : List.of();
        if (options.decisions()==null) TransferPublicationCheck.check(rows,options,true);
        if (targetProjects.isEmpty()) targetProjects.add(0L);
        return new Review(decoded.packageDigest(), rows, List.copyOf(targetProjects), decoded);
    }

    /**
     * 提取审批所需的文件摘要、意图摘要、范围和资源数量。
     *
     * @param plan 已保存的迁移审批方案
     * @return 用于核验封存方案的公开摘要字段
     */
    public Map<String, Object> snapshot(TransferImportPlanStore.Plan plan) {
        var snapshot = new LinkedHashMap<String, Object>();
        snapshot.put("id", plan.id());
        snapshot.put("planCode", "IMPORT-" + plan.id());
        snapshot.put("planName", "离线导入方案");
        snapshot.put("packageDigest", plan.fileDigest());
        snapshot.put("reviewDigest", plan.reviewDigest());
        var scopes = projectIds(plan);
        snapshot.put("projectId", scopes.size() == 1 && scopes.get(0) > 0 ? scopes.get(0) : 0L);
        snapshot.put("scope", scopes.size() == 1 && scopes.get(0) > 0 ? "PROJECT" : "GLOBAL");
        snapshot.put("receiptVersion",2);
        snapshot.put("resourceCount",((List<?>)plan.intent().get("resources")).size());
        snapshot.put("targetProjects", plan.intent().get("targetProjects"));
        return snapshot;
    }

    /**
     * 对比封存的方案与申请快照，兼容历史完整明细格式，并核对所有目标的导入权限。
     *
     * @param snapshot 本次操作的资源快照
     * @return 当前已核验的持久化方案
     */
    TransferImportPlanStore.Plan verify(ResourceSnapshot snapshot) {
        var content = CanonicalJson.readMap(snapshot.snapshotJson());
        var plan = store.find(TransferVersionReferences.positive(content.get("id")), false);
        boolean matches;
        if (content.containsKey("receiptVersion")) {
            matches = CanonicalJson.write(content).equals(CanonicalJson.write(snapshot(plan)));
        } else {
            // 旧审批的冻结快照包含逐项方案；继续核对已提交的完整内容。
            Object rows = plan.intent().getOrDefault("receiptRows",plan.intent().get("resources"));
            matches = plan.reviewDigest().equals(content.get("reviewDigest"))
                    && plan.fileDigest().equals(content.get("packageDigest"))
                    && CanonicalJson.write(rows).equals(CanonicalJson.write(content.get("resources")));
        }
        if (!matches) throw new IllegalArgumentException("迁移审批方案已变化，请重新提交");
        requireScopes(projectIds(plan), "transfer:import");
        return plan;
    }

    /**
     * 以原申请人身份复核导入、覆盖和发布权限，方案就绪后在审批事务提交时调度执行。
     *
     * @param plan 已保存的迁移审批方案
     * @param requestId 审批申请主键
     * @param actor 当前操作人标识
     */
    void approved(TransferImportPlanStore.Plan plan, long requestId, String actor) {
        if (!Objects.equals(plan.approval(), requestId) || !"PENDING".equals(plan.status()))
            throw new IllegalStateException("迁移审批状态已变化");
        projects.withImportApplicant(plan.actor(), () -> {
            requireScopes(projectIds(plan), "transfer:import");
            var rows = approvalRows(plan);
            requirePlannedOverwrites(rows);
            requirePublicationApprovals(rows);
            return null;
        });
        store.status(plan.id(), "READY", Map.of());
        enqueueAfterCommit(plan.id(), actor, "READY", Map.of());
    }

    /** 受理与实际执行分离。排队失败时保留断点，并使这次失败可被明确领取。 */
    private void enqueueAfterCommit(long id, String actor, String state, Map<String,Object> checkpoint) {
        TransactionSynchronizationManager.registerSynchronization(
                new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        if (tasks.scheduleApproved(() -> run(id, actor))) return;
                        independent.executeWithoutResult(tx -> {
                            var current = store.find(id, true);
                            if (!state.equals(current.status()) || !checkpoint.equals(current.result())) return;
                            var result = new LinkedHashMap<>(current.result());
                            result.put("failureStamp", UUID.randomUUID().toString());
                            result.put("issues", List.of(Map.of("scope","PACKAGE","code","QUEUE_FULL",
                                    "message","执行队列已满，未启动本次任务。请在队列空闲后继续原计划")));
                            store.status(id, "FAILED", result);
                        });
                    }
                });
    }

    /**
     * 校验申请已提交且可以查看后重新执行，保留已完成的步骤。
     *
     * @param id 迁移方案主键
     * @param actor 当前操作人标识
     * @return 重试后的授权方案详情
     */
    public Map<String, Object> retry(long id, String actor) {
        var plan = store.find(id, false);
        if (plan.approval() == null) throw new IllegalStateException("迁移方案尚未提交");
        approvals.detail(plan.approval());
        run(id, actor);
        return detail(id);
    }

    /** 助手只能领取一次已核对的失败，不能把运行中、已完成或另一轮失败当成可重放请求。 */
    public Map<String,Object> resumeFailure(long id, String expected, String actor, String reason) {
        if (reason == null || reason.isBlank() || reason.length() > 500)
            throw new IllegalArgumentException("请简述恢复前确认的修复依据");
        var plan = store.find(id,false);
        if (plan.approval()==null) throw new IllegalStateException("迁移尚未审批");
        approvals.detail(plan.approval());
        return independent.execute(tx -> {
            var current=store.find(id,true);
            requireReceiptAccess(current);
            requireTargetVisibility(current);
            if (!Objects.equals(plan.approval(),current.approval()) || !"APPROVED".equals(store.review(current).status())
                    || !"FAILED".equals(current.status())
                    || !failureStamp(current).equals(expected))
                throw new IllegalArgumentException("失败记录已变化或已领取，先查原方案最新进度");
            var entries = current.intent().get("packageEntries") instanceof List<?> saved ? saved : restoreInventory(current);
            if (TransferPackageInventory.visible(entries,projects.current()).stream().anyMatch(
                    row -> Boolean.TRUE.equals(row.get("selected")) && Boolean.TRUE.equals(row.get("restricted"))))
                throw new com.hengshucredit.rule.server.security.ConsoleAccessDeniedException("无法核对已选迁移资源");
            projects.withImportApplicant(current.actor(), () -> {
                requireScopes(projectIds(current),"transfer:import");
                return null;
            });
            var result = new LinkedHashMap<>(current.result());
            result.remove("issues");
            result.remove("failureStamp");
            result.put("lastRecovery",Map.of("failureStamp",expected,"reason",reason.strip(),
                    "userId",projects.current().userId().toString()));
            String state = result.containsKey("completedSteps") ? "STAGED" : "READY";
            store.status(id,state,result);
            enqueueAfterCommit(id,actor,state,result);
            return receipt(store.find(id,false));
        });
    }

    private static String failureStamp(TransferImportPlanStore.Plan plan) {
        if (plan.result().get("failureStamp") instanceof String stamp) return stamp;
        return Sha256Digests.text(plan.reviewDigest()+":"+plan.id()+":"+CanonicalJson.write(plan.result()));
    }

    private record ApprovedArchive(Path archive, TransferBundleCodec.Decoded single,
                                   Map<String,PythonUploadStore.Verified> scans) implements AutoCloseable {
        @Override public void close() {
            if (archive == null) return;
            try { Files.deleteIfExists(archive); }
            catch (IOException failure) { archive.toFile().deleteOnExit(); }
        }
    }

    /** 重组、摘要核对和扫描不占用业务事务或行锁。写入前仍须在锁内按原审批基准复核。 */
    private ApprovedArchive prepareArchive(TransferImportPlanStore.Plan plan) {
        requireScopes(projectIds(plan), "transfer:import");
        if ("APPLIED".equals(plan.status()) || plan.result().containsKey("completedSteps"))
            return new ApprovedArchive(null, null, Map.of());
        Path archive = null;
        boolean ready = false;
        try {
            archive = Files.createTempFile("approved-import-", ".zip");
            store.progress(plan.id(), 1, "分块读取已审批制品");
            store.writeFile(plan, archive);
            var scans = new LinkedHashMap<String,PythonUploadStore.Verified>();
            TransferBundleCodec.Decoded single = null;
            if (Boolean.TRUE.equals(plan.intent().get("set"))) {
                if (!plan.fileDigest().equals(digest(archive))) throw new IllegalArgumentException("迁移制品摘要不符");
                TransferProjectSetService.visitMembers(archive, (code, decoded) -> scanSelected(plan, code, decoded, scans));
            } else {
                single = TransferArchivedRuleVersions.expand(new TransferBundleCodec().decodeDeferred(archive));
                if (!plan.fileDigest().equals(single.packageDigest())) throw new IllegalArgumentException("迁移制品摘要不符");
                scanSelected(plan, null, single, scans);
                single = single.withScans(scans);
            }
            ready = true;
            return new ApprovedArchive(archive, single, Map.copyOf(scans));
        } catch (IOException error) {
            throw new UncheckedIOException("读取审批制品失败", error);
        } finally {
            if (!ready && archive != null) new ApprovedArchive(archive, null, Map.of()).close();
        }
    }

    private void scanSelected(TransferImportPlanStore.Plan plan, String member, TransferBundleCodec.Decoded decoded,
                              Map<String,PythonUploadStore.Verified> scans) {
        if (decoded.modelFiles().isEmpty()) return;
        var keys = new HashSet<String>();
        for (Object raw : reviewRows(plan)) {
            if (!(raw instanceof Map<?,?> row) || member != null && !member.equals(row.get("member"))
                    || "REUSE".equals(row.get("plannedAction")) || Boolean.TRUE.equals(row.get("reused"))) continue;
            keys.add(String.valueOf(row.get("key")));
        }
        for (var resource : decoded.bundle().resources()) {
            var file = decoded.modelFiles().get(resource.key());
            if (file == null || !keys.contains(resource.key()) || scans.containsKey(file.digest())
                    || !TransferPythonModel.applies(resource.configuration())) continue;
            store.progress(plan.id(), 2, "扫描 Python 模型原件 · " + resource.key());
            scans.put(file.digest(), pythonModels.scan(file));
        }
    }

    /**
     * 在独立事务中复核原包和生产基线，先暂存资源，再逐步执行交付并记录进度。失败时保存可定位的问题。
     *
     * @param id 迁移方案主键
     * @param actor 当前操作人标识
     * @return 成功或失败的方案回执，已完成步骤不会重复执行
     */
    Map<String, Object> run(long id, String actor) {
        var authorized = store.find(id, false);
        requireScopes(projectIds(authorized), "transfer:import");
        if (!Set.of("READY", "STAGED", "FAILED", "APPLIED").contains(authorized.status()))
            throw new IllegalStateException("迁移方案尚未审批通过");
        store.ensureProgress(id);
        try (var verified = projects.withImportApplicant(authorized.actor(), () -> prepareArchive(authorized))) {
            var prepared =
                    independent.execute(
                            tx -> projects.withImportApplicant(authorized.actor(), () -> {
                                var plan = store.find(id, true);
                                requireScopes(projectIds(plan), "transfer:import");
                                if (plan.result().containsKey("completedSteps"))
                                    return receipt(plan);
                                if ("APPLIED".equals(plan.status())) return receipt(plan);
                                if (!Set.of("READY", "FAILED").contains(plan.status()))
                                    throw new IllegalStateException("迁移方案状态已变化");
                                if (!plan.fileDigest().equals(authorized.fileDigest()) || !plan.reviewDigest().equals(authorized.reviewDigest())
                                        || verified.archive() == null)
                                    throw new IllegalArgumentException("审批方案已变化，请重新核对");
                                Path archive = verified.archive();
                                Long priorGlobal = null;
                                boolean createdGlobal = false;
                                try {
                                    var options =
                                            json.convertValue(
                                                    plan.intent().get("options"),
                                                    TransferImportOptions.class);
                                    boolean set = Boolean.TRUE.equals(plan.intent().get("set"));
                                    TransferProgress progress = TransferProgress.latest(
                                            (percent, message) -> store.progress(id, percent, message));
                                    progress.report(3, "重新校验已审批制品和目标版本");
                                    var current = review(archive, set, options, null, verified.single());
                                    if (!Objects.equals(
                                                    plan.intent().get("confirmation"),
                                                    current.digest())
                                            || !Objects.equals(
                                                    baseline(
                                                            (List<?>)
                                                                    plan.intent().get("resources")),
                                                    baseline(current.rows())))
                                        throw new IllegalArgumentException("生产内容或版本已变化，请重新预检并提交审批");
                                    if (options.decisions() != null
                                            && options.decisions().global() != null
                                            && "NEW".equals(options.decisions().global().mode())
                                            && current.rows().stream()
                                                    .anyMatch(
                                                            row ->
                                                                    row instanceof Map<?, ?> map
                                                                            && map.get(
                                                                                            "newGlobalProject")
                                                                                    != null)) {
                                        var choices = options.decisions();
                                        long project =
                                                importer.createGlobalDestination(
                                                        choices.global(), actor);
                                        priorGlobal =
                                                TransferImportScope.enterGlobalTarget(project);
                                        createdGlobal = true;
                                    }
                                    Map<String, Object> result;
                                    if (set) {
                                        var applied =
                                                sets.process(
                                                        Files.newInputStream(archive),
                                                        plan.size(),
                                                        current.digest(),
                                                        actor,
                                                        options.updateFunctions(),
                                                        options.setTargets(),
                                                        options.setOverwriteSelections(),
                                                        options.skipTestCases(),
                                                        progress.range(3, 70, ""),
                                                        options.decisions(), null, verified.scans());
                                        result =
                                                CanonicalJson.readMap(CanonicalJson.write(applied));
                                    } else {
                                        // 仅在本次锁定方案的事务中复用刚复核的解析结果，模型原件仍按需校验读取。
                                        var decoded = current.single();
                                        var actual = new ArrayList<Map<String, Object>>();
                                        var deliveries = new ArrayList<Map<String, Object>>();
                                        for (var slice :
                                                TransferPackageProjects.split(decoded, options)) {
                                            var applied =
                                                    importer.apply(
                                                            slice.decoded(),
                                                            slice.options(),
                                                            actor,
                                                            TransferInstallationBindings.Profile
                                                                    .EMPTY,
                                                            !slice.code().isEmpty(),
                                                            false,
                                                            progress.range(3, 70, slice.code()));
                                            for (Object raw : (List<?>) applied.get("resources")) {
                                                var row =
                                                        CanonicalJson.readMap(
                                                                CanonicalJson.write(raw));
                                                row.put("member", slice.code());
                                                actual.add(row);
                                            }
                                            if (slice.options().decisions() != null)
                                                deliveries.addAll(
                                                        sets.reviewedSteps(
                                                                applied, slice.options()));
                                            audit.recordDecodedImport(
                                                    slice.decoded(),
                                                    decoded.packageDigest(),
                                                    applied,
                                                    actor,
                                                    null);
                                        }
                                        result = new LinkedHashMap<>();
                                        result.put("resources", actual);
                                        result.put("deliveries", deliveries);
                                    }
                                    if (plan.result().containsKey("lastRecovery"))
                                        result.put("lastRecovery", plan.result().get("lastRecovery"));
                                    result.put("completedSteps", 0);
                                    store.status(id, "STAGED", result);
                                    return receipt(store.find(id, false));
                                } catch (IOException e) {
                                    throw new UncheckedIOException("读取审批制品失败", e);
                                } finally {
                                    if (createdGlobal)
                                        TransferImportScope.leaveGlobalTarget(priorGlobal);
                                }
                            }));
            if (prepared == null) throw new IllegalStateException("迁移事务未返回结果");
            for (; ; ) {
                var finished =
                        independent.execute(
                                tx -> projects.withImportApplicant(authorized.actor(), () -> {
                                    var plan = store.find(id, true);
                                    if ("APPLIED".equals(plan.status())) return true;
                                    var result = new LinkedHashMap<>(plan.result());
                                    var steps =
                                            (List<?>) result.getOrDefault("deliveries", List.of());
                                    int index = ((Number) result.get("completedSteps")).intValue();
                                    if (index >= steps.size()) {
                                        TransferProduction.prepare(reviewRows(plan), result);
                                        result.remove("issues");
                                        store.progress(id, 100, "迁移方案执行完成");
                                        store.status(id, "APPLIED", result);
                                        return true;
                                    }
                                    var step =
                                            CanonicalJson.readMap(
                                                    CanonicalJson.write(steps.get(index)));
                                    requireDelivery(plan, step);
                                    store.progress(
                                            id,
                                            70 + 29 * index / steps.size(),
                                            "执行审批后处理 · " + step.get("code"));
                                    var binding = publication.apply(step, actor);
                                    if (result.get("resources") instanceof List<?> rows)
                                        for (Object raw : rows) {
                                            if (raw instanceof Map<?, ?> row
                                                    && Objects.equals(
                                                            row.get("sourceKey"), step.get("key"))
                                                    && Objects.equals(
                                                            Objects.toString(row.get("member"), ""),
                                                            Objects.toString(
                                                                    step.get("member"), ""))) {
                                                @SuppressWarnings("unchecked")
                                                var actual = (Map<String, Object>) row;
                                                actual.putAll(binding);
                                            }
                                        }
                                    result.put("completedSteps", index + 1);
                                    result.remove("issues");
                                    store.status(id, "STAGED", result);
                                    return false;
                                }));
                if (Boolean.TRUE.equals(finished)) return receipt(store.find(id, false));
            }
        } catch (RuntimeException e) {
            String reason = Objects.toString(e.getMessage(), "审批后导入失败");
            return independent.execute(
                    tx -> {
                        var failed = store.find(id, true);
                        if (!"APPLIED".equals(failed.status())) {
                            var result = new LinkedHashMap<>(failed.result());
                            var issue = new LinkedHashMap<String, Object>();
                            int index =
                                    ((Number) result.getOrDefault("completedSteps", 0)).intValue();
                            if (result.get("deliveries") instanceof List<?> steps
                                    && index < steps.size())
                                issue.putAll(
                                        CanonicalJson.readMap(
                                                CanonicalJson.write(steps.get(index))));
                            else issue.put("scope", "PACKAGE");
                            issue.put("message", reason);
                            result.put(
                                    "issues",
                                    e instanceof TransferPlanIssue located
                                            ? List.of(located.issue())
                                            : List.of(issue));
                            result.put("failureStamp", UUID.randomUUID().toString());
                            store.status(id, "FAILED", result);
                        }
                        return receipt(store.find(id, false));
                    });
        }
    }

    /**
     * 核对方案与审批申请确实关联后再检查回执查看权限。
     *
     * @param approval 正在查看的审批申请主键
     * @param snapshotJson 资源配置的快照文本
     */
    public void requireReviewVisibility(long approval, String snapshotJson) {
        var snapshot = CanonicalJson.readMap(snapshotJson);
        var plan = store.find(TransferVersionReferences.positive(snapshot.get("id")), false);
        if (!Objects.equals(plan.approval(), approval))
            throw new IllegalArgumentException("迁移方案与审批申请不匹配");
        requireReceiptAccess(plan);
    }

    /**
     * 校验登录身份、目标项目及迁移权限，跨账户查看额外要求跨记录和审批权限。
     *
     * @param plan 已保存的迁移审批方案
     */
    private void requireReceiptAccess(TransferImportPlanStore.Plan plan) {
        var current = projects.current();
        if (current == null || current.userId()==null) throw new com.hengshucredit.rule.server.security.ConsoleAccessDeniedException("迁移审批需控制台身份");
        var targets = projectIds(plan);
        if (targets.isEmpty()) throw new com.hengshucredit.rule.server.security.ConsoleAccessDeniedException("未找到迁移方案的目标范围");
        requireScopes(targets,"transfer:view");
        if (current.userId()!=plan.actor()) {
            if (!current.globalCan("account:cross-record-view")) throw new com.hengshucredit.rule.server.security.ConsoleAccessDeniedException("未获跨账户查看权限");
            requireScopes(projectIds(plan),"approval:view");
            requireScopes(projectIds(plan),"approval:approve");
        }
    }

    /**
     * 逐项核对当前账号对已绑定目标资源的查看权限。
     *
     * @param plan 已保存的迁移审批方案
     */
    private void requireTargetVisibility(TransferImportPlanStore.Plan plan) {
        for (Object raw : (List<?>) plan.intent().get("resources")) {
            if (raw instanceof Map<?, ?> row
                    && row.get("targetId") != null
                    && !"0".equals(String.valueOf(row.get("targetId"))))
                resourceAccess.require(
                        String.valueOf(row.get("resourceType")),
                        TransferVersionReferences.positive(row.get("targetId")),
                        "view");
        }
    }

    @jakarta.annotation.Resource
    private com.hengshucredit.rule.server.security.ConsoleDataPermissionHandler planPermissions;

    /**
     * 仅列出当前申请人在允许项目范围内的已提交导入包。
     *
     * @param page 页码，从一开始
     * @param size 每页申请条数
     * @return 本人迁移申请的分页摘要
     */
    @Transactional(readOnly = true)
    public com.baomidou.mybatisplus.extension.plugins.pagination.Page<Map<String,Object>> applicantHistory(int page, int size) {
        var scope = projects.current();
        if (scope == null || scope.userId() == null || !scope.can("transfer:view"))
            throw new com.hengshucredit.rule.server.security.ConsoleAccessDeniedException("查看本人导入包需要迁移访问权限");
        return store.applicantHistory(scope.userId(), planPermissions.applicantPlanTargets(scope), page, size);
    }

    /**
     * 重新授权后展示原包清单、执行进度与审批意见。任一已选目标受限时隐藏资源对照和执行详情。
     *
     * @param id 迁移方案主键
     * @return 当前账户有权查看的迁移回执详情
     */
    public Map<String, Object> detail(long id) {
        var plan = store.find(id, false);
        if (plan.approval() == null) throw new IllegalStateException("迁移申请尚未创建");
        requireReceiptAccess(plan);
        var review = store.review(plan);
        var response = receipt(plan);
        var entries = plan.intent().get("packageEntries") instanceof List<?> saved ? saved : restoreInventory(plan);
        var visible = TransferPackageInventory.visible(entries,projects.current());
        response.put("resources",safeRows(plan.intent().getOrDefault("receiptRows",plan.intent().get("resources")),
                "member","key","resourceType","resourceCode","resourceName","sourceVersion","targetId","destinationProjectId","builtIn","pageSettingCount",
                "sourceSnapshotId","sourceDigest","sourceVersionMode","plannedAction","plannedVersion","latestRequested","productionVersion","targetVersion","delivery","selectedAction","destinationCode","destinationName","requiresOverwrite","draftOnlyTarget","reusedDraft","credentialMissing","pythonEnvironmentVersionId").stream()
                .filter(row -> !"SKIP".equals(row.get("selectedAction"))).toList());
        var execution = new LinkedHashMap<String,Object>();
        execution.put("resources",safeRows(plan.result().get("resources"),"member","sourceKey","targetId","businessVersion","targetVersionId","appliedSnapshotId","status"));
        execution.put("issues",safeRows(plan.result().get("issues"),"member","key","rowId","version","code","field","message","scope"));
        response.put("execution",execution);
        response.put("progress",store.progress(plan.id()));
        response.put("packageEntries",visible);
        response.put("reviewComment",review.comment() == null ? plan.result().get("comment") : review.comment());
        response.put("approvalStatus",review.status());
        response.put("reviewDigest",plan.reviewDigest());
        if (Set.of("REJECTED","CANCELLED").contains(review.status())) response.put("planStatus",review.status());
        // 授权撤销后，既有计划对照和执行细节同样不可暴露目标资源。
        boolean restricted = visible.stream().anyMatch(row -> Boolean.TRUE.equals(row.get("selected")) && Boolean.TRUE.equals(row.get("restricted")));
        try { requireTargetVisibility(plan); }
        catch (com.hengshucredit.rule.server.security.ConsoleAccessDeniedException denied) {
            restricted=true;
            response.put("packageEntries",visible.stream().map(row -> Boolean.TRUE.equals(row.get("selected"))
                    ? Map.of("restricted",true,"selected",true) : row).toList());
        }
        if (restricted) {
            response.put("resources",List.of());
            response.put("execution",Map.of());
            response.put("progress",Map.of());
        } else {
            if (plan.result().get("production") instanceof Map<?,?> state) response.put("production", state);
            if (plan.intent().get("confirmation") instanceof String digest) response.put("confirmationDigest",digest);
            if (plan.intent().get("options") instanceof Map<?,?> options && options.get("skipTestCases") instanceof Boolean skip)
                response.put("skipTestCases",skip);
            if ("FAILED".equals(plan.status()) && "APPROVED".equals(review.status()))
                response.put("failureStamp",failureStamp(plan));
        }
        return response;
    }

    /**
     * 按允许字段提取标量并丢弃嵌套内容，限制回执明细可见范围。
     *
     * @param raw 待筛选的原始明细
     * @param fields 允许返回的字段名
     * @return 可公开的逐项数据
     */
    private static List<Map<String,Object>> safeRows(Object raw, String... fields) {
        if (!(raw instanceof List<?> rows)) return List.of();
        var result = new ArrayList<Map<String,Object>>();
        for (var value : rows) if (value instanceof Map<?,?> row) {
            var safe = new LinkedHashMap<String,Object>();
            for (String field : fields) {
                var item = row.get(field);
                if (item instanceof String || item instanceof Number || item instanceof Boolean) safe.put(field,item);
            }
            result.add(safe);
        }
        return result;
    }

    /**
     * 从保存的原包恢复旧申请的文件清单，核对摘要后缓存恢复结果。
     *
     * @param plan 已保存的迁移审批方案
     * @return 包含原始条目与选择标记的清单
     */
    private List<Map<String,Object>> restoreInventory(TransferImportPlanStore.Plan plan) {
        Path file = null;
        try {
            file = Files.createTempFile("transfer-receipt-", ".zip");
            store.writeFile(plan,file);
            if (!plan.fileDigest().equals(digest(file))) throw new IllegalStateException("历史迁移包摘要不符");
            var inventory = new TransferPackageInventory();
            boolean set = Boolean.TRUE.equals(plan.intent().get("set"));
            if (set) TransferProjectSetService.restoreInventory(file,inventory);
            else inventory.capture("",TransferArchivedRuleVersions.expand(new TransferBundleCodec().decodeDeferred(file)).bundle());
            var options = json.convertValue(plan.intent().get("options"),TransferImportOptions.class);
            var rows = (List<?>) plan.intent().getOrDefault("receiptRows",plan.intent().get("resources"));
            var entries = inventory.bind(set,options,rows);
            store.saveInventory(plan,entries);
            return entries;
        } catch (IOException failure) { throw new UncheckedIOException("无法恢复历史迁移包清单",failure); }
        finally { if (file!=null) try { Files.deleteIfExists(file); } catch (IOException ignored) { file.toFile().deleteOnExit(); } }
    }

    /**
     * 从封存方案中提取本次实际授权范围。
     *
     * @param plan 已保存的迁移审批方案
     * @return 各目标项目的身份列表，包括全局及新建占位值
     */
    private static List<Long> projectIds(TransferImportPlanStore.Plan plan) {
        return ((List<?>) plan.intent().get("targetProjects"))
                .stream().map(value -> Long.valueOf(value.toString())).toList();
    }

    /**
     * 优先取得封存的回执行，兼容只保存原始预检明细的旧方案。
     *
     * @param plan 已保存的迁移审批方案
     * @return 本次审批使用的资源明细
     */
    private static List<?> reviewRows(TransferImportPlanStore.Plan plan) {
        return (List<?>) plan.intent().getOrDefault("receiptRows", plan.intent().get("resources"));
    }

    /**
     * 历史申请缺少逐项授权凭据，按其已封存的原包和选项重新预检。
     *
     * @param plan 已保存的迁移审批方案
     * @return 有逐项授权信息且通过基线复核的审核明细
     */
    private List<?> approvalRows(TransferImportPlanStore.Plan plan) {
        var rows = reviewRows(plan);
        if (rows.stream().allMatch(item -> item instanceof Map<?,?> row
                && row.containsKey("requiresOverwrite") && row.containsKey("requiresPublicationApproval"))) return rows;
        try {
            Path archive = Files.createTempFile("review-import-", ".zip");
            try {
                store.writeFile(plan, archive);
                if (!plan.fileDigest().equals(digest(archive))) throw new IllegalArgumentException("迁移制品摘要不符");
                var options = json.convertValue(plan.intent().get("options"), TransferImportOptions.class);
                var current = review(archive, Boolean.TRUE.equals(plan.intent().get("set")), options, null);
                if (!Objects.equals(baseline(rows),baseline(current.rows())))
                    throw new IllegalArgumentException("已审批方案对应的生产内容已变化，请重新预检");
                return current.rows();
            } finally { Files.deleteIfExists(archive); }
        } catch (IOException error) { throw new UncheckedIOException("无法核对历史迁移方案",error); }
    }

    /**
     * 对所有标记需覆盖的资源按真实目标主键检查迁移覆盖权限。
     *
     * @param items 预检确认的资源明细
     */
    private void requirePlannedOverwrites(List<?> items) {
        for (var item : items) {
            if (!(item instanceof Map<?,?> row) || !Boolean.TRUE.equals(row.get("requiresOverwrite"))) continue;
            long id = TransferVersionReferences.positive(row.get("targetId"));
            resourceAccess.requirePermission(String.valueOf(row.get("resourceType")), id, "transfer:overwrite");
        }
    }

    /**
     * 对需要发布的资源核对统一审批与业务模块审批权限，区分已有及新建目标。
     *
     * @param items 含交付操作和资源归属的审核行
     */
    private void requirePublicationApprovals(List<?> items) {
        for (var item : items) {
            if (!(item instanceof Map<?,?> row) || !Boolean.TRUE.equals(row.get("requiresPublicationApproval"))) continue;
            String type = String.valueOf(row.get("resourceType"));
            if (row.get("targetId") != null && !"0".equals(row.get("targetId").toString())) {
                long target = TransferVersionReferences.positive(row.get("targetId"));
                resourceAccess.requirePermission(type, target, "approval:approve");
                resourceAccess.requirePermission(type, target, TransferResourceType.valueOf(type).permissionModule + ":approve");
                continue;
            }
            var draft = new com.alibaba.fastjson.JSONObject();
            draft.put("varSource",row.get("subtype"));
            var modules = resourceAccess.importModules(type,null,draft);
            var permissions = new ArrayList<>(List.of("approval:approve"));
            for (String module : modules) permissions.add(module + ":approve");
            var owner = row.get("destinationProjectId");
            for (String permission : permissions) {
                if (owner != null) projects.requirePermission(permission,Long.valueOf(owner.toString()));
                else projects.requireNewProjectPermission(permission);
            }
        }
    }

    /**
     * 在执行每步交付前重新核对导入、覆盖、提交及发布权限，旧方案按实际结果补判覆盖。
     *
     * @param plan 已保存的迁移审批方案
     * @param step 当前待执行的交付步骤
     */
    private void requireDelivery(TransferImportPlanStore.Plan plan, Map<String,Object> step) {
        String type = String.valueOf(step.get("type"));
        long target = TransferVersionReferences.positive(step.get("targetId"));
        boolean overwrite = Boolean.TRUE.equals(step.get("requiresOverwrite"));
        if (!step.containsKey("requiresOverwrite")) {
            // 升级前已完成草稿阶段的方案从实际落库结果判断；实验草稿另核对审批时已有的生产目标。
            var rows = (List<?>) plan.result().getOrDefault("resources", plan.result().getOrDefault("actualRows", List.of()));
            for (var raw : rows) if (raw instanceof Map<?,?> row && sameItem(step, row, "sourceKey")) {
                overwrite |= "OVERWRITTEN".equals(row.get("status"));
                if ("DRAFT".equals(row.get("status"))) {
                    for (var old : reviewRows(plan)) if (old instanceof Map<?,?> reviewed && sameItem(step, reviewed, "key"))
                        overwrite |= Objects.equals(String.valueOf(target), Objects.toString(reviewed.get("targetId"), ""));
                }
            }
        }
        resourceAccess.requirePermission(type, target, "transfer:import");
        if (overwrite) resourceAccess.requirePermission(type, target, "transfer:overwrite");
        resourceAccess.requirePermission(type, target, "approval:submit");
        resourceAccess.requirePermission(type, target, type.toLowerCase(Locale.ROOT) + ":submit");
        if ("PUBLISH".equals(step.getOrDefault("delivery", "PUBLISH"))) {
            resourceAccess.requirePermission(type, target, "approval:approve");
            resourceAccess.requirePermission(type, target, type.toLowerCase(Locale.ROOT) + ":approve");
        }
    }

    /**
     * 同时比较项目成员和源资源键，避免跨成员误用同号记录。
     *
     * @param step 待执行步骤
     * @param row 历史或已应用的资源行
     * @param key 记录中保存资源键的属性名
     * @return 步骤与记录指向同一资源时为 true
     */
    private static boolean sameItem(Map<String,Object> step, Map<?,?> row, String key) {
        return Objects.equals(step.get("key"), row.get(key))
                && Objects.equals(Objects.toString(step.get("member"), ""), Objects.toString(row.get("member"), ""));
    }

    /**
     * 对已有项目和待新建项目分别执行指定授权检查。
     *
     * @param ids 目标项目主键集合，负值表示新建范围
     * @param permission 待检查的权限码
     */
    private void requireScopes(List<Long> ids, String permission) {
        for (Long id : ids) {
            if (id < 0) {
                projects.requireNewProjectPermission(permission);
            } else projects.requirePermission(permission, id);
        }
    }

    /**
     * 生成可由临时任务保存的简要回执，敏感明细留给重新授权的详情入口。
     *
     * @param plan 已保存的迁移审批方案
     * @return 方案、申请、状态及原包基本信息
     */
    private Map<String, Object> receipt(TransferImportPlanStore.Plan plan) {
        var result = new LinkedHashMap<String, Object>();
        result.put("planId", plan.id());
        result.put("approvalRequestId", plan.approval());
        result.put("planStatus", plan.status());
        result.put("applied", "APPLIED".equals(plan.status()));
        result.put("digest", plan.fileDigest());
        result.put("packageDigest",plan.fileDigest());
        result.put("packageName",plan.intent().get("packageName"));
        // 普通包保持原回执的整数类型，超出 32 位范围时仍返回完整字节数。
        long size = plan.size();
        if (size <= Integer.MAX_VALUE) result.put("packageSize",Math.toIntExact(size));
        else result.put("packageSize",size);
        result.put("packageKind",Boolean.TRUE.equals(plan.intent().get("set")) ? "PROJECT_SET" : "RESOURCE_PACKAGE");
        // 提交结果可能缓存于临时任务；明细仅在按当前身份重新授权的详情入口返回。
        return result;
    }

    /**
     * 流式读取整个迁移包文件计算摘要。
     *
     * @param file 待处理的迁移包文件
     * @return 文件的 SHA-256 十六进制摘要
     * @throws IOException 无法读取原包
     */
    private static String digest(Path file) throws IOException {
        try {
            var hash = MessageDigest.getInstance("SHA-256");
            try (var in = new DigestInputStream(Files.newInputStream(file), hash)) {
                in.transferTo(OutputStream.nullOutputStream());
            }
            return HexFormat.of().formatHex(hash.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
