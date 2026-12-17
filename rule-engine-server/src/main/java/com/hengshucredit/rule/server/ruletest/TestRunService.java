package com.hengshucredit.rule.server.ruletest;

import com.hengshucredit.rule.model.dto.RuleResult;
import com.hengshucredit.rule.model.dto.RuleTestSchema;
import com.hengshucredit.rule.server.security.ConsoleAccessDeniedException;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import com.hengshucredit.rule.server.service.ConsoleOperatorResolver;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.*;

/** 测试任务生命周期。批准和执行是独立操作，领取前后都不能转用另一份输入。 */
@Service
@RequiredArgsConstructor
class TestRunService {
    private final TestRunStore store;
    private final TestRunAccess access;
    private final TestRunDataService data;
    private final TestRunEngine engine;
    private final ConsoleProjectAccess projects;
    private final ConsoleOperatorResolver operators;
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(2,2,30,TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(20), task -> {
                Thread thread = new Thread(task,"console-rule-test");
                thread.setDaemon(true);
                return thread;
            });

    @PreDestroy
    void close() { workers.shutdownNow(); }

    private RuleTestSchema validate(TestRunRequest request) {
        access.require(request,"edit");
        if (!request.offline()) access.require(request,"submit");
        var schema = data.schema(request);
        data.validate(request,schema);
        return schema;
    }

    Map<String,Object> submit(TestRunRequest input, boolean confirmed) {
        if (!confirmed || input==null || input.offline()) throw new IllegalArgumentException("请确认提交生产测试审批");
        var request = access.resolve(input);
        var schema = validate(request);
        return detail(store.create(request,schema,access.name(request),access.actor(),operators.resolve()));
    }

    Map<String,Object> list(boolean review,int page,int size,Long projectId) {
        long owner = access.actor();
        if (review && (!projects.current().can("approval:approve") || !projects.current().can("approval:view"))) {
            throw new ConsoleAccessDeniedException("没有审批处理权限");
        }
        if (projectId!=null) projects.requireProject(projectId);
        return store.list(owner,review,Math.max(1,page),Math.min(100,Math.max(1,size)),projectId);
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
    private TestRunStore.Task claim(TestRunController.Execute command,TestRunRequest request,RuleTestSchema schema) {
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
        store.claim(task,access.actor());
        return task;
    }

    Map<String,Object> execute(TestRunController.Execute command) {
        TestRunRequest request = access.resolve(command.request());
        if (!request.offline() && (!command.confirmed() || command.approvalId()==null || command.approvalId().isBlank())) {
            throw new IllegalArgumentException("请先完成生产测试审批并再次确认执行");
        }
        if (request.offline() && command.approvalId()!=null && !command.approvalId().isBlank()) {
            throw new IllegalArgumentException("离线请求不能携带生产授权");
        }
        RuleTestSchema schema = validate(request);
        if (request.offline() && !request.batch()) return single(request,schema,command,null);
        String id;
        if (request.offline()) {
            id = store.create(request,schema,access.name(request),access.actor(),operators.resolve());
        } else {
            var task = claim(command,request,schema);
            id = task.id();
            // 只执行审核时保存的快照，不从确认请求中透传未审批字段。
            request = task.snapshot().request();
            schema = task.snapshot().schema();
        }
        try {
            if (!request.batch()) return single(request,schema,command,id);
            var work = new TestRunStore.Snapshot(request,schema);
            long owner = access.actor();
            workers.execute(() -> batch(id,owner,work));
            return Map.of("id",id,"status","RUNNING","rowCount",request.rows().size());
        } catch (RejectedExecutionException busy) {
            store.finish(id,"FAILED","批量测试队列已满");
            throw new IllegalArgumentException("批量测试队列已满，请稍后重新申请");
        } catch (RuntimeException failure) {
            store.finish(id,"FAILED","本次测试未完成，请核对输入和执行记录");
            throw failure;
        }
    }

    private Map<String,Object> single(TestRunRequest request,RuleTestSchema schema,
                                      TestRunController.Execute command,String id) {
        LocalDateTime time = LocalDateTime.now();
        var view = new LinkedHashMap<String,Object>();
        var response = engine.single(request,schema,command,view);
        RuleResult result = response.execution();
        if (id!=null) {
            store.save(id,1,time,result);
            store.finish(id,"COMPLETED",null);
        }
        view.put("id",id);
        view.put("status","COMPLETED");
        view.put("mode",request.mode());
        view.put("batch",false);
        view.put("results",List.of(result));
        view.put("validation",response.validation());
        view.put("reportId",response.reportId());
        view.put("responseJson",response.responseJson());
        view.put("summary",summary(1,List.of(result)));
        return view;
    }

    /** 每行只派发一次，取消只阻止未执行行。重新领取已审批批次可能重复扣费，因此异常后禁止自动重放。 */
    private void batch(String id,long owner,TestRunStore.Snapshot work) {
        var request = work.request();
        BatchTraceSummary summary = new BatchTraceSummary();
        try {
            for (int i=0; i<request.rows().size(); i++) {
                if (Thread.currentThread().isInterrupted()) throw new IllegalStateException("服务停止");
                final int index = i;
                Boolean running = projects.withRecordedReviewer(owner, () -> {
                    access.resolve(request);
                    access.require(request,"edit");
                    if (!request.offline()) access.require(request,"submit");
                    if (!store.running(id,owner)) return false;
                    var row = request.rows().get(index);
                    LocalDateTime started = LocalDateTime.now();
                    RuleResult result;
                    try {
                        if (request.offline() && !request.experiment()) {
                            List<Object> frames = new ArrayList<>();
                            result = OfflineTestExecutor.withBatchTrace(frames::add,
                                    () -> engine.execute(request,work.schema(),row,null).execution());
                            result.setTraces(frames);
                        } else {
                            result = engine.execute(request,work.schema(),row,null).execution();
                        }
                    } catch (ConsoleAccessDeniedException denied) {
                        throw denied;
                    } catch (IllegalArgumentException | com.hengshucredit.rule.server.service.FieldValidationException invalid) {
                        result = new RuleResult();
                        result.setErrorMessage(invalid.getMessage());
                        if (request.offline()) result.setTraceId((String) row.get("trace_id"));
                    }
                    String type = request.experiment() ? "EXPERIMENT" : work.schema().getExecutionIdentity().getModelType();
                    summary.accept(result,type,work.schema().getModelJson(),row);
                    result.setTraces(null);
                    store.save(id,index+1,started,result);
                    return true;
                });
                if (!running) {
                    store.saveSummary(id,owner,summary.snapshot());
                    return;
                }
            }
            store.saveSummary(id,owner,summary.snapshot());
            store.finish(id,"COMPLETED",null);
        } catch (RuntimeException error) {
            store.finish(id,"FAILED",error instanceof ConsoleAccessDeniedException ? "执行权限已变更，未继续执行" :
                    "任务中断，请检查测试版本或服务状态。已提交的调用不会自动重试");
            store.saveSummary(id,owner,summary.snapshot());
        }
    }

    private static Map<String,Integer> summary(int total,List<RuleResult> results) {
        int success=(int)results.stream().filter(RuleResult::isSuccess).count();
        return Map.of("total",total,"success",success,"failed",results.size()-success,"completed",results.size());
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
            var results = store.results(id).stream().map(TestRunStore.Row::result).toList();
            header.put("results",results);
            header.put("summary",summary(request.rows().size(),results));
            if (request.batch()) header.put("traceSummary",store.summary(id,task.owner()));
        }
        return header;
    }

    byte[] download(String id) {
        var task = store.load(id);
        access.owner(task);
        var request = task.snapshot().request();
        if (!request.batch() || !Set.of("COMPLETED","CANCELLED","FAILED").contains(task.status())) {
            throw new IllegalArgumentException("仅可下载已结束的批量任务");
        }
        var rows = new ArrayList<Map<String,Object>>();
        var results = new ArrayList<RuleResult>();
        for (var row: request.rows()) {
            rows.add(new LinkedHashMap<>(row));
            RuleResult skipped = new RuleResult();
            skipped.setErrorMessage("未执行");
            results.add(skipped);
        }
        for (var saved:store.results(id)) {
            int index = saved.number()-1;
            results.set(index,saved.result());
            if (!request.offline()) {
                rows.get(index).put("trace_id",saved.result().getTraceId());
                rows.get(index).put("create_time",saved.time().toString());
            }
        }
        return data.workbook(new TestRunRequest(request.targetType(),request.targetId(),request.projectId(),
                request.executionSource(),request.versionId(),request.mode(),true,rows,request.fileDigest()),results,task.snapshot().schema());
    }
}
