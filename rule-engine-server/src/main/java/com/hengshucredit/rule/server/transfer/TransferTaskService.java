package com.hengshucredit.rule.server.transfer;

import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.artifact.Sha256Digests;
import com.hengshucredit.rule.server.security.ConsoleAccessGuard;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import com.hengshucredit.rule.server.service.ConsoleOperatorResolver;
import com.hengshucredit.rule.server.service.OfflineTransferLogService;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

@Service
public class TransferTaskService {
    private static final Logger log = LoggerFactory.getLogger(TransferTaskService.class);
    @jakarta.annotation.Resource private TransferImportPlanService importPlans;
    @jakarta.annotation.Resource private TransferSftpFiles sftpFiles;
    private final TransferTaskStore store;
    private final OfflineResourceTransferService transfer;
    private final TransferProjectSetService projectSets;
    private final OfflineTransferLogService audit;
    private final ConsoleProjectAccess projects;
    private final ConsoleAccessGuard access;
    private final ConsoleOperatorResolver operators;
    private final TransactionTemplate transaction;
    // 大包解压、打包与模型治理共用节点堆内存，单节点逐个处理。
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(16), r -> new Thread(r, "offline-transfer"));

    void scheduleApproved(Runnable operation) {
        try { worker.execute(projects.wrap(operation)); }
        catch(java.util.concurrent.RejectedExecutionException full) { log.warn("迁移执行队列已满，已批准方案可从审批详情继续"); }
    }

    public enum Operation { EXPORT, PREVIEW, IMPORT, IMPORT_AND_VERIFY, SET_PREVIEW, SET_IMPORT, PLAN_SUBMIT, SET_PLAN_SUBMIT, INSPECT, SET_INSPECT;
        boolean singleImport() { return this == IMPORT || this == IMPORT_AND_VERIFY || this == PLAN_SUBMIT; }
        public String permission() { return this == EXPORT ? "transfer:export" : "transfer:import"; }
    }

    public record Request(UUID taskId, Operation operation, UUID uploadId, String digest,
                          TransferExportRequest selection, TransferImportOptions options) {}
    public record Status(String status, List<TransferTaskStore.Action> actions, Map<String, Object> result) {}

    public TransferTaskService(TransferTaskStore store, OfflineResourceTransferService transfer,
                               TransferProjectSetService projectSets,
                               OfflineTransferLogService audit, ConsoleProjectAccess projects, ConsoleAccessGuard access,
                               ConsoleOperatorResolver operators, TransactionTemplate transaction) {
        this.store = store;
        this.transfer = transfer;
        this.projectSets = projectSets;
        this.audit = audit;
        this.projects = projects;
        this.access = access;
        this.operators = operators;
        this.transaction = transaction;
    }

    public UUID submit(Request request, String session) {
        if (request == null || request.taskId() == null || request.operation() == null)
            throw new IllegalArgumentException("缺少迁移操作或任务标识");
        Operation operation = request.operation();
        access.require(operation.permission());
        var file = operation == Operation.EXPORT ? null : store.upload(request.uploadId(), session);
        if (operation == Operation.EXPORT && request.selection() == null) throw new IllegalArgumentException("请选择导出资源");
        if ((operation == Operation.PREVIEW || operation.singleImport()) && request.options() == null)
            throw new IllegalArgumentException("缺少迁移选项");
        if (operation == Operation.PREVIEW || operation.singleImport()) request.options().requireSinglePackageOptions();
        if (operation == Operation.IMPORT_AND_VERIFY && !Boolean.TRUE.equals(request.options().publishRules()))
            throw new IllegalArgumentException("请确认回归并发布导入的规则");
        if ((operation == Operation.SET_IMPORT || operation == Operation.SET_PLAN_SUBMIT) && (request.digest() == null || !request.digest().matches("[0-9a-f]{64}")))
            throw new IllegalArgumentException("请先预检项目合集");
        UUID id = request.taskId();
        String actor = operators.resolve();
        var options = request.options();
        if ((operation == Operation.SET_PREVIEW || operation == Operation.SET_IMPORT) && options != null && options.overwriteSelection() != null)
            throw new IllegalArgumentException("项目合集的覆盖选择须按成员项目提交");
        String fingerprint = options == null || !operation.singleImport() && operation!=Operation.SET_PLAN_SUBMIT && operation!=Operation.SET_IMPORT
                && options.overwriteSelection() == null && options.setOverwriteSelections() == null
                ? null : Sha256Digests.bytes(CanonicalJson.writeBytes(request));
        try { store.create(id, session, operation.name(), "RUNNING", 0, fingerprint); }
        catch (DuplicateKeyException retry) {
            var existing = store.owned(id, session);
            if (!operation.name().equals(existing.operation())) throw new IllegalArgumentException("迁移任务类型不匹配");
            if (!java.util.Objects.equals(fingerprint, existing.requestDigest())) throw new IllegalArgumentException("迁移任务的配置包或覆盖选择不匹配");
            return id;
        }
        Runnable work = projects.wrap(() -> execute(request, file, actor));
        try {
            worker.execute(() -> {
                try { work.run(); }
                catch (Exception failure) { fail(id, failure); }
                catch (OutOfMemoryError exhausted) {
                    // The worker is replaced by its executor. Finalize the persisted task for polling clients.
                    try { fail(id, new IllegalStateException("生成迁移包时节点内存不足", exhausted)); }
                    finally { throw exhausted; }
                }
            });
        } catch (RejectedExecutionException busy) {
            fail(id, new IllegalStateException("迁移队列已满，请稍后重试"));
        }
        return id;
    }

    private void execute(Request request, TransferTaskStore.Task file, String actor) {
        String id = request.taskId().toString();
        TransferBundleCodec.Decoded decoded = null;
        try (var progress = new TransferTaskProgress(store, id)) {
            access.require(request.operation().permission());
            if (request.operation() == Operation.EXPORT) {
                export(request, actor, id, progress);
                return;
            }
            progress.report(1, "合并已上传分块，准备读取配置包");
            Path archive = Files.createTempFile("tianshu-transfer-", ".zip");
            try {
                try (var out = Files.newOutputStream(archive)) { store.writeFile(file, out); }
                progress.report(6, "校验配置包结构和内容摘要");
                if (request.operation() == Operation.PREVIEW || request.operation()==Operation.INSPECT) {
                    decoded = TransferArchivedRuleVersions.expand(new TransferBundleCodec().decodeDeferred(archive));
                }
                var verified = decoded;
                transaction.executeWithoutResult(tx -> {
                    Object result = process(request, file, archive, verified, actor, progress.range(8, 95, ""));
                    progress.report(97, "保存迁移结果");
                    progress.flush();
                    store.finish(id, "SUCCESS", 0, result);
                });
            } catch (RuntimeException failure) {
                // 大包成功提交时不同时保留两份已解析配置；只在失败审计需要资源清单时从本地暂存文件恢复。
                if (request.operation().singleImport() && decoded == null) try {
                    decoded = new TransferBundleCodec().decodeDeferred(archive);
                } catch (RuntimeException unreadable) { failure.addSuppressed(unreadable); }
                throw failure;
            } finally {
                try { Files.deleteIfExists(archive); }
                catch (IOException cleanup) { log.warn("清理临时迁移文件失败，任务 {}", id, cleanup); }
            }
        } catch (IOException error) {
            var failure = new UncheckedIOException("无法读取临时迁移文件", error);
            recordFailure(request, actor, failure, decoded);
            throw failure;
        } catch (RuntimeException failure) {
            recordFailure(request, actor, failure, decoded);
            throw failure;
        }
    }

    private void export(Request request, String actor, String id, TransferTaskProgress progress) throws IOException {
        var archive = Files.createTempFile("tianshu-export-", ".zip");
        try {
            transaction.executeWithoutResult(tx -> {
                var selection = request.selection();
                try (var sink = Files.newOutputStream(archive)) {
                    var result = new java.util.LinkedHashMap<String, Object>();
                    TransferBundle bundle;
                    if (selection.includeSftpFiles()) {
                        var packed = transfer.exportFiles(selection, progress.range(0, 95, ""), sink);
                        bundle = packed.bundle();
                        result.put("sftp", packed.summary());
                    } else bundle = transfer.exportTo(selection.roots(), selection.recursive(), progress.range(0, 95, ""), sink);
                    progress.report(96, "保存配置包和导出审计记录");
                    progress.flush();
                    var saved = store.saveExport(id, archive);
                    Long logId = audit.recordExport(selection.roots(), bundle, saved.digest(), actor);
                    result.put("logId", logId);
                    store.finish(id, "SUCCESS", saved.size(), result);
                } catch (IOException failure) {
                    throw new UncheckedIOException("无法保存离线迁移包", failure);
                }
            });
        } finally {
            try { Files.deleteIfExists(archive); }
            catch (IOException cleanup) { log.warn("清理临时导出文件失败，任务 {}", id, cleanup); }
        }
    }

    private Object process(Request request, TransferTaskStore.Task file, Path archive, TransferBundleCodec.Decoded decoded, String actor, TransferProgress progress) {
        int size = file.size();
        if (request.operation()==Operation.SET_INSPECT) return projectSets.inventory(archive);
        if (request.operation()==Operation.INSPECT) {
            var members=decoded.bundle().resources().stream().filter(item->item.key().startsWith("PROJECT:"))
                    .map(item->Map.of("code",String.valueOf(item.configuration().get("projectCode")),
                            "name",java.util.Objects.toString(item.configuration().get("projectName"),""),"key",item.key())).toList();
            return Map.of("members",members,"digest",decoded.packageDigest());
        }
        if (request.operation().singleImport() || request.operation()==Operation.SET_IMPORT || request.operation()==Operation.SET_PLAN_SUBMIT) {
            try {
                progress.report(85,"核对目标版本并提交迁移审批");
                return importPlans.submit(archive,file.result()==null ? null : (String)file.result().get("packageName"),request.operation()==Operation.SET_IMPORT || request.operation()==Operation.SET_PLAN_SUBMIT,request.digest(),request.options(),actor);
            } catch (IOException e) { throw new UncheckedIOException("无法保存待审制品",e); }
        }
        if (request.operation() == Operation.SET_PREVIEW) {
            try {
                return projectSets.process(Files.newInputStream(archive), size,
                        request.operation() == Operation.SET_IMPORT ? request.digest() : null, actor,
                        request.options() != null && request.options().updateFunctions(),
                        request.options() == null ? Map.of() : request.options().setTargets(),
                        request.options() == null ? null : request.options().setOverwriteSelections(),
                        request.options() != null && request.options().skipTestCases(), progress,request.options()==null ? null : request.options().decisions());
            } catch (IOException error) { throw new UncheckedIOException("无法读取项目合集", error); }
        }
        var options = request.options();
        if (request.operation()!=Operation.PREVIEW) throw new IllegalArgumentException("不支持的迁移任务类型");
        return options.decisions()==null ? transfer.preview(decoded,options,progress) : importPlans.previewSingle(decoded,options,progress);
    }

    private void fail(UUID id, Exception failure) {
        log.warn("迁移任务 {} 执行失败", id, failure);
        String detail = failure instanceof IllegalArgumentException || failure instanceof IllegalStateException
                || failure instanceof com.hengshucredit.rule.server.security.ConsoleAccessDeniedException
                || failure instanceof com.hengshucredit.rule.server.common.RuleGovernanceException
                ? failure.getMessage() : "迁移执行失败，请联系管理员核对服务端日志（任务 " + id + "）";
        String message=detail==null ? "迁移执行失败" : detail;
        store.finish(id.toString(),"FAILED",0,failure instanceof TransferPlanIssue located
                ? Map.of("message",message,"issues",List.of(located.issue())) : Map.of("message",message));
    }

    private void recordFailure(Request request, String actor, RuntimeException failure, TransferBundleCodec.Decoded decoded) {
        try {
            if (request.operation().singleImport()) {
                audit.recordDecodedImport(decoded, decoded == null ? null : decoded.packageDigest(),
                        Map.of("taskId", request.taskId().toString(), "options", request.options()), actor,
                        java.util.Objects.toString(failure.getMessage(), "导入失败"));
            } else if (request.operation() == Operation.EXPORT || request.operation() == Operation.SET_IMPORT) {
                audit.recordFailure(request.operation() == Operation.EXPORT ? "EXPORT" : "IMPORT",
                        request.selection() == null ? List.of() : request.selection().roots(), actor, failure.getMessage());
            }
        } catch (RuntimeException auditFailure) { failure.addSuppressed(auditFailure); }
    }

    public TransferTaskStore.Task downloadable(UUID id, String session) {
        var task = store.owned(id, session);
        if (!"EXPORT".equals(task.operation()) || !"SUCCESS".equals(task.status()))
            throw new IllegalArgumentException("配置包尚未生成");
        // 重用审计日志的资源可见性索引，下载时再次检查所有随包资源的当前归属。
        if (!(task.result().get("logId") instanceof Number logId) || audit.getById(logId.longValue()) == null)
            throw new com.hengshucredit.rule.server.security.ConsoleAccessDeniedException("无权下载该配置包");
        audit.requireExportPermissions(logId.longValue());
        if (task.result().get("sftp") instanceof Map<?, ?> summary) sftpFiles.recheck(summary);
        return task;
    }

    public Status status(UUID id, String session, long after) {
        var task = store.owned(id, session);
        if ("UPLOAD".equals(task.operation())) throw new IllegalArgumentException("请选择迁移任务");
        access.require(Operation.valueOf(task.operation()).permission());
        return new Status(task.status(), store.actions(task.id(), after), task.result());
    }

    @PreDestroy public void close() { worker.shutdown(); }
}
