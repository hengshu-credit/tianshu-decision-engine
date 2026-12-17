package com.hengshucredit.rule.server.controller.mgmt;

import com.hengshucredit.rule.server.search.LogSearchDelivery;
import org.springframework.beans.factory.annotation.Autowired;
import com.hengshucredit.rule.model.ApiResponse;

import com.hengshucredit.rule.server.service.DecisionExecutionPersistence;
import com.hengshucredit.rule.server.service.OpenRuleExecutionExecutor;
import com.hengshucredit.rule.server.service.SourceResolutionExecutor;
import com.hengshucredit.rule.server.service.ExternalApiResponseCache;
import com.hengshucredit.rule.server.service.ExternalApiCircuitBreakerRegistry;
import com.hengshucredit.rule.server.service.DBConnectPools;
import com.hengshucredit.rule.server.service.RuleScriptPreparationService;
import com.hengshucredit.rule.server.service.RulePublishOutboxService;
import com.hengshucredit.rule.server.service.RuleExecutionPersistenceOutboxService;
import com.hengshucredit.rule.server.service.LogRetentionService;
import com.hengshucredit.rule.server.health.RuleWarmupStatus;
import com.hengshucredit.rule.server.security.RequirePermission;
import jakarta.annotation.Resource;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.beans.factory.annotation.Value;

import java.util.Map;
import java.lang.management.ManagementFactory;

/** 读取当前服务实例的执行队列、依赖状态及预热情况。重新预热前须检查未受项目限制的相应权限。 */
@RestController
@RequestMapping("/api/rule/ops")
public class ExecutionMetricsController {
    @Resource private com.hengshucredit.rule.server.service.AsyncListActionService listActions;
    @Resource
    private DecisionExecutionPersistence executionPersistence;
    @Resource
    private SourceResolutionExecutor sourceResolutionExecutor;
    @Resource
    private OpenRuleExecutionExecutor openRuleExecutionExecutor;
    @Resource
    private ExternalApiResponseCache externalApiResponseCache;
    @Resource
    private ExternalApiCircuitBreakerRegistry externalApiCircuitBreakerRegistry;
    @Resource
    private DBConnectPools dbConnectPools;
    @Resource
    private com.hengshucredit.rule.server.service.RuntimeCallLogAsyncWriter runtimeCallLogAsyncWriter;
    @Resource
    private RuleWarmupStatus ruleWarmupStatus;
    @Resource
    private RuleScriptPreparationService ruleScriptPreparationService;
    @Resource private com.hengshucredit.rule.server.health.OnnxWarmupStatus onnxWarmupStatus;
    @Resource private com.hengshucredit.rule.server.service.OnnxModelWarmupRunner onnxWarmupRunner;
    @Resource private com.hengshucredit.rule.server.security.ConsoleProjectAccess consoleProjects;
    @Resource
    private RulePublishOutboxService rulePublishOutboxService;
    @Resource
    private RuleExecutionPersistenceOutboxService executionPersistenceOutboxService;
    @Resource
    private LogRetentionService logRetentionService;
    @Autowired(required = false)
    private LogSearchDelivery searchDelivery;
    @Autowired(required = false)
    private com.hengshucredit.rule.server.search.EngineDiagnosticLogs engineDiagnostics;
    @Value("${RULE_ENGINE_INSTANCE_ID:}")
    private String configuredInstanceId;

    /**
     * 汇集执行持久化、数据源、缓存、投递及预热指标，按当前授权限制全局详情。需 {@code log:view} 权限。
     *
     * @return 带实例标识和观测时间的运行快照
     */
    @GetMapping("/execution-metrics")
    @RequirePermission("log:view")
    public ApiResponse<Map<String, Object>> executionMetrics() {
        Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("instanceId", instanceId());
        result.put("observedAt", java.time.Instant.now());
        result.put("persistence", executionPersistence.snapshot());
        result.put("listActions", listActions == null ? java.util.Collections.emptyMap() : listActions.snapshot());
        result.put("sourceResolution", sourceResolutionExecutor.snapshot());
        result.put("openExecution", openRuleExecutionExecutor.snapshot());
        result.put("externalResponseCache", externalApiResponseCache.snapshot());
        result.put("externalCircuitBreakers", externalApiCircuitBreakerRegistry.snapshot());
        result.put("databasePools", dbConnectPools.snapshot());
        result.put("runtimeCallLog", runtimeCallLogAsyncWriter.snapshot());
        result.put("ruleWarmup", consoleProjects == null ? ruleWarmupStatus.details()
                : consoleProjects.globalStatusSummary(ruleWarmupStatus.details(), "rule:view"));
        if (onnxWarmupStatus != null) result.put("onnxWarmup", consoleProjects.globalStatusSummary(onnxWarmupStatus.details(), "model:view"));
        result.put("publishOutbox", rulePublishOutboxService.snapshot());
        result.put("executionPersistenceOutbox", executionPersistenceOutboxService.snapshot());
        if (searchDelivery != null) result.put("logSearch",consoleProjects == null ? searchDelivery.metrics()
                : consoleProjects.globalStatusSummary(searchDelivery.metrics(),"log:view"));
        if (engineDiagnostics != null) result.put("engineDiagnostics", consoleProjects == null ? engineDiagnostics.metrics()
                : consoleProjects.globalStatusSummary(engineDiagnostics.metrics(), "log:view"));
        result.put("logRetention", logRetentionService == null ? java.util.Collections.emptyMap()
                : logRetentionService.snapshot());
        return ApiResponse.ok(result);
    }

    /**
     * 选择能区分多实例监控记录的标识。
     *
     * @return 优先取非空配置，未指定时使用 JVM 运行时名称
     */
    private String instanceId() {
        if (configuredInstanceId != null && !configuredInstanceId.isBlank()) return configuredInstanceId;
        return ManagementFactory.getRuntimeMXBean().getName();
    }

    /**
     * 修复规则或函数后，以全范围规则查看及送审权限重新预热已发布规则，无需重启。需 {@code rule:submit} 权限。
     *
     * @return 本次规则脚本预热的检查结果
     */
    @org.springframework.web.bind.annotation.PostMapping("/rule-warmup/retry")
    @RequirePermission("rule:submit")
    public ApiResponse<Map<String, Object>> retryRuleWarmup() {
        if (consoleProjects != null) consoleProjects.requireUnrestrictedPermissions("rule:view", "rule:submit");
        return ApiResponse.ok(ruleScriptPreparationService.warmupPublishedRules());
    }

    /**
     * 核对全范围模型查看和编辑权限后重新执行 ONNX 预热。需 {@code model:edit} 权限。
     *
     * @return 本次模型预热的运行状态
     */
    @org.springframework.web.bind.annotation.PostMapping("/model-warmup/retry")
    @RequirePermission("model:edit")
    public ApiResponse<Map<String, Object>> retryModelWarmup() {
        consoleProjects.requireUnrestrictedPermissions("model:view", "model:edit");
        return ApiResponse.ok(onnxWarmupRunner.retryWarmup());
    }
}
