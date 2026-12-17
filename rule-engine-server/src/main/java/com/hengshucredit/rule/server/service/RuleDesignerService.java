package com.hengshucredit.rule.server.service;

import com.alibaba.fastjson.JSON;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.hengshucredit.rule.core.compiler.CompileResult;
import com.hengshucredit.rule.model.dto.RuleDesignerCompileRequest;
import com.hengshucredit.rule.model.dto.RuleDesignerCompileResponse;
import com.hengshucredit.rule.model.dto.RuleDesignerCompileTaskResponse;
import com.hengshucredit.rule.model.dto.RuleDesignerDraftRequest;
import com.hengshucredit.rule.model.dto.RuleDraftSaveRequest;
import com.hengshucredit.rule.model.dto.RuleDraftSaveResponse;
import com.hengshucredit.rule.model.dto.RulePreflightReport;
import com.hengshucredit.rule.model.dto.RuleValidationIssue;
import com.hengshucredit.rule.model.entity.RuleDesignerSaveOperation;
import com.hengshucredit.rule.model.entity.RuleRevision;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.artifact.RulePreflightValidationService;
import com.hengshucredit.rule.server.artifact.Sha256Digests;
import com.hengshucredit.rule.server.common.RuleGovernanceException;
import com.hengshucredit.rule.server.mapper.RuleDesignerSaveOperationMapper;
import jakarta.annotation.PreDestroy;
import jakarta.annotation.Resource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * 设计器的编译与保存入口。编译任务只保留短期结果，草稿、操作记录和审批各有独立生命周期。
 * <p>沿着一次编辑排查时，先用 definitionId 定位规则，再按 taskId 查编译、
 * 按 requestId 查保存、按 revisionId 查修订。三种 ID 不能互换。
 */
@Service
public class RuleDesignerService {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(RuleDesignerService.class);
    @Autowired(required = false) private RuleCompileCompletionNotifier completionNotifier;
    @Resource private com.hengshucredit.rule.server.security.ConsoleProjectAccess consoleProjects;
    @Resource private com.hengshucredit.rule.server.security.ConsoleResourceAccess consoleResources;
    private static final String COMPILE_TASK_PREFIX = "rule:designer:compile:";
    private static final long COMPILE_TASK_TTL_MINUTES = 30L;
    @Resource private RuleLifecycleService lifecycleService;
    @Resource private RuleDraftService draftService;
    @Resource private RulePreflightValidationService preflightService;
    @Resource private RuleDesignerSaveOperationMapper operationMapper;
    @Resource private ConsoleOperatorResolver operatorResolver;
    @Resource private RuleReferenceNamespaceGuard referenceNamespaceGuard;
    @Autowired(required = false) private StringRedisTemplate compileTaskRedis;

    private final Map<String, CompileTask> compileTasks = new ConcurrentHashMap<>();
    private final ExecutorService compileExecutor = new ThreadPoolExecutor(
            Math.max(2, Math.min(8, Runtime.getRuntime().availableProcessors())),
            Math.max(2, Math.min(8, Runtime.getRuntime().availableProcessors())),
            60L, TimeUnit.SECONDS, new ArrayBlockingQueue<>(64),
            new CompileThreadFactory(), new ThreadPoolExecutor.AbortPolicy());

    /**
     * 同步检查当前画布。复用后台任务的来源校验和预检，不插入修订。
     *
     * @param definitionId 已存在的规则定义主键，决定模型类型与项目范围
     * @param request 必填画布 JSON，可成对指定来源类型及来源主键
     * @return 脚本生成结果和完整预检报告，两者可能给出不同结论
     */
    public RuleDesignerCompileResponse compile(Long definitionId, RuleDesignerCompileRequest request) {
        requirePayload(request);
        return compilePrepared(prepare(definitionId, request));
    }

    /**
     * 提交后台编译任务，避免设计器请求被长时间的预检或脚本解析阻塞。
     *
     * @param definitionId 规则定义主键
     * @param request 画布内容和可选来源
     * @return 无需等待回调的任务快照
     */
    public RuleDesignerCompileTaskResponse submitCompile(Long definitionId,
                                                          RuleDesignerCompileRequest request) {
        return submitCompile(definitionId, request, null);
    }

    /**
     * 在请求线程校验来源并构造临时修订，再把当前项目权限上下文带入有界线程池。
     * 排队期间引用来源可能变化，工作线程仍须复核。队列满时清除任务占位。
     *
     * @param definitionId 规则定义主键，同时限定任务查询范围
     * @param request 当前画布及可选来源，传入的 modelJson 会覆盖来源中的设计内容
     * @param onComplete 可空，在工作线程写入终态后回调。请求超时不会取消编译
     * @return 提交时的快照，短任务可能已完成。后续用返回的 taskId 查询
     * @throws RuleGovernanceException 请求不合法或编译队列已满时抛出
     */
    public RuleDesignerCompileTaskResponse submitCompile(Long definitionId, RuleDesignerCompileRequest request,
                                                          Consumer<RuleDesignerCompileTaskResponse> onComplete) {
        long submittedAt = System.currentTimeMillis();
        requirePayload(request);
        pruneCompileTasks();
        RuleRevision revision = prepare(definitionId, request);
        CompileTask task = new CompileTask(UUID.randomUUID().toString(), definitionId);
        task.submittedAt = submittedAt;
        task.queuedAt = System.currentTimeMillis();
        task.modelDigest = Sha256Digests.text(revision.getModelJson());
        compileTasks.put(task.taskId, task);
        persistCompileTask(task);
        try {
            Runnable compile = () -> runCompileTask(task, revision, onComplete);
            compileExecutor.execute(consoleProjects == null ? compile : consoleProjects.wrap(compile));
        } catch (RejectedExecutionException e) {
            compileTasks.remove(task.taskId);
            if (compileTaskRedis != null) {
                try { compileTaskRedis.delete(compileTaskKey(task.taskId)); }
                catch (RuntimeException ignored) { /* No task ID is returned for a rejected submission. */ }
            }
            throw error(429, "COMPILE_QUEUE_FULL", "编译任务较多，请稍后重试");
        }
        return task.snapshot();
    }

    /**
     * 先检查规则编辑权限，再查本机和 Redis。其他规则的任务与不存在的任务返回相同错误。
     *
     * @param definitionId 发起编译时的规则定义主键
     * @param taskId 提交响应中的任务标识，不携带访问权限
     * @return 此刻的任务状态，终态 SUCCEEDED 仍需检查 result.compileSuccess
     * @throws RuleGovernanceException 没有可读取的对应任务时返回 COMPILE_TASK_NOT_FOUND
     */
    public RuleDesignerCompileTaskResponse getCompileTask(Long definitionId,
                                                           String taskId) {
        if (consoleResources != null) consoleResources.require("RULE", definitionId, "edit");
        pruneCompileTasks();
        CompileTask task = compileTasks.get(taskId);
        if (task != null && definitionId.equals(task.definitionId)) return task.snapshot();
        CompileTask remote = readRemoteCompileTask(definitionId, taskId);
        if (remote != null) return remote.snapshot();
        throw error(404, "COMPILE_TASK_NOT_FOUND", "编译任务不存在或已过期");
    }

    /**
     * 区分任务异常与模型诊断。正常产出报告即为 SUCCEEDED，抛出异常才记为 FAILED。先写结果再公布终态，最后唤醒等待方，断开的 HTTP 连接不影响后续查询。
     *
     * @param task 当前后台编译任务及其状态快照
     * @param revision 操作所针对的规则修订
     * @param onComplete 编译任务结束后的通知回调
     */
    private void runCompileTask(CompileTask task, RuleRevision revision, Consumer<RuleDesignerCompileTaskResponse> onComplete) {
        task.startedAt = System.currentTimeMillis();
        task.status = "RUNNING";
        persistCompileTask(task);
        String terminalStatus = "SUCCEEDED";
        try {
            // 排队期间来源可能变化，后台执行前再次核对。
            requireLocalNamespace(revision);
            task.result = compilePrepared(revision);
        } catch (Exception e) {
            task.errorMessage = e.getMessage() == null ? "后台编译失败" : e.getMessage();
            terminalStatus = "FAILED";
        } finally {
            task.completedAt = System.currentTimeMillis();
            task.status = terminalStatus;
            persistCompileTask(task);
            if (onComplete != null) {
                try { onComplete.accept(task.snapshot()); }
                catch (RuntimeException disconnected) { LOG.debug("Compile response closed for task {}", task.taskId, disconnected); }
            }
            LOG.info("Rule compile taskId={} definitionId={} status={} prepareMs={} queueMs={} executionMs={}",
                    task.taskId, task.definitionId, task.status, task.queuedAt - task.submittedAt,
                    task.startedAt - task.queuedAt, task.completedAt - task.startedAt);
            if (completionNotifier != null) completionNotifier.completed(task.taskId);
            pruneCompileTasks();
        }
    }

    /**
     * 仅回收本机已完成任务。先按结束时间过期，再按完成顺序压缩数量和结果字符总量。
     * 至少保留最近一份未过期结果，避免单份大报告完成后立即无法读取。
     */
    @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 60000)
    public void pruneCompileTasks() {
        long expireAt = System.currentTimeMillis() - TimeUnit.MINUTES.toMillis(30);
        compileTasks.entrySet().removeIf(entry -> entry.getValue().completedAt > 0
                && entry.getValue().completedAt < expireAt);
        List<CompileTask> completed = compileTasks.values().stream().filter(task -> task.completedAt > 0)
                .sorted(java.util.Comparator.comparingLong(task -> task.completedAt)).toList();
        long retainedChars = completed.stream().mapToLong(task -> task.resultChars).sum();
        int count = completed.size();
        for (CompileTask task : completed) {
            if (count <= 128 && (retainedChars <= 8 * 1024 * 1024 || count <= 1)) break;
            if (compileTasks.remove(task.taskId, task)) { count--; retainedChars -= task.resultChars; }
        }
    }

    /**
     * 从预检报告单独提取脚本生成状态。依赖或字段不符合发布要求时仍允许查看已生成的脚本。
     *
     * @param revision 携带本次画布内容的临时修订或待覆盖草稿
     * @return 编译说明和预检报告，发布前仍须重新检查修订及固定用例
     */
    private RuleDesignerCompileResponse compilePrepared(RuleRevision revision) {
        RulePreflightReport report = preview(revision);
        boolean compiled = report.getCompiledScript() != null && report.getErrors().stream()
                .noneMatch(issue -> "COMPILE_FAILED".equals(issue.getCode()));
        RuleDesignerCompileResponse response = new RuleDesignerCompileResponse();
        response.setCompileSuccess(compiled);
        response.setCompileMessage(compiled ? null : report.getErrors().stream()
                .filter(issue -> "COMPILE_FAILED".equals(issue.getCode()))
                .map(RuleValidationIssue::getMessage).findFirst().orElse("规则编译失败"));
        response.setCompiledScript(report.getCompiledScript());
        response.setCompiledType(report.getCompiledType());
        response.setPreflightReport(report);
        return response;
    }

    /**
     * 在同一事务中按规则加锁、识别重试、写入草稿并记录响应。网络超时后用原请求重试，
     * 包括同一操作者、requestId 和请求内容。更改内容后应生成新的 requestId。
     * <p>新增时从来源建立独立修订。覆盖时先核对锁版本，最终由 RuleDraftService
     * 按旧锁版本条件更新。允许暂存有编译错误的设计，调用方需分别显示保存结果与诊断。
     *
     * @param definitionId 路径中的规则定义主键
     * @param request NEW 不传目标修订和锁版本，OVERWRITE 必须传入两者
     * @return 已保存的修订、设计版本和合并后的诊断。重复请求返回首次保存的快照
     * @throws RuleGovernanceException 请求标识冲突、草稿已变化或编译任务不匹配等情况
     */
    @Transactional
    public RuleDraftSaveResponse save(Long definitionId, RuleDesignerDraftRequest request) {
        requirePayload(request);
        boolean overwrite = "OVERWRITE".equals(request.getSaveMode());
        if ((!overwrite && !"NEW".equals(request.getSaveMode()))
                || request.getRequestId() == null || request.getRequestId().isBlank()
                || request.getRequestId().length() > 128
                || (overwrite && (request.getRevisionId() == null || request.getLockVersion() == null
                || request.getLockVersion() < 0))
                || (!overwrite && (request.getRevisionId() != null || request.getLockVersion() != null))) {
            throw error(400, "DRAFT_SAVE_CONTRACT_INVALID", "请提供保存方式、请求标识，以及覆盖时的草稿 ID 和锁版本");
        }
        lockDefinition(definitionId);
        String digest = Sha256Digests.text(CanonicalJson.write(
                Map.of("request", request, "actor", actor())));
        RuleDesignerSaveOperation existing = findOperation(definitionId, request.getRequestId());
        if (existing != null) {
            if (!digest.equals(existing.getRequestDigest())) {
                throw error(409, "REQUEST_ID_REUSED", "请求标识已用于不同保存内容，请使用新的请求标识");
            }
            return JSON.parseObject(existing.getResponseJson(), RuleDraftSaveResponse.class);
        }

        RuleRevision revision;
        if (overwrite) {
            revision = editable(definitionId, request.getRevisionId());
            if (!request.getLockVersion().equals(revision.getLockVersion())) {
                throw error(409, "DRAFT_LOCK_CONFLICT", "草稿已变化，请核对当前内容后重试");
            }
            if (request.getSourceType() != null && (!"REVISION".equals(request.getSourceType().name())
                    || !revision.getId().equals(request.getSourceId()))) {
                throw error(400, "SOURCE_REVISION_MISMATCH", "覆盖来源必须是当前草稿");
            }
            requireLocalNamespace(revision);
        } else {
            revision = prepare(definitionId, request);
            if ("REUSE".equals(request.getRestoreMode())) {
                if (request.getSourceType() != com.hengshucredit.rule.model.enums.RuleDraftSourceType.VERSION)
                    throw error(400, "RESTORE_SOURCE_INVALID", "复用版本号必须选择已发布的历史版本");
                lifecycleService.configureRestoreVersion(revision, request.getSourceId());
            } else if (request.getRestoreMode() != null && !"NEW".equals(request.getRestoreMode())) {
                throw error(400, "RESTORE_MODE_INVALID", "恢复方式无效");
            }
        }
        revision.setModelJson(request.getModelJson());
        RuleDesignerCompileResponse compiled = reuseCompileTask(definitionId, request, revision);
        if (compiled == null) compiled = compilePrepared(revision);
        if (!overwrite) insertDraft(revision);

        RuleDraftSaveRequest save = new RuleDraftSaveRequest();
        save.setDefinitionId(definitionId);
        save.setRevisionId(revision.getId());
        save.setLockVersion(revision.getLockVersion());
        save.setModelJson(request.getModelJson());
        save.setOpenApiConfigJson(request.getOpenApiConfigJson());
        save.setUpdateOpenApiConfig(request.getUpdateOpenApiConfig());
        RuleDraftSaveResponse response = saveDraft(save, toCompileResult(compiled));
        List<RuleValidationIssue> issues = new ArrayList<>(compiled.getPreflightReport().getErrors());
        issues.addAll(compiled.getPreflightReport().getWarnings());
        for (RuleValidationIssue issue : response.getIssues()) {
            if (issues.stream().noneMatch(prior -> prior.getCode().equals(issue.getCode())
                    && (java.util.Objects.equals(prior.getPath(), issue.getPath())
                    || java.util.Objects.equals(prior.getMessage(), issue.getMessage())))) issues.add(issue);
        }
        response.setIssues(issues);
        recordSave(response.getRevision(), request.getSaveMode());
        RuleDesignerSaveOperation operation = new RuleDesignerSaveOperation();
        operation.setDefinitionId(definitionId);
        operation.setRequestId(request.getRequestId());
        operation.setRequestDigest(digest);
        operation.setResponseJson(JSON.toJSONString(response));
        operation.setCreateBy(actor());
        operation.setCreateTime(LocalDateTime.now());
        insertOperation(operation);
        return response;
    }

    /**
     * 校验设计器提交的模型载荷，缺失或不满足约束时拒绝后续编译。
     *
     * @param request 本次设计器的模型和编辑来源
     */
    private void requirePayload(RuleDesignerCompileRequest request) {
        if (request == null || request.getModelJson() == null || request.getModelJson().isBlank()
                || ((request.getSourceType() == null) != (request.getSourceId() == null))) {
            throw error(400, "DESIGNER_CONTRACT_INVALID", "请提供当前配置，来源类型与来源 ID 必须同时提供");
        }
    }

    /**
     * 按规则归属和 modelJson 原文摘要核对任务。重新排版 JSON 也可能导致摘要不同。
     *
     * @param definitionId 保存目标所属的规则
     * @param request 仅复用本次画布对应的 compileTaskId
     * @param revision 已填入待保存 modelJson 的修订
     * @return 未指定任务时返回 null 触发同步编译，指定任务但过期或未完成时直接报错
     */
    private RuleDesignerCompileResponse reuseCompileTask(Long definitionId,
                                                          RuleDesignerDraftRequest request,
                                                          RuleRevision revision) {
        if (request.getCompileTaskId() == null || request.getCompileTaskId().isBlank()) return null;
        CompileTask task = compileTasks.get(request.getCompileTaskId());
        if (task == null) {
            task = readRemoteCompileTask(definitionId, request.getCompileTaskId());
        }
        if (task == null || !definitionId.equals(task.definitionId)
                || !Sha256Digests.text(revision.getModelJson()).equals(task.modelDigest)) {
            throw error(409, "COMPILE_TASK_STALE", "编译结果已过期或与当前配置不一致，请重新编译");
        }
        if (!"SUCCEEDED".equals(task.status) || task.result == null) {
            throw error(409, "COMPILE_TASK_NOT_READY", "编译尚未完成，请等待编译结束后再保存");
        }
        return task.result;
    }

    /**
     * 在提交、开始和结束时刷新共享快照及过期时间。Redis 不可用时仅本机可读，跨实例调用方需处理任务查不到的情况。
     *
     * @param task 当前后台编译任务及其状态快照
     */
    private void persistCompileTask(CompileTask task) {
        if (task == null) return;
        try {
            Map<String, Object> payload = new java.util.LinkedHashMap<>();
            payload.put("definitionId", task.definitionId);
            payload.put("status", task.status);
            payload.put("modelDigest", task.modelDigest);
            payload.put("result", task.result);
            payload.put("errorMessage", task.errorMessage);
            payload.put("submittedAt", task.submittedAt);
            payload.put("queuedAt", task.queuedAt);
            payload.put("startedAt", task.startedAt);
            payload.put("completedAt", task.completedAt);
            String serialized = JSON.toJSONString(payload);
            task.resultChars = serialized.length();
            if (compileTaskRedis == null) return;
            compileTaskRedis.opsForValue().set(compileTaskKey(task.taskId), serialized,
                    COMPILE_TASK_TTL_MINUTES, TimeUnit.MINUTES);
        } catch (RuntimeException ignored) {
            // Redis is an optional cross-node enhancement; the local task remains usable when it is unavailable.
        }
    }

    /**
     * 从 Redis 读取其他节点写入的任务，沿用本机任务的响应转换和保存校验。
     * 这里只还原快照，不放入本机任务表，避免后续查询一直读到其他节点早期的 RUNNING 状态。
     *
     * @param definitionId 已授权的规则定义主键，必须与共享记录中的归属一致
     * @param taskId 提交编译时返回的任务标识
     * @return 任务快照，记录过期、归属不符或共享存储不可用时返回 null
     */
    private CompileTask readRemoteCompileTask(Long definitionId, String taskId) {
        if (compileTaskRedis == null || taskId == null || taskId.isBlank()) return null;
        try {
            String raw = compileTaskRedis.opsForValue().get(compileTaskKey(taskId));
            if (raw == null) return null;
            com.alibaba.fastjson.JSONObject payload = JSON.parseObject(raw);
            if (!definitionId.equals(payload.getLong("definitionId"))) return null;
            CompileTask task = new CompileTask(taskId, definitionId);
            task.status = payload.getString("status");
            task.modelDigest = payload.getString("modelDigest");
            task.result = payload.getObject("result", RuleDesignerCompileResponse.class);
            task.errorMessage = payload.getString("errorMessage");
            task.submittedAt = payload.getLongValue("submittedAt");
            task.startedAt = payload.getLongValue("startedAt");
            task.completedAt = payload.getLongValue("completedAt");
            return task;
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    /**
     * 为分布式编译状态查询定位 Redis 存储项。
     *
     * @param taskId 异步编译任务标识
     * @return 含任务标识的共享缓存键
     */
    private String compileTaskKey(String taskId) {
        return COMPILE_TASK_PREFIX + taskId;
    }

    /**
     * 将可复用的设计器编译响应还原为核心编译结果。
     *
     * @param compiled 与当前模型匹配的编译任务结果
     * @return 供草稿保存使用的编译信息
     */
    private CompileResult toCompileResult(RuleDesignerCompileResponse compiled) {
        CompileResult result = new CompileResult();
        result.setSuccess(compiled.isCompileSuccess());
        result.setCompiledScript(compiled.getCompiledScript());
        result.setCompiledType(compiled.getCompiledType());
        result.setErrorMessage(compiled.getCompileMessage());
        return result;
    }

    /**
     * 构造设计器保存或编译流程的结构化治理异常。
     *
     * @param status 目标 HTTP 状态码
     * @param code 业务问题编码
     * @param message 对本次失败的说明
     * @return 待抛出的规则治理错误
     */
    private RuleGovernanceException error(int status, String code, String message) {
        return new RuleGovernanceException(status, code, message,
                List.of(RuleValidationIssue.error(code, "$", message)));
    }

    /**
     * 保存前在当前事务内锁定规则定义，串行检查请求幂等和修订状态。
     *
     * @param definitionId 规则定义主键
     */
    protected void lockDefinition(Long definitionId) {
        if (lifecycleService.lockDefinition(definitionId) == null)
            throw error(400, "DEFINITION_NOT_FOUND", "规则定义不存在");
    }
    /**
     * 读取来源的配置和引用命名空间，再以本次画布为准替换模型。此处不分配修订号。
     *
     * @param id 规则定义主键
     * @param request 本次设计器的模型和编辑来源
     * @return 仅用于本次编译或暂存的候选修订
     */
    private RuleRevision prepare(Long id, RuleDesignerCompileRequest request) {
        // prepareDesignerDraft 已校验工作区或显式版本的完整引用来源链。
        RuleRevision revision = lifecycleService.prepareDesignerDraft(id, request.getSourceType(), request.getSourceId());
        revision.setModelJson(request.getModelJson());
        return revision;
    }
    /**
     * 验证修订属于当前规则且仍处于可编辑状态。
     *
     * @param id 规则定义主键
     * @param revisionId 规则修订主键
     * @return 通过检查的目标草稿
     */
    protected RuleRevision editable(Long id, Long revisionId) { return lifecycleService.requireEditableDraft(id, revisionId); }
    /**
     * 确认草稿中使用的字段主键可以按本地资源目录解释。
     *
     * @param revision 操作所针对的规则修订
     */
    protected void requireLocalNamespace(RuleRevision revision) {
        referenceNamespaceGuard.requireLocalNamespace(lifecycleService.loadDefinition(revision.getDefinitionId()), revision);
    }
    /**
     * 在未提交修订上执行预览校验。
     *
     * @param revision 操作所针对的规则修订
     * @return 当前画布的预检结果和编译问题
     */
    protected RulePreflightReport preview(RuleRevision revision) { return preflightService.validatePreview(revision); }
    /**
     * 通过生命周期服务登记设计器新建的草稿修订。
     *
     * @param revision 操作所针对的规则修订
     */
    protected void insertDraft(RuleRevision revision) { lifecycleService.insertDesignerDraft(revision); }
    /**
     * 保存未指定编译任务的草稿，由草稿服务同步编译。
     *
     * @param request 本次设计器的模型和编辑来源
     * @return 保存后的修订与编译诊断
     */
    protected RuleDraftSaveResponse saveDraft(RuleDraftSaveRequest request) { return draftService.save(request); }
    /**
     * 复用已核对内容的编译结果保存草稿。
     *
     * @param request 本次设计器的模型和编辑来源
     * @param precompiled 已核对模型内容的预编译结果
     * @return 保存后的修订与对应诊断
     */
    protected RuleDraftSaveResponse saveDraft(RuleDraftSaveRequest request,
                                               CompileResult precompiled) {
        return draftService.saveWithCompileResult(request, precompiled);
    }
    /**
     * 按新建或覆盖方式记录设计器保存事件。
     *
     * @param revision 操作所针对的规则修订
     * @param mode 本次选择的保存方式
     */
    protected void recordSave(RuleRevision revision, String mode) { lifecycleService.recordDesignerSave(revision, mode); }
    /**
     * 解析设计器操作的审计身份。
     *
     * @return 当前控制台操作人标识
     */
    protected String actor() { return operatorResolver.resolve(); }
    /**
     * 按规则和请求标识定位已处理的保存操作。
     *
     * @param definitionId 规则定义主键
     * @param key 本次保存的请求标识
     * @return 上次保存的幂等记录，不存在时为空
     */
    protected RuleDesignerSaveOperation findOperation(Long definitionId, String key) {
        return operationMapper.selectOne(new LambdaQueryWrapper<RuleDesignerSaveOperation>()
                .eq(RuleDesignerSaveOperation::getDefinitionId, definitionId)
                .eq(RuleDesignerSaveOperation::getRequestId, key));
    }
    /**
     * 写入请求摘要和首次保存响应，未成功插入时终止当前事务。
     *
     * @param operation 待持久化的设计器幂等记录
     */
    protected void insertOperation(RuleDesignerSaveOperation operation) {
        if (operationMapper.insert(operation) != 1) throw new IllegalStateException("保存幂等记录失败");
    }

    /** 服务关闭时停止接收编译任务并请求中断后台线程。 */
    @PreDestroy
    public void closeCompileExecutor() {
        compileExecutor.shutdownNow();
    }

    /** 一次后台编译的内部任务，保存所属规则、模型摘要、进度及结束结果，供状态查询和保存复用。 */
    private static final class CompileTask {
        private final String taskId;
        private final Long definitionId;
        private volatile String status = "PENDING";
        private volatile RuleDesignerCompileResponse result;
        private volatile String errorMessage;
        private volatile String modelDigest;
        private volatile long completedAt;
        private volatile long submittedAt;
        private volatile long queuedAt;
        private volatile long startedAt;
        private volatile long resultChars;

        /**
         * 绑定编译任务与规则定义，后续按两个标识共同校验。
         *
         * @param taskId 异步编译任务标识
         * @param definitionId 规则定义主键
         */
        private CompileTask(String taskId, Long definitionId) {
            this.taskId = taskId;
            this.definitionId = definitionId;
        }

        /**
         * 本机与跨节点查询共用的响应字段。模型摘要只用于服务端确认保存内容，不随响应返回。
         *
         * @return 供设计器轮询的任务状态及结果
         */
        private RuleDesignerCompileTaskResponse snapshot() {
            RuleDesignerCompileTaskResponse response = new RuleDesignerCompileTaskResponse();
            response.setTaskId(taskId);
            response.setStatus(status);
            response.setResult(result);
            response.setErrorMessage(errorMessage);
            response.setSubmittedAt(submittedAt);
            response.setStartedAt(startedAt);
            response.setCompletedAt(completedAt);
            return response;
        }
    }

    /** 为设计器后台编译执行器创建独立工作线程。 */
    private static final class CompileThreadFactory implements ThreadFactory {
        private final AtomicInteger sequence = new AtomicInteger();

        /**
         * 创建按编译任务用途命名的工作线程。
         *
         * @param runnable 需要在线程中运行的编译作业
         * @return 尚未启动的编译线程
         */
        @Override
        public Thread newThread(Runnable runnable) {
            Thread thread = new Thread(runnable, "rule-designer-compile-" + sequence.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        }
    }
}
