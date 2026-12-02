package com.hengshucredit.rule.server.transfer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hengshucredit.rule.model.dto.GovernanceDraftRequest;
import com.hengshucredit.rule.model.dto.GovernanceSubmitRequest;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.artifact.Sha256Digests;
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

@Service
public class TransferImportPlanService {
    public static final String TYPE = "TRANSFER_PLAN";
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

    @jakarta.annotation.Resource private TransferPlanPublication publication;
    @jakarta.annotation.Resource @Lazy private TransferTaskService tasks;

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

    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> submit(
            Path archive,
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
        String fileDigest = digest(archive);
        var reviewed = review(archive, set, options);
        if (set && expected == null || expected != null && !expected.equals(reviewed.digest()))
            throw new IllegalArgumentException("导入目标或制品已变化，请重新预检");
        var intent = new LinkedHashMap<String, Object>();
        intent.put("set", set);
        intent.put("options", options);
        intent.put("confirmation", reviewed.digest());
        var rows = new ArrayList<Map<String, Object>>();
        for (var raw : reviewed.rows()) {
            var row = CanonicalJson.readMap(CanonicalJson.write(raw));
            if (options.decisions() != null) {
                String member = Objects.toString(row.get("member"), "");
                var choice =
                        options.decisions().member(member).stream()
                                .filter(item -> item.key().equals(row.get("key")))
                                .findFirst()
                                .orElse(null);
                if (choice != null) {
                    if (choice.expectedTargetSnapshot() != null
                                    && !Objects.equals(
                                            choice.expectedTargetSnapshot().toString(),
                                            Objects.toString(row.get("targetSnapshotId"), null))
                            || choice.expectedTargetDigest() != null
                                    && !Objects.equals(
                                            choice.expectedTargetDigest(), row.get("targetDigest")))
                        throw TransferPlanIssue.resource(
                                choice, row, "targetVersion", "首次对照的生产版本已变化，请重新预检");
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
        long id = store.create(key, scope.userId(), fileDigest, stamp, intent, archive);
        var concurrent = store.find(id, true);
        if (concurrent.approval() != null) return receipt(concurrent);
        var plan = store.find(id, false);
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

    private record Review(String digest, List<?> rows, List<Long> projects) {}

    Map<String, Object> previewSingle(
            TransferBundleCodec.Decoded decoded,
            TransferImportOptions options,
            TransferProgress progress) {
        var slices = TransferPackageProjects.split(decoded, options);
        if (slices.size() == 1 && slices.get(0).code().isEmpty())
            return transfer.preview(decoded, slices.get(0).options(), progress);
        var merged = new LinkedHashMap<String, Object>();
        var rows = new ArrayList<Map<String, Object>>();
        var issues = new LinkedHashSet<String>();
        var candidates = new ArrayList<Object>();
        for (var slice : slices) {
            var part = transfer.preview(slice.decoded(), slice.options(), progress, true, false);
            for (Object raw : (List<?>) part.get("resources")) {
                var row = CanonicalJson.readMap(CanonicalJson.write(raw));
                row.put("member", slice.code());
                rows.add(row);
            }
            for (String field : List.of("permissionIssues", "missingFunctionLibraries"))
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
                            "overwriteToken"))
                if (row.get(key) != null) keys.put(key, row.get(key));
            result.add(keys);
        }
        return result;
    }

    private Review review(Path file, boolean set, TransferImportOptions options)
            throws IOException {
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
                            Math.toIntExact(Files.size(file)),
                            null,
                            null,
                            options.updateFunctions(),
                            options.setTargets(),
                            options.setOverwriteSelections(),
                            options.skipTestCases(),
                            TransferProgress.NONE,
                            options.decisions());
            if (!result.ready())
                throw new IllegalArgumentException(
                        result.projects().stream()
                                .flatMap(p -> p.issues().stream())
                                .findFirst()
                                .orElse("请先处理项目合集的预检问题"));
            var rows = new ArrayList<Map<String, Object>>();
            for (var member : result.projects()) {
                if (!options.setTargets().containsKey(member.code())) targetProjects.add(-1L);
                for (var item : member.reviewRows()) rows.add(item);
            }
            return new Review(result.digest(), rows, List.copyOf(targetProjects));
        }
        options.requireSinglePackageOptions();
        if (Boolean.TRUE.equals(options.createProject())) targetProjects.add(-1L);
        var decoded =
                TransferArchivedRuleVersions.expand(new TransferBundleCodec().decodeDeferred(file));
        var report = previewSingle(decoded, options, TransferProgress.NONE);
        for (String field : List.of("permissionIssues", "missingFunctionLibraries"))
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
        if (targetProjects.isEmpty()) targetProjects.add(0L);
        return new Review(decoded.packageDigest(), rows, List.copyOf(targetProjects));
    }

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
        snapshot.put(
                "resources",
                plan.intent().getOrDefault("receiptRows", plan.intent().get("resources")));
        snapshot.put("targetProjects", plan.intent().get("targetProjects"));
        return snapshot;
    }

    TransferImportPlanStore.Plan verify(ResourceSnapshot snapshot) {
        var content = CanonicalJson.readMap(snapshot.snapshotJson());
        var plan = store.find(TransferVersionReferences.positive(content.get("id")), false);
        if (!plan.reviewDigest().equals(content.get("reviewDigest"))
                || !plan.fileDigest().equals(content.get("packageDigest"))
                || !Objects.equals(
                        CanonicalJson.write(content.get("resources")),
                        CanonicalJson.write(
                                plan.intent()
                                        .getOrDefault(
                                                "receiptRows", plan.intent().get("resources")))))
            throw new IllegalArgumentException("迁移审批方案已变化，请重新提交");
        requireScopes(projectIds(plan), "transfer:import");
        return plan;
    }

    void approved(TransferImportPlanStore.Plan plan, long requestId, String actor) {
        if (!Objects.equals(plan.approval(), requestId) || !"PENDING".equals(plan.status()))
            throw new IllegalStateException("迁移审批状态已变化");
        store.status(plan.id(), "READY", Map.of());
        TransactionSynchronizationManager.registerSynchronization(
                new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        tasks.scheduleApproved(() -> run(plan.id(), actor));
                    }
                });
    }

    public Map<String, Object> retry(long id, String actor) {
        var plan = store.find(id, false);
        if (plan.approval() == null) throw new IllegalStateException("迁移方案尚未提交");
        approvals.detail(plan.approval());
        return run(id, actor);
    }

    Map<String, Object> run(long id, String actor) {
        var authorized = store.find(id, false);
        requireScopes(projectIds(authorized), "transfer:import");
        if (!Set.of("READY", "STAGED", "FAILED", "APPLIED").contains(authorized.status()))
            throw new IllegalStateException("迁移方案尚未审批通过");
        store.ensureProgress(id);
        try {
            var prepared =
                    independent.execute(
                            tx -> {
                                var plan = store.find(id, true);
                                if (plan.result().containsKey("completedSteps"))
                                    return receipt(plan);
                                if ("APPLIED".equals(plan.status())) return receipt(plan);
                                if (!Set.of("READY", "FAILED").contains(plan.status()))
                                    throw new IllegalStateException("迁移方案状态已变化");
                                Path archive = null;
                                Long priorGlobal = null;
                                boolean createdGlobal = false;
                                try {
                                    archive = Files.createTempFile("approved-import-", ".zip");
                                    store.writeFile(plan, archive);
                                    if (!plan.fileDigest().equals(digest(archive)))
                                        throw new IllegalArgumentException("迁移制品摘要不符");
                                    var options =
                                            json.convertValue(
                                                    plan.intent().get("options"),
                                                    TransferImportOptions.class);
                                    boolean set = Boolean.TRUE.equals(plan.intent().get("set"));
                                    TransferProgress progress =
                                            (percent, message) ->
                                                    store.progress(id, percent, message);
                                    progress.report(1, "重新校验已审批制品和目标版本");
                                    var current = review(archive, set, options);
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
                                                        options.decisions());
                                        result =
                                                CanonicalJson.readMap(CanonicalJson.write(applied));
                                    } else {
                                        var decoded =
                                                TransferArchivedRuleVersions.expand(
                                                        new TransferBundleCodec()
                                                                .decodeDeferred(archive));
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
                                    result.put("completedSteps", 0);
                                    store.status(id, "STAGED", result);
                                    return receipt(store.find(id, false));
                                } catch (IOException e) {
                                    throw new UncheckedIOException("读取审批制品失败", e);
                                } finally {
                                    if (createdGlobal)
                                        TransferImportScope.leaveGlobalTarget(priorGlobal);
                                    if (archive != null)
                                        try {
                                            Files.deleteIfExists(archive);
                                        } catch (IOException e) {
                                            archive.toFile().deleteOnExit();
                                        }
                                }
                            });
            if (prepared == null) throw new IllegalStateException("迁移事务未返回结果");
            for (; ; ) {
                var finished =
                        independent.execute(
                                tx -> {
                                    var plan = store.find(id, true);
                                    if ("APPLIED".equals(plan.status())) return true;
                                    var result = new LinkedHashMap<>(plan.result());
                                    var steps =
                                            (List<?>) result.getOrDefault("deliveries", List.of());
                                    int index = ((Number) result.get("completedSteps")).intValue();
                                    if (index >= steps.size()) {
                                        result.remove("issues");
                                        store.progress(id, 100, "迁移方案执行完成");
                                        store.status(id, "APPLIED", result);
                                        return true;
                                    }
                                    var step =
                                            CanonicalJson.readMap(
                                                    CanonicalJson.write(steps.get(index)));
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
                                });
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
                            store.status(id, "FAILED", result);
                        }
                        return receipt(store.find(id, false));
                    });
        }
    }

    public void requireReviewVisibility(long approval, String snapshotJson) {
        var snapshot = CanonicalJson.readMap(snapshotJson);
        var plan = store.find(TransferVersionReferences.positive(snapshot.get("id")), false);
        if (!Objects.equals(plan.approval(), approval))
            throw new IllegalArgumentException("迁移方案与审批申请不匹配");
        requireScopes(projectIds(plan), "transfer:view");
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

    public Map<String, Object> detail(long id) {
        var plan = store.find(id, false);
        if (plan.approval() == null) throw new IllegalStateException("迁移申请尚未创建");
        approvals.detail(plan.approval());
        requireScopes(projectIds(plan), "transfer:view");
        return receipt(plan);
    }

    private static List<Long> projectIds(TransferImportPlanStore.Plan plan) {
        return ((List<?>) plan.intent().get("targetProjects"))
                .stream().map(value -> Long.valueOf(value.toString())).toList();
    }

    private void requireScopes(List<Long> ids, String permission) {
        for (Long id : ids) {
            if (id < 0) {
                var scope = projects.current();
                if (scope != null
                        && (!scope.allProjects() || !scope.permissions().contains(permission)))
                    throw new IllegalArgumentException("新建目标项目需要完整项目范围和 " + permission);
            } else projects.requirePermission(permission, id);
        }
    }

    private Map<String, Object> receipt(TransferImportPlanStore.Plan plan) {
        var result = new LinkedHashMap<String, Object>();
        result.put("planId", plan.id());
        result.put("approvalRequestId", plan.approval());
        result.put("planStatus", plan.status());
        result.put("applied", "APPLIED".equals(plan.status()));
        result.put("digest", plan.fileDigest());
        result.put(
                "resources",
                plan.intent().getOrDefault("receiptRows", plan.intent().get("resources")));
        result.put("progress", store.progress(plan.id()));
        result.put("execution", plan.result());
        return result;
    }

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
