package com.hengshucredit.rule.server.service;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.hengshucredit.rule.model.dto.RuleResult;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import com.hengshucredit.rule.core.engine.RequestContext;
import com.hengshucredit.rule.core.engine.RuntimeContextBridge;
import com.hengshucredit.rule.server.artifact.ArtifactRuntimeSnapshotService;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;
import java.util.Map;

/** 为一次规则执行绑定外数读取和名单变更回调，按最终执行状态处理待写入动作。 */
@Service
public class RuleActionRuntimeService {
    @Resource private ExternalApiConsumerService externalApis;
    @Resource private VariableSourceResolver variables;
    @Resource private AsyncListActionService listActions;

    /**
     * 在当前运行环境绑定外数读取回调，调用时先解析制品绑定再按返回路径取值。
     *
     * @param projectId 当前业务所属项目主键
     * @param values 执行上下文当前的字段取值
     * @param options 本次执行的变量解析选项与调用缓存
     * @param snapshot 本次制品快照，导入制品可含显式资源绑定
     * @return 调用方应在本次执行结束时关闭的取值作用域
     */
    public RequestContext.ExternalValueScope bindExternalValues(Long projectId, Map<String, Object> values,
            VariableResolveOptions options, ArtifactRuntimeSnapshotService.RuntimeSnapshot snapshot) {
        return RuntimeContextBridge.bindExternalValueResolver((apiId, path) -> {
            Long effectiveId = bound(snapshot, "EXTERNAL_API", apiId);
            variables.resolveApiDependencies(projectId, Map.of("apiConfigId", effectiveId), values, options);
            var response = externalApis.resolve(projectId, effectiveId, Map.of(), values, options, "DIRECT_EXTERNAL_API:" + effectiveId);
            ExternalApiConsumerService.recordStatus(response, options, "EXTERNAL_API", apiId);
            return ExternalApiConsumerService.selectRuleValue(response, path);
        });
    }

    /**
     * 为当前执行安装名单写入回调，解析动作配置后将任务交给本次调用缓存。
     *
     * @param projectId 当前业务所属项目主键
     * @param options 本次执行的变量解析选项与调用缓存
     * @param snapshot 本次制品快照，导入制品可含显式资源绑定
     * @return 需要随规则调用结束而关闭的名单写入作用域
     */
    public RequestContext.ListWriteScope bindListWrites(Long projectId, VariableResolveOptions options,
            ArtifactRuntimeSnapshotService.RuntimeSnapshot snapshot) {
        return RuntimeContextBridge.currentContext().bindListWriteResolver((configJson, values) -> {
            try {
                var result = prepareListWrite(projectId, options, snapshot, configJson, values);
                trace(result);
                return result;
            } catch (RuntimeException error) {
                trace(Map.of("status", "REJECTED", "error", String.valueOf(error.getMessage())));
                throw error;
            }
        });
    }

    /**
     * 根据根规则身份和字段值准备名单任务，离线回溯与试算模式按策略跳过实际提交。
     *
     * @param projectId 当前业务所属项目主键
     * @param options 本次执行的变量解析选项与调用缓存
     * @param snapshot 本次制品快照，导入制品可含显式资源绑定
     * @param configJson 写入目标、内容和触发条件的动作配置
     * @param values 执行上下文当前的字段取值
     * @return 任务状态及相关标识，跳过时说明原因
     */
    private Map<String, Object> prepareListWrite(Long projectId, VariableResolveOptions options,
            ArtifactRuntimeSnapshotService.RuntimeSnapshot snapshot, String configJson, Object values) {
        if (options.isOfflineReplay()) return Map.of("status", "SKIPPED_REPLAY");
        var cache = options.getInvocationCache();
        var pending = cache == null ? null : cache.listActions();
        var experiment = pending == null ? null : pending.experiment;
        if (options.isDryRun() && (experiment == null || !"TEST".equals(experiment.groupType()))) {
            return Map.of("status", "SKIPPED_DRY_RUN");
        }
        var config = JSON.parseObject(configJson);
        if (options.isDryRun() && !Boolean.TRUE.equals(config.get("writeInTestGroup"))) {
            return Map.of("status", "SKIPPED_DRY_RUN");
        }
        var ids = config.getJSONArray("listIds");
        for (int i = 0; i < ids.size(); i++) ids.set(i, bound(snapshot, "LIST_LIBRARY", ids.getLong(i)));
        String id = cache == null ? null : cache.listTaskId(projectId, RuntimeContextBridge.currentRule(), config, values);
        var task = listActions.prepare(projectId, config, values, RuntimeContextBridge.currentContext().startedAt(), id, experiment);
        if (config.containsKey("writeOnFailure") || config.containsKey("writeInTestGroup")
                || pending != null && !pending.isEmpty()) {
            if (pending == null) throw new IllegalStateException("名单执行条件缺少根规则上下文");
            pending.add(task);
            return Map.of("taskId", task.getString("taskId"), "status", "PENDING_ROOT");
        }
        // 旧制品继续在命中时持久化，先前已有待决动作时则保留同一根执行的写入顺序。
        var result = listActions.submitTask(task);
        requireAccepted(result);
        return result;
    }

    /**
     * 按最终执行状态筛选名单任务并批量移交，等待、未知和限流时暂不投递，移交被拒则将结果标为可重试失败。
     *
     * @param options 本次执行的变量解析选项与调用缓存
     * @param result 当前执行结果及状态
     */
    void finishListWrites(VariableResolveOptions options, RuleResult result) {
        if (options.getInvocationCache() == null) return;
        var pending = options.getInvocationCache().listActions();
        if (pending.isEmpty() || "WAITING_EXTERNAL".equals(result.getExecutionStatus())
                || "UNKNOWN".equals(result.getExecutionStatus()) || "THROTTLED".equals(result.getExecutionStatus())) return;
        var selected = new ArrayList<JSONObject>();
        for (var task : pending.snapshot()) {
            if (!result.isSuccess() && Boolean.FALSE.equals(task.getJSONObject("config").get("writeOnFailure"))) {
                trace(Map.of("taskId", task.getString("taskId"), "status", "SKIPPED_FAILURE"));
            } else {
                task.getJSONObject("rule").put("outcome", result.isSuccess() ? "SUCCESS" : "FAILED");
                selected.add(task);
            }
        }
        if (!selected.isEmpty()) {
            var handoff = listActions.submitBatch(selected);
            for (var task : selected) {
                var event = new LinkedHashMap<>(handoff);
                event.put("taskId", task.getString("taskId"));
                trace(event);
            }
            if ("REJECTED".equals(handoff.get("status"))) {
                result.setSuccess(false);
                if (result.getPlatformCode() == null) {
                    result.setPlatformCode(com.hengshucredit.rule.model.PlatformCode.SYSTEM_ERROR.code());
                }
                result.setExecutionStatus("FAILED_RETRYABLE");
                String message = String.valueOf(handoff.get("error"));
                result.setErrorMessage(result.getErrorMessage() == null ? message : result.getErrorMessage() + "；" + message);
                return;
            }
        }
        pending.clear();
    }

    /**
     * 向当前追踪树追加一次名单动作的处理情况。
     *
     * @param result 任务标识和实际处理状态
     */
    private static void trace(Map<String, Object> result) {
        RuntimeContextBridge.addTraceEvent(Map.of("type", "LIST_ACTION", "label", "异步名单落库", "result", result));
    }

    /**
     * 拒绝接受失败的交接结果，向上层传播名单动作的具体错误。
     *
     * @param result 异步写入服务的任务回执
     */
    private static void requireAccepted(Map<String, Object> result) {
        if ("REJECTED".equals(result.get("status"))) throw new IllegalStateException(String.valueOf(result.get("error")));
    }

    /**
     * 将来源资源主键解析为部署环境中绑定的主键。
     *
     * @param snapshot 本次制品快照，导入制品可含显式资源绑定
     * @param type 需要映射的资源类型
     * @param id 动作在源环境引用的主键
     * @return 本地目标主键，没有显式绑定时沿用原值
     */
    private Long bound(ArtifactRuntimeSnapshotService.RuntimeSnapshot snapshot, String type, Long id) {
        return snapshot == null ? id : snapshot.getBindings().getOrDefault("BINDING:" + type + ":" + id, id);
    }
}
