package com.hengshucredit.rule.server.ruletest;

import com.hengshucredit.rule.model.ApiResponse;
import com.hengshucredit.rule.model.dto.RuleTestSchema;
import com.hengshucredit.rule.server.ai.AiController;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import com.hengshucredit.rule.server.security.RequirePermission;
import com.hengshucredit.rule.server.service.ModelFileStore;
import com.hengshucredit.rule.server.service.RuleExecutionLogService;
import com.hengshucredit.rule.server.service.RuleRuntimeCallLogService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;
import java.util.*;

/** 助手仅在原测试服务之上增加联调条件。执行权、一次性审批及订单归属始终由原服务裁决。 */
@RestController
@RequestMapping("/api/rule/ai/tests")
@RequirePermission(AiController.USE)
@RequiredArgsConstructor
public class AiTestRuns {
    private final ConsoleProjectAccess projects;
    private final TestRunAccess access;
    private final TestRunStore store;
    private final TestRunDataService data;
    private final TestRunService runs;
    private final RuleExecutionLogService logs;
    private final RuleRuntimeCallLogService calls;

    public record Replay(long id, LocalDateTime createTime, TestRunRequest target) {}
    public record Trial(UUID offlineRunId, int rowNo, Map<String,Object> params, UUID approvalId, boolean confirmed) {}

    public RuleTestSchema offlineSchema(TestRunRequest target) {
        if (target == null || !target.offline()) throw new IllegalArgumentException("仅允许离线读取");
        return data.schema(access.resolve(target));
    }

    /** 不将订单原始值交给模型再拼回请求。历史缺失与脱敏沿用工作区的还原规则。 */
    @PostMapping("/replay")
    public ApiResponse<Map<String,Object>> replay(@RequestBody Replay command) {
        var target = command.target();
        if (target == null || !target.offline() || target.experiment() || target.projectId() == null
                || command.createTime() == null || command.id() <= 0)
            throw new IllegalArgumentException("请指定项目、规则、日志主键及创建时间");
        var request = access.resolve(target);
        access.require(request,"edit");
        projects.requirePermission("log:view",request.projectId());
        var log = logs.detail(command.id(),command.createTime());
        if (log == null || !request.targetId().equals(log.getRootRuleId())
                || !request.projectId().equals(log.getExecutionProjectId())
                || log.getStartedAt() == null || log.getTraceId() == null || log.getTraceId().isBlank())
            throw new IllegalArgumentException("历史订单不可见或与目标不一致");
        var schema = data.schema(request);
        var row = TestRunHistory.restore(schema,log,calls.sourceLogsByRootTraceId(log.getTraceId(),request.projectId()));
        var replay = new TestRunRequest("RULE",request.targetId(),request.projectId(),request.executionSource(),
                null,"OFFLINE",true,List.of(row),null);
        var result = new LinkedHashMap<>(runs.execute(new TestRunController.Execute(replay,null,false,null,null,null)));
        result.put("sourceLogId",Long.toString(command.id()));
        result.put("sourceRevisionId",Objects.toString(log.getRevisionId(),""));
        result.put("replayNotice","按所选版本离线回放，历史来源缺失或已脱敏时不能证明与原单一致");
        return ApiResponse.ok(result);
    }

    @PostMapping("/submit")
    public ApiResponse<Map<String,Object>> submit(@RequestBody Trial command) {
        if (command.approvalId() != null) throw new IllegalArgumentException("申请时不能带入既有审批");
        return ApiResponse.ok(ModelFileStore.localOnly(() -> runs.submit(verified(command),true)));
    }

    @PostMapping("/execute")
    public ApiResponse<Map<String,Object>> execute(@RequestBody Trial command) {
        if (command.approvalId() == null) throw new IllegalArgumentException("请选择已批准的单笔测试");
        String id = command.approvalId().toString();
        var approved = store.load(id);
        access.owner(approved);
        if (!"APPROVED".equals(approved.status())) throw new IllegalArgumentException("尚未批准或授权已使用，请核对原单");
        var request = ModelFileStore.localOnly(() -> verified(command));
        if (!approved.requestDigest().equals(TestRunCodec.digest(request)))
            throw new IllegalArgumentException("审批与离线样本不匹配");
        // TestRunService.claim 会在外呼前再次校验请求、目标、依赖并原子领取。
        return ApiResponse.ok(runs.execute(new TestRunController.Execute(request,id,true,null,null,null)));
    }

    private TestRunRequest verified(Trial command) {
        if (!command.confirmed() || command.offlineRunId() == null)
            throw new IllegalArgumentException("请确认离线批次和行号");
        var task = store.load(command.offlineRunId().toString());
        access.owner(task);
        var offline = access.resolve(task.snapshot().request());
        access.require(offline,"edit");
        access.require(offline,"submit");
        if (!offline.offline() || !offline.batch() || !"COMPLETED".equals(task.status())
                || command.rowNo() < 1 || command.rowNo() > offline.rows().size())
            throw new IllegalArgumentException("请先完成本人离线批量测试并选择一行");
        var results = store.results(task.id());
        if (results.size() != offline.rows().size() || results.stream().anyMatch(row -> !row.result().isSuccess()))
            throw new IllegalArgumentException("离线批次有失败或未完成的订单，请先复核并修正");
        var schema = data.schema(offline);
        if (!task.targetDigest().equals(TestRunCodec.identity(schema)))
            throw new IllegalArgumentException("版本、依赖或字段已变化，请重新离线测试");
        // 以冻结原行生成生产入参，不能让模型从摘要、展示文本或脱敏值重建业务数值。
        var target = new TestRunRequest(offline.targetType(),offline.targetId(),offline.projectId(),
                offline.executionSource(),offline.versionId(),"PRODUCTION",false,List.of(Map.of()),null);
        var live = data.schema(target);
        if (!Objects.equals(schema.getExecutionIdentity(),live.getExecutionIdentity()))
            throw new IllegalArgumentException("离线和生产执行身份不同");
        var expected = businessInput(offline.rows().get(command.rowNo()-1),schema,live);
        if (command.params()!=null && !TestRunCodec.digest(expected).equals(TestRunCodec.digest(command.params())))
            throw new IllegalArgumentException("业务入参与离线样本不符，变更参数后请先离线验证");
        var request = new TestRunRequest(target.targetType(),target.targetId(),target.projectId(),
                target.executionSource(),target.versionId(),"PRODUCTION",false,List.of(expected),null);
        data.validate(request,live);
        return request;
    }

    /** 保留缺失、显式 null、空父对象和原始字段名，剔除系统字段与离线注入值。 */
    static Map<String,Object> businessInput(Map<String,Object> row, RuleTestSchema offline, RuleTestSchema live) {
        var paths = new HashSet<String>();
        live.getInputs().forEach(field -> paths.add(field.getScriptName()));
        var excluded = new HashSet<String>(List.of("create_time","trace_id","__route_random"));
        offline.getInputs().forEach(field -> {
            if (!paths.contains(field.getScriptName())) excluded.add(field.getScriptName());
        });
        live.getRuntimeNodes().forEach(field -> excluded.add(field.getScriptName()));
        return withoutSources(row,"",excluded);
    }

    private static Map<String,Object> withoutSources(Map<?,?> row, String parent, Set<String> excluded) {
        var copy = new LinkedHashMap<String,Object>();
        row.forEach((key,value) -> {
            String path = parent + key;
            if (excluded.contains(path)) return;
            if (value instanceof Map<?,?> nested) {
                var next = withoutSources(nested,path+".",excluded);
                if (!next.isEmpty() || nested.isEmpty()) copy.put(key.toString(),next);
            } else copy.put(key.toString(),value);
        });
        return copy;
    }
}
