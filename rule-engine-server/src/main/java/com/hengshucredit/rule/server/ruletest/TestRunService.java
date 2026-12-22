package com.hengshucredit.rule.server.ruletest;

import com.hengshucredit.rule.core.trace.ServiceTrace;
import com.hengshucredit.rule.model.dto.RuleResult;
import com.hengshucredit.rule.model.dto.RuleTestSchema;
import com.hengshucredit.rule.model.entity.RuleExperiment;
import com.hengshucredit.rule.server.service.ModelFileStore;
import com.hengshucredit.rule.server.security.ConsoleAccessDeniedException;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import com.hengshucredit.rule.server.service.ConsoleOperatorResolver;
import com.hengshucredit.rule.model.dto.ApiScenarioExecutionResponse;
import com.hengshucredit.rule.server.service.FieldValidationException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.*;

/** 测试任务生命周期。批准和执行是独立操作，领取前后都不能转用另一份输入。 */
@Service
@RequiredArgsConstructor
class TestRunService {
    private static final String UNKNOWN_RECEIPT = "无法确认原调用是否已受理，请核对供应商回执，禁止重发";
    private final TestRunStore store;
    private final TestRunAccess access;
    private final TestRunDataService data;
    private final TestRunEngine engine;
    private final ConsoleProjectAccess projects;
    private final ConsoleOperatorResolver operators;
    private final TestRunQueues queues;
    private final TestRunLeases leases;
    private final TestRunTraces traces;
    private final TestOrderRecovery recovery;

    private RuleTestSchema validate(TestRunRequest request) {
        access.require(request,"edit");
        if (!request.offline()) access.require(request,"submit");
        var schema = data.schema(request);
        data.validate(request,schema);
        return schema;
    }

    RuleTestSchema previewSchema(RuleExperiment experiment) {
        access.requirePreview(experiment);
        return queues.callOffline(() -> ModelFileStore.localOnly(() -> data.previewExperiment(experiment)));
    }

    /** 只接受页面配置、加载字段时的摘要和单笔输入，不接收生产模式、授权或持久任务参数。 */
    Map<String,Object> previewExperiment(TestRunController.ExperimentPreview command) {
        var experiment = command.experiment();
        access.requirePreview(experiment);
        if (command.params() == null || command.modelDigest() == null)
            throw new IllegalArgumentException("请先加载实验字段并填写测试输入");
        return queues.callOffline(() -> ModelFileStore.localOnly(() -> {
            RuleTestSchema schema = data.previewExperiment(experiment);
            if (!command.modelDigest().equals(schema.getExecutionIdentity().getModelDigest()))
                throw new IllegalArgumentException("实验配置或分组规则已变化，请重新打开测试");
            var request = new TestRunRequest("EXPERIMENT", experiment.getId(), experiment.getProjectId(),
                    null, null, "OFFLINE", false, List.of(command.params()), null);
            data.validate(request, schema);
            return engine.previewExperiment(experiment, request, schema);
        }));
    }

    Map<String,Object> submit(TestRunRequest input, boolean confirmed) {
        if (!confirmed || input==null || input.offline()) throw new IllegalArgumentException("请确认提交生产测试审批");
        var request = access.resolve(input);
        var schema = validate(request);
        return detail(store.create(request,schema,access.name(request),access.actor(),operators.resolve(),null));
    }

    Map<String,Object> list(boolean review,int page,int size,Long projectId,String traceId) {
        long owner = access.actor();
        if (review && (!projects.current().can("approval:approve") || !projects.current().can("approval:view"))) {
            throw new ConsoleAccessDeniedException("没有审批处理权限");
        }
        if (projectId!=null) projects.requireProject(projectId);
        return store.list(owner,review,Math.max(1,page),Math.min(100,Math.max(1,size)),projectId,traceId);
    }

    Map<String,Object> review(String id, TestRunController.Review review) {
        if ("CANCEL".equals(review.action())) return cancel(id);
        var task = store.load(id);
        var request = access.resolve(task.snapshot().request());
        access.reviewer(request);
        if (!"PENDING".equals(task.status()) || request.offline()) throw new IllegalArgumentException("审批单已处理");
        String status = switch (Objects.toString(review.action(),"")) {
            case "APPROVE" -> "APPROVED";
            case "REJECT" -> "REJECTED";
            default -> throw new IllegalArgumentException("无效的审批操作");
        };
        String comment = Objects.toString(review.comment(),"").strip();
        if (comment.length()>1024) throw new IllegalArgumentException("审批意见过长");
        store.review(id,status,access.actor(),operators.resolve(),comment);
        return Map.of("id",id,"status",status);
    }

    Map<String,Object> cancel(String id) {
        var task = store.load(id);
        access.owner(task);
        if (!task.snapshot().request().batch() && "RUNNING".equals(task.status())) {
            throw new IllegalArgumentException("单笔测试已执行，无法取消");
        }
        store.cancel(task);
        return Map.of("id",id,"status","CANCELLED");
    }

    /** 请求变更、版本变更、审批重用都必须在调用任何业务来源前被拒绝。 */
    private TestRunStore.Task claim(TestRunController.Execute command,TestRunRequest request,RuleTestSchema schema,String lease) {
        TestRunStore.Task task = store.load(command.approvalId());
        access.owner(task);
        if (!"APPROVED".equals(task.status()) || task.snapshot().request().offline()) {
            throw new IllegalArgumentException("审批未通过或已执行，无法使用本次授权");
        }
        if (!task.requestDigest().equals(TestRunCodec.digest(request)) ||
                !task.targetDigest().equals(TestRunCodec.identity(schema))) {
            store.expire(task);
            throw new IllegalArgumentException("测试输入、文件或目标版本已变化，请重新提交审批");
        }
        store.claim(task,access.actor(),lease,traces.allocator(request,schema));
        return task;
    }

    /** 首次执行领取审批，恢复则只允许使用原申请快照。队列满时两种领取都不会发生。 */
    Map<String,Object> execute(TestRunController.Execute command) {
        TestRunRequest request = access.resolve(command.request());
        if (!request.offline() && (!command.confirmed() || command.approvalId()==null || command.approvalId().isBlank())) {
            throw new IllegalArgumentException("请先完成生产测试审批并再次确认执行");
        }
        if (request.offline() && command.approvalId()!=null && !command.approvalId().isBlank()) {
            throw new IllegalArgumentException("离线请求不能携带生产授权");
        }
        try (var ticket = queues.reserve(request)) {
            if (request.offline() && !request.batch()) {
                return ticket.call(() -> {
                    var current = access.resolve(request);
                    return single(null,current,validate(current),command,null);
                });
            }
            var schema = validate(request);
            String lease = UUID.randomUUID().toString();
            long owner = access.actor();
            Work work;
            if (request.offline()) {
                String id = store.create(request,schema,access.name(request),owner,operators.resolve(),lease);
                work = new Work(id,owner,lease,new TestRunStore.Snapshot(request,schema),0);
            } else {
                var task = claim(command,request,schema,lease);
                work = new Work(task.id(),owner,lease,task.snapshot(),0);
            }
            return dispatch(work,ticket,command);
        }
    }

    Map<String,Object> resume(String id, TestRunController.Resume command) {
        if (!command.confirmed() || command.traceId()==null || command.traceId().isBlank() || command.attemptNo()==null) {
            throw new IllegalArgumentException("请选择中断的原订单并确认恢复");
        }
        var task = store.load(id);
        access.owner(task);
        var request = task.snapshot().request();
        if (request.offline()) throw new IllegalArgumentException("离线测试请重新执行");
        if (!"INTERRUPTED".equals(task.status()) || task.leaseOwner()==null) {
            throw new IllegalArgumentException("当前测试未中断或没有可恢复的订单");
        }
        var selected = store.results(id).stream().filter(row -> command.traceId().equals(row.traceId()))
                .findFirst().orElseThrow(() -> new IllegalArgumentException("追踪号不属于本次测试"));
        var state = recoveryInfo(task,selected);
        if (!state.canResume() || selected.attempt()!=command.attemptNo()) {
            throw new IllegalArgumentException("订单已执行、状态已变化或不可安全恢复，请刷新并核对结果");
        }
        try (var ticket = queues.reserve(request)) {
            var current = access.resolve(request);
            var schema = validate(current);
            if (!task.requestDigest().equals(TestRunCodec.digest(current))
                    || !task.targetDigest().equals(TestRunCodec.identity(schema))) {
                throw new IllegalArgumentException("原审批输入、版本或依赖已变化，不能按原订单恢复");
            }
            String lease = UUID.randomUUID().toString();
            store.reclaim(task,access.actor(),lease);
            var work = new Work(task.id(),task.owner(),lease,task.snapshot(),selected.number());
            var original = new TestRunController.Execute(request,id,true,request.expectationJson(),
                    request.expectedResponseJson(),request.scenarioId());
            return dispatch(work,ticket,original);
        }
    }

    private record Work(String id, long owner, String lease, TestRunStore.Snapshot snapshot, int resumeRow) {}

    private Map<String,Object> dispatch(Work work, TestRunQueues.Ticket ticket, TestRunController.Execute command) {
        var request = work.snapshot().request();
        var heartbeat = leases.start(work.id(),work.lease());
        Runnable discarded = () -> {
            heartbeat.cancel(false);
            interrupt(work,null);
        };
        try {
            if (!request.batch()) {
                try {
                    return ticket.call(() -> single(work,request,work.snapshot().schema(),command,
                            store.results(work.id()).get(0)));
                } finally {
                    heartbeat.cancel(false);
                }
            }
            ticket.execute(ServiceTrace.wrap(() -> {
                try { batch(work); }
                finally { heartbeat.cancel(false); }
            }),discarded);
            return Map.of("id",work.id(),"status","RUNNING","rowCount",request.rows().size(),
                    "batch",true,"mode",request.mode(),"targetType",request.targetType());
        } catch (RejectedExecutionException busy) {
            discarded.run();
            throw new IllegalArgumentException("测试队列暂不可用，请在测试记录中查看状态");
        } catch (RuntimeException failure) {
            discarded.run();
            throw failure;
        }
    }

    private void interrupt(Work work, BatchTraceSummary summary) {
        boolean offline = work.snapshot().request().offline();
        ServiceTrace.event("order", "ERROR", "stage", "RUN_INTERRUPTED", "task_id", work.id(),
                "project_id", work.snapshot().request().projectId(), "execution_status", offline ? "FAILED" : "INTERRUPTED");
        store.finish(work.id(),work.lease(),offline ? "FAILED" : "INTERRUPTED",
                offline ? "离线测试已中断，请重新执行" : "生产测试已中断，请在测试记录中按原追踪号核实并恢复",
                summary==null ? null : summary.snapshot());
    }

    private Map<String,Object> single(Work work, TestRunRequest request, RuleTestSchema schema,
                                     TestRunController.Execute command,TestRunStore.Row row) {
        var view = new LinkedHashMap<String,Object>();
        var response = request.offline() ? engine.single(request,schema,command,view)
                : production(work,row,() -> engine.single(request,schema,command,view));
        RuleResult result = response.execution();
        String status = "COMPLETED";
        if (work!=null) {
            if (retryable(result)) status = "INTERRUPTED";
            store.finish(work.id(),work.lease(),status,null,null);
            view.putAll(detail(work.id()));
        }
        view.put("id",work==null ? null : work.id());
        view.put("status",status);
        view.put("mode",request.mode());
        view.put("batch",false);
        view.put("results",List.of(result));
        view.put("validation",response.validation());
        view.put("reportId",response.reportId());
        view.put("responseJson",response.responseJson());
        if (work==null) view.put("summary",summary(1,List.of(result)));
        return view;
    }

    /** 结果未知与确定失败分开；只有明确可恢复的状态会重新进入执行器。 */
    private static boolean retryable(RuleResult result) {
        return !result.isSuccess() && switch (Objects.toString(result.getExecutionStatus(),"")) {
            case "FAILED_RETRYABLE","WAITING_EXTERNAL","THROTTLED","INTERRUPTED","IN_PROGRESS" -> true;
            default -> false;
        };
    }

    private ApiScenarioExecutionResponse production(Work work, TestRunStore.Row row,
            java.util.function.Supplier<ApiScenarioExecutionResponse> operation) {
        store.startRow(work.id(),work.lease(),row);
        ServiceTrace.lifecycle(row.attempt() > 0 ? "RESUME_REQUESTED" : "START", row.traceId(),
                work.snapshot().request().projectId(), row.attempt()+1, "RUNNING");
        ApiScenarioExecutionResponse response;
        try {
            response = recovery.execute(row.traceId(),work.snapshot().request(),row.number(),work.id(),
                    work.lease(),row.attempt()+1,operation);
        } catch (FieldValidationException invalid) {
            RuleResult result = new RuleResult();
            result.setTraceId(row.traceId());
            result.setErrorMessage(invalid.getMessage());
            result.setExecutionStatus("FAILED_FINAL");
            store.saveProduction(work.id(),work.lease(),row,result,"FAILED_FINAL",work.snapshot().request().batch());
            ServiceTrace.lifecycle("FINISHED", row.traceId(), work.snapshot().request().projectId(), row.attempt()+1, "FAILED_FINAL");
            if (!work.snapshot().request().batch()) {
                store.finish(work.id(),work.lease(),"FAILED",invalid.getMessage(),null);
                throw invalid;
            }
            return new ApiScenarioExecutionResponse(result,null,null);
        }
        var result = response.execution();
        if (!row.traceId().equals(result.getTraceId())) throw new IllegalStateException("生产测试执行追踪号不匹配");
        String state = result.isSuccess() ? "SUCCEEDED" : retryable(result)
                ? ("WAITING_EXTERNAL".equals(result.getExecutionStatus()) ? "WAITING_EXTERNAL" : "FAILED_RETRYABLE")
                : "UNKNOWN".equals(result.getExecutionStatus()) ? "UNKNOWN" : "FAILED_FINAL";
        store.saveProduction(work.id(),work.lease(),row,result,state,work.snapshot().request().batch());
        ServiceTrace.lifecycle("FINISHED", row.traceId(), work.snapshot().request().projectId(), row.attempt()+1, state);
        return response;
    }

    /** 恢复一笔时其余已经派发的行只读断点，不回放取数，不再次计费。 */
    private void batch(Work work) {
        var request = work.snapshot().request();
        var schema = work.snapshot().schema();
        var summary = new BatchTraceSummary();
        try {
            List<TestRunStore.Row> orders = request.offline() ? List.of() :
                    projects.withRecordedReviewer(work.owner(),() -> store.results(work.id()));
            if (!request.offline() && orders.size()!=request.rows().size()) {
                throw new IllegalStateException("生产测试追踪号登记不完整");
            }
            boolean interrupted = false;
            for (int i=0; i<request.rows().size(); i++) {
                if (Thread.currentThread().isInterrupted()) throw new IllegalStateException("服务停止");
                final int index = i;
                var result = projects.withRecordedReviewer(work.owner(),() -> {
                    access.resolve(request);
                    access.require(request,"edit");
                    if (!request.offline()) access.require(request,"submit");
                    if (!store.running(work.id(),work.owner(),work.lease())) return null;
                    var row = request.rows().get(index);
                    if (request.offline()) return offlineRow(work,index,row);
                    var order = orders.get(index);
                    if (!order.pending() && order.number()!=work.resumeRow()) {
                        // 进程可能在发送后、行结果落库前退出。不能把未确认的外数请求当成待重试行。
                        if ("RUNNING".equals(order.state()) && isUnknown(recovery.status(work.id(),order.number(),order.traceId()))) {
                            store.retainUnknown(work.id(),work.lease(),order,UNKNOWN_RECEIPT);
                            return order.result();
                        }
                        // 另一行即便已有成功断点，也需要按其追踪号完成结果交接，不能默认为已写回。
                        if (order.unfinished() || "UNKNOWN".equals(order.state())) {
                            order.result().setExecutionStatus(order.state());
                            return order.result();
                        }
                        var previous = recovery.completed(work.id(),order.number(),order.traceId());
                        return previous==null ? order.result() : previous;
                    }
                    return production(work,order,() -> engine.execute(request,schema,row,null)).execution();
                });
                if (result == null) {
                    store.finish(work.id(),work.lease(),"CANCELLED",null,summary.snapshot());
                    return;
                }
                if (!request.offline() && !result.isSuccess() && (retryable(result) ||
                        "RUNNING".equals(result.getExecutionStatus()) || "UNKNOWN".equals(result.getExecutionStatus()))) {
                    // 未交接的行只进入明细，恢复后依据最终回执重建整批汇总。
                    if (!"UNKNOWN".equals(result.getExecutionStatus())) interrupted = true;
                    continue;
                }
                String type = request.experiment() ? "EXPERIMENT" : schema.getExecutionIdentity().getModelType();
                summary.accept(result,type,schema.getModelJson(),request.rows().get(i));
                result.setTraces(null);
            }
            store.finish(work.id(),work.lease(),interrupted ? "INTERRUPTED" : "COMPLETED",
                    interrupted ? "部分订单未完成，请按追踪号查看可恢复的订单" : null,summary.snapshot());
        } catch (RuntimeException error) {
            interrupt(work,summary);
        }
    }

    private RuleResult offlineRow(Work work,int index,Map<String,Object> row) {
        var request = work.snapshot().request();
        var schema = work.snapshot().schema();
        var started = LocalDateTime.now();
        RuleResult result = evaluateOfflineRow(request,schema,row);
        store.saveOffline(work.id(),index+1,started,result);
        return result;
    }

    private RuleResult evaluateOfflineRow(TestRunRequest request, RuleTestSchema schema, Map<String,Object> row) {
        RuleResult result;
        try {
            if (!request.experiment()) {
                List<Object> frames = new ArrayList<>();
                result = OfflineTestExecutor.withBatchTrace(frames::add,
                        () -> engine.execute(request,schema,row,null).execution());
                result.setTraces(frames);
            } else {
                result = engine.execute(request,schema,row,null).execution();
            }
        } catch (IllegalArgumentException | FieldValidationException invalid) {
            result = new RuleResult();
            result.setErrorMessage(invalid.getMessage());
            result.setTraceId((String) row.get("trace_id"));
        }
        return result;
    }

    Map<String,Object> trace(String id,int number) {
        var task = store.load(id);
        access.owner(task);
        var request = access.resolve(task.snapshot().request());
        if (!request.batch() || number < 1 || number > request.rows().size()) {
            throw new IllegalArgumentException("批量测试行号无效");
        }
        String json = store.trace(id,number);
        return Map.of("rowNo",number,"traceInfo",json==null ? "" : json);
    }

    /** 客户端只提供变更行。其余输入、版本、执行结果和追踪均以原任务为准。 */
    Map<String,Object> changeRow(String id,int number,TestRunController.RowChange change) {
        var task = store.load(id);
        access.owner(task);
        var original = access.resolve(task.snapshot().request());
        if (!original.batch() || !original.offline() || !"COMPLETED".equals(task.status())) {
            throw new IllegalArgumentException("只可修改已完成的离线批次，生产调用需重新审批");
        }
        var rows = new ArrayList<>(original.rows());
        boolean append = "ADD".equals(change.action());
        boolean remove = "REMOVE".equals(change.action());
        if (number < 1 || (append ? number != rows.size()+1 : number > rows.size())
                || (!append && !remove && !"EDIT".equals(change.action()))
                || remove != (change.input()==null)) {
            throw new IllegalArgumentException("请核对批量测试行号和操作");
        }
        if (remove) rows.remove(number-1);
        else if (append) rows.add(change.input());
        else rows.set(number-1,change.input());
        var request = new TestRunRequest(original.targetType(),original.targetId(),original.projectId(),
                original.executionSource(),original.versionId(),"OFFLINE",true,rows,null);
        try (var ticket = queues.reserve(request)) {
            String next = ticket.call(() -> {
                var current = access.resolve(request);
                var schema = validate(current);
                if (!task.targetDigest().equals(TestRunCodec.identity(schema))) {
                    throw new IllegalArgumentException("规则版本、字段或依赖已变化，请重新执行整批测试");
                }
                var started = LocalDateTime.now();
                var changed = remove ? null : evaluateOfflineRow(current,schema,rows.get(number-1));
                var summary = new BatchTraceSummary();
                String type = current.experiment() ? "EXPERIMENT" : schema.getExecutionIdentity().getModelType();
                store.visitOfflineRows(id,original.rows().size(),(rowNo,saved) -> {
                    if (rowNo == number) {
                        if (!remove) summary.accept(changed,type,schema.getModelJson(),change.input());
                    } else summary.accept(saved,type,schema.getModelJson(),original.rows().get(rowNo-1));
                });
                if (append) summary.accept(changed,type,schema.getModelJson(),change.input());
                return store.revised(task,current,number,changed,started,summary.snapshot());
            });
            return detail(next);
        }
    }

    record RecoveryInfo(int rowNo,String traceId,String status,boolean canResume,String reason,int attemptNo) {}

    private static boolean isUnknown(String status) {
        return "UNKNOWN".equals(status) || "OUTCOME_UNKNOWN".equals(status);
    }

    private RecoveryInfo recoveryInfo(TestRunStore.Task task,TestRunStore.Row row) {
        boolean interrupted = "INTERRUPTED".equals(task.status());
        String status = row.state();
        boolean allowed = interrupted && row.unfinished();
        String reason = switch (status) {
            case "SUCCEEDED" -> "已成功，不重复执行";
            case "FAILED_FINAL" -> "执行已终止，不可恢复";
            case "UNKNOWN" -> UNKNOWN_RECEIPT;
            case "QUEUED" -> "尚未派发";
            case "RUNNING" -> "执行中";
            case "FINAL" -> "历史任务未保存恢复断点";
            default -> "等待处理";
        };
        if ("CANCELLED".equals(task.status()) && row.unfinished()) {
            status = "CANCELLED";
            reason = "已取消，不能恢复";
        } else if (allowed && !row.pending()) {
            String checkpoint = "RUNNING".equals(status) ? recovery.status(task.id(),row.number(),row.traceId()) : status;
            if (isUnknown(checkpoint)) {
                allowed = false;
                status = "UNKNOWN";
                reason = UNKNOWN_RECEIPT;
            } else if ("IN_PROGRESS".equals(checkpoint)) {
                allowed = false;
                status = "RUNNING";
                reason = "原订单仍在执行";
            } else if ("SUCCEEDED".equals(checkpoint) || "FAILED_FINAL".equals(checkpoint)) {
                status = "INTERRUPTED";
                reason = "已有终态回执，仅补齐结果，不再执行原单";
            } else {
                if ("RUNNING".equals(status)) status = "INTERRUPTED";
                reason = "WAITING_EXTERNAL".equals(checkpoint) ? "按原外数任务继续查询" : "按原审批快照继续执行";
            }
        }
        return new RecoveryInfo(row.number(),row.traceId(),status,allowed,reason,row.attempt());
    }

    private static Map<String,Integer> summary(int total,List<RuleResult> results) {
        int success=(int)results.stream().filter(RuleResult::isSuccess).count();
        return Map.of("total",total,"success",success,"failed",results.size()-success,"completed",results.size(),
                "remaining",total-results.size());
    }

    /** 与 results 按位置一一对应。业务输入仍取原始行号，未派发行的登记时间不能当作执行时间。 */
    record RowMeta(int rowNo, String startedAt, String status) {}

    private static RowMeta metadata(TestRunStore.Row row, String status, boolean offline) {
        boolean started = offline || row.attempt() > 0 || "FINAL".equals(row.state());
        if (offline || "FINAL".equals(status)) {
            status = row.result().isSuccess() ? "SUCCEEDED" :
                    "NO_ROUTE".equals(row.result().getExecutionStatus()) ? "NO_ROUTE" : "FAILED_FINAL";
        }
        return new RowMeta(row.number(),started && row.time()!=null ? row.time().toString() : null,status);
    }

    Map<String,Object> detail(String id) {
        var task = store.load(id);
        var request = task.snapshot().request();
        if (task.owner()!=access.actor()) access.reviewer(request);
        else access.resolve(request);
        var header = task.header();
        header.put("request",request);
        header.put("schema",task.snapshot().schema());
        if (task.owner()==access.actor()) {
            var rows = store.results(id);
            List<RecoveryInfo> info = List.of();
            if (!request.offline() && !rows.isEmpty()) {
                info = rows.stream().map(row -> recoveryInfo(task,row)).toList();
                header.put("recoveries",info);
                boolean canResume = info.stream().anyMatch(RecoveryInfo::canResume);
                header.put("canResume",canResume);
                if (info.stream().anyMatch(item -> isUnknown(item.status()))) {
                    header.put("hasUnknown",true);
                    if ("INTERRUPTED".equals(task.status()) && !canResume) {
                        header.put("error",UNKNOWN_RECEIPT);
                    }
                }
                for (int i=0; i<rows.size(); i++) {
                    var row = rows.get(i);
                    if (row.unfinished()) row.result().setExecutionStatus(info.get(i).status());
                    if (request.batch() && (row.unfinished() || "UNKNOWN".equals(row.state()))) {
                        row.result().setResult(null);
                    }
                }
            }
            header.put("results",rows.stream().map(TestRunStore.Row::result).toList());
            var done = rows.stream().filter(row -> !row.unfinished() && !"UNKNOWN".equals(row.state()))
                    .map(TestRunStore.Row::result).toList();
            header.put("summary",summary(request.rows().size(),done));
            if (request.batch()) {
                List<RowMeta> meta = new ArrayList<>();
                for (int i=0; i<rows.size(); i++) {
                    meta.add(metadata(rows.get(i),request.offline() ? null : info.get(i).status(),request.offline()));
                }
                header.put("rowMeta",meta);
                header.put("traceSummary",store.summary(id,task.owner()));
            }
        }
        return header;
    }

    byte[] download(String id) {
        var task = store.load(id);
        access.owner(task);
        var request = task.snapshot().request();
        if (!request.batch() || !Set.of("COMPLETED","CANCELLED","FAILED","INTERRUPTED").contains(task.status())) {
            throw new IllegalArgumentException("仅可下载已结束的批量任务");
        }
        var rows = new ArrayList<Map<String,Object>>();
        var results = new ArrayList<RuleResult>();
        for (var row: request.rows()) {
            rows.add(new LinkedHashMap<>(row));
            RuleResult skipped = new RuleResult();
            boolean cancelled = "CANCELLED".equals(task.status());
            skipped.setExecutionStatus(cancelled ? "CANCELLED" : "QUEUED");
            skipped.setErrorMessage(cancelled ? "已取消，未执行" : "尚未执行");
            results.add(skipped);
        }
        for (var saved:store.results(id)) {
            int index = saved.number()-1;
            var recoveryState = request.offline() ? null : recoveryInfo(task,saved);
            var meta = metadata(saved,recoveryState == null ? null : recoveryState.status(),request.offline());
            var result = saved.result();
            result.setExecutionStatus(meta.status());
            if (recoveryState != null && (saved.unfinished() || "UNKNOWN".equals(saved.state()))) {
                result.setResult(null);
                if (saved.unfinished() || result.getErrorMessage()==null) result.setErrorMessage(recoveryState.reason());
            }
            results.set(index,result);
            if (!request.offline()) {
                rows.get(index).put("trace_id",result.getTraceId());
                rows.get(index).put("create_time",meta.startedAt());
            }
        }
        return data.workbook(new TestRunRequest(request.targetType(),request.targetId(),request.projectId(),
                request.executionSource(),request.versionId(),request.mode(),true,rows,request.fileDigest()),results,task.snapshot().schema());
    }
}
