package com.hengshucredit.rule.server.controller.sync;

import com.hengshucredit.rule.server.service.ExecutionDispatch;
import com.hengshucredit.rule.server.service.ExecutionQueue;
import com.hengshucredit.rule.server.service.HttpExecutionReceipts;
import com.hengshucredit.rule.server.service.ExecutionOrderResult;
import com.hengshucredit.rule.model.PlatformException;
import com.hengshucredit.rule.server.auth.ProjectExecutionGuard;
import com.hengshucredit.rule.server.billing.BillingSyncScope;

import com.hengshucredit.rule.model.ApiResponse;

import com.hengshucredit.rule.model.dto.RuleResult;
import com.hengshucredit.rule.model.entity.RuleFunction;
import com.hengshucredit.rule.model.entity.RuleDefinitionOutputField;
import com.hengshucredit.rule.model.entity.RuleDefinition;
import com.hengshucredit.rule.model.entity.RulePublished;
import com.hengshucredit.rule.model.entity.RuleVariable;
import com.hengshucredit.rule.server.artifact.ArtifactRuntimeSnapshotService;
import com.hengshucredit.rule.model.PlatformCode;
import com.hengshucredit.rule.server.auth.ProjectAuthContext;
import com.hengshucredit.rule.server.mapper.RulePublishedMapper;
import com.hengshucredit.rule.server.service.RuleExecuteService;
import com.hengshucredit.rule.server.service.RuleDefinitionService;
import com.hengshucredit.rule.server.service.RuleFunctionService;
import com.hengshucredit.rule.server.service.RuleIdempotencyService;
import com.hengshucredit.rule.server.service.RuleVariableService;
import com.hengshucredit.rule.server.openapi.OpenApiContract;
import com.hengshucredit.rule.server.openapi.OpenApiContractCodec;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.multipart.MultipartHttpServletRequest;

import jakarta.annotation.Resource;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.stream.Collectors;

@RestController
@RequestMapping("/api/rule/sync")
public class RuleSyncController {
    @jakarta.annotation.Resource private com.hengshucredit.rule.server.billing.BillingExecution billingExecution;

    private BillingSyncScope billingScope(ProjectScope scope, HttpServletRequest request) {
        var auth = ProjectAuthContext.from(request);
        return billingExecution == null ? null : billingExecution.syncScope(auth == null ? null : auth.getAuthId(), scope.projectId);
    }

    private RulePublished delivery(RulePublished published, ProjectScope scope, BillingSyncScope billing) {
        if (published == null) return null;
        if (billing != null && !billing.empty()) {
            Long owner = scope.global ? resolveDefinitionProjectId(published) : scope.projectId;
            if (owner == null || published.getDefinitionId() == null) return null;
            var route = billing.route(owner, published.getDefinitionId());
            if (route == BillingSyncScope.Route.DENIED) return null;
            if (route == BillingSyncScope.Route.SERVER) {
                // 受控规则只能下发路由信息，不能把脚本和模型交给离线执行器。
                published.setRequiresServerExecution(true);
                published.setServerExecutionReason("已配置授权或计费，请使用服务端执行");
                published.setProjectId(owner);
                published.setCompiledScript(null);
                published.setModelJson(null);
                published.setOpenApiConfigJson(null);
                published.setFrozenFunctions(null);
                return published;
            }
        }
        return withOutputScriptNames(published);
    }
    @Resource private com.hengshucredit.rule.server.service.RuleVersionBindingService versionBindingService;
    @Resource private com.hengshucredit.rule.server.artifact.ArtifactRuntimeSnapshotService artifactSnapshotService;

    @GetMapping("/by-id/{definitionId}")
    public ApiResponse<RulePublished> getById(@PathVariable Long definitionId,
                                  @RequestParam(required = false) Long versionBindingId, HttpServletRequest request) {
        ProjectScope scope = resolveProjectScope(request);
        if (scope == null) return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.TOKEN_INVALID, "Unauthorized project token");
        RulePublished latest = publishedMapper.selectOne(appendProjectScope(new LambdaQueryWrapper<RulePublished>()
                .eq(RulePublished::getDefinitionId, definitionId).eq(RulePublished::getStatus, 1), scope));
        if (latest == null) return ApiResponse.fail(PlatformCode.RULE_NOT_FOUND, "Rule not found");
        RulePublished selected = versionBindingService.resolvePublished(latest, versionBindingId);
        var visible=delivery(selected, scope, billingScope(scope, request));
        return visible==null?ApiResponse.fail(PlatformCode.RULE_NOT_FOUND,null):ApiResponse.ok(visible);
    }

    @Resource
    private RulePublishedMapper publishedMapper;

    @Resource
    private RuleFunctionService functionService;

    @Resource
    private RuleExecuteService executeService;

    @Resource
    private RuleDefinitionService definitionService;

    @Resource
    private RuleVariableService variableService;

    @Resource
    private RuleIdempotencyService idempotencyService;
    @Resource private ExecutionQueue executionQueue;
    @Resource private HttpExecutionReceipts receipts;

    @GetMapping("/{ruleCode}")
    public ApiResponse<RulePublished> getByCode(@PathVariable String ruleCode, HttpServletRequest request) {
        ProjectScope scope = resolveProjectScope(request);
        if (scope == null) {
            return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.TOKEN_INVALID, "Unauthorized project token");
        }
        RulePublished published = publishedMapper.selectOne(
                appendProjectScope(new LambdaQueryWrapper<RulePublished>()
                        .eq(RulePublished::getRuleCode, ruleCode)
                        .eq(RulePublished::getStatus, 1), scope));
        var visible=delivery(published, scope, billingScope(scope, request));
        return visible==null?ApiResponse.fail(PlatformCode.RULE_NOT_FOUND,null):ApiResponse.ok(visible);
    }

    @GetMapping("/all")
    public ApiResponse<List<RulePublished>> getAll(HttpServletRequest request) {
        ProjectScope scope = resolveProjectScope(request);
        if (scope == null) {
            return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.TOKEN_INVALID, "Unauthorized project token");
        }
        List<RulePublished> list = publishedMapper.selectList(
                appendProjectScope(new LambdaQueryWrapper<RulePublished>()
                        .eq(RulePublished::getStatus, 1), scope));
        var billing = billingScope(scope, request);
        return ApiResponse.ok(list.stream().map(row -> delivery(row, scope, billing))
                .filter(java.util.Objects::nonNull).toList());
    }

    @GetMapping("/versions")
    public ApiResponse<Map<String, Integer>> getVersions(HttpServletRequest request) {
        ProjectScope scope = resolveProjectScope(request);
        if (scope == null) {
            return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.TOKEN_INVALID, "Unauthorized project token");
        }
        List<RulePublished> list = publishedMapper.selectList(
                appendProjectScope(new LambdaQueryWrapper<RulePublished>()
                        .select(RulePublished::getDefinitionId, RulePublished::getRuleCode, RulePublished::getVersion)
                        .eq(RulePublished::getStatus, 1), scope));
        var billing = billingScope(scope, request);
        Map<String, Integer> versions = list.stream().filter(row -> {
            if (billing == null || billing.empty()) return true;
            Long owner = scope.global ? resolveDefinitionProjectId(row) : scope.projectId;
            return owner != null && billing.route(owner, row.getDefinitionId()) != BillingSyncScope.Route.DENIED;
        })
                .collect(Collectors.toMap(RulePublished::getRuleCode, RulePublished::getVersion));
        return ApiResponse.ok(versions);
    }

    @PostMapping("/execute/{ruleCode}")
    public ApiResponse<RuleResult> execute(@PathVariable String ruleCode,
                                 @RequestBody Map<String, Object> body,
                                 HttpServletRequest request) {
        return executeBody(ruleCode, body, request, false);
    }

    @PostMapping("/orders/{ruleCode}")
    public ApiResponse<RuleResult> submitOrder(@PathVariable String ruleCode, @RequestBody Map<String,Object> body,
                                               HttpServletRequest request) {
        if (request.getHeader(HttpExecutionReceipts.HEADER) == null)
            return ApiResponse.fail(PlatformCode.REQUIRED_FIELD_MISSING, "接单请求须提供 Idempotency-Key");
        return executeBody(ruleCode, body, request, true);
    }

    @PostMapping(value = "/execute/{ruleCode}", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ApiResponse<RuleResult> executeMultipart(@PathVariable String ruleCode,
                                          MultipartHttpServletRequest request) {
        return executeBody(ruleCode, buildMultipartBody(request.getParameterMap(), request.getFileMap()), request, false);
    }

    private ApiResponse<RuleResult> executeBody(String ruleCode, Map<String, Object> body, HttpServletRequest request, boolean asyncReceipt) {
        ProjectAuthContext auth = ProjectAuthContext.from(request);
        boolean institution = auth != null && auth.isInstitutionAccess();
        ProjectScope scope = resolveProjectScope(request);
        if (!institution && scope == null) {
            return ApiResponse.fail(PlatformCode.TOKEN_INVALID, "Unauthorized project token");
        }
        com.hengshucredit.rule.model.RuleExecutionRequest input;
        String mode;
        Prepared submission;
        try {
            input = com.hengshucredit.rule.model.RuleExecutionRequest.fromBody(body);
            mode = OpenApiContract.IdempotencyConfig.requireRecoveryMode(request.getParameter("externalRecoveryMode"));
            String key = HttpExecutionReceipts.key(request.getHeader(HttpExecutionReceipts.HEADER), auth, "SYNC", ruleCode);
            if (key == null) submission = prepare(ruleCode, auth, scope, input, mode);
            else submission = receipts.accept(key, auth, () -> {
                var prepared = prepare(ruleCode, auth, scope, input, mode);
                var decision = prepared.decision();
                Long stateId = decision.getStatus() == RuleIdempotencyService.Status.CONFLICT ? null : decision.state().id();
                return new HttpExecutionReceipts.Registration<>(prepared, HttpExecutionReceipts.ruleDigest(body, mode), stateId, null, null);
            });
        } catch (HttpExecutionReceipts.Replay replay) {
            var receipt = replay.receipt();
            if (!receipt.digest().equals(HttpExecutionReceipts.ruleDigest(body, request.getParameter("externalRecoveryMode"))))
                return withTrace(ApiResponse.fail(PlatformCode.IDEMPOTENCY_CONFLICT, null), receipt.trace());
            return replayTrace(receipt.trace());
        } catch (org.springframework.dao.DataAccessException | org.springframework.transaction.TransactionException outage) {
            return ApiResponse.fail(PlatformCode.SERVICE_UNAVAILABLE, "数据库暂不可用，接单尚未确认；请保留原请求并按原幂等键重查");
        } catch (PlatformException | IllegalArgumentException invalid) { return ApiResponse.fail(invalid); }
        var published = submission.published();
        var executionProjectId = submission.projectId();
        var caller = submission.caller();
        var idempotency = submission.decision();
        var params = input.getParams();
        var clientAppName = input.getClientAppName();
        boolean traceEnabled = input.getTraceEnabled() == null || input.getTraceEnabled();
        if (idempotency == null) {
            return ApiResponse.ok(executeService.executePublished(published, params, executionProjectId, clientAppName,
                    caller, traceEnabled, traceEnabled));
        }
        if (idempotency.getStatus() == RuleIdempotencyService.Status.COMPLETED
                || idempotency.getStatus() == RuleIdempotencyService.Status.CONFLICT
                || idempotency.getStatus() == RuleIdempotencyService.Status.IN_PROGRESS) return replayDecision(idempotency);
        boolean admitted = false;
        ProjectExecutionGuard.Permit permit = null;
        String acceptedTrace = idempotency.getRootTraceId();
        if (asyncReceipt && idempotency.getStatus() == RuleIdempotencyService.Status.QUEUED)
            return executionQueue.defer(false, acceptedTrace);
        try {
            if (executionQueue != null) {
                admitted = executionQueue.enter(caller);
                if (!admitted) return acceptedTrace == null ? ApiResponse.fail(PlatformCode.CAPACITY_EXCEEDED,null)
                        : executionQueue.defer(false, acceptedTrace);
                permit = executionQueue.permit(caller);
            }
            if (idempotency.getStatus() == RuleIdempotencyService.Status.QUEUED) {
                idempotency = idempotencyService.resumeAccepted(idempotency.state(),published,params);
                if (!idempotency.isClaimed()) return replayDecision(idempotencyService.replay(acceptedTrace));
            }
            var dispatch = idempotency.state() == null ? null : idempotency.state().dispatch();
            idempotency.setExternalRecoveryMode(dispatch == null ? mode : dispatch.externalRecoveryMode());
            RuleResult result = idempotencyService.withDecision(idempotency, () -> executeService.executePublished(
                    published, params, executionProjectId, clientAppName,
                    caller, traceEnabled, traceEnabled));
            idempotencyService.complete(idempotency, result, null);
            if (result == null && acceptedTrace != null) return replayTrace(acceptedTrace);
            return ApiResponse.ok(result);
        } catch (ProjectExecutionGuard.Rejected busy) {
            return acceptedTrace == null ? ApiResponse.fail(PlatformCode.CAPACITY_EXCEEDED,null)
                    : executionQueue.defer(false, acceptedTrace);
        } catch (RuntimeException error) {
            if (acceptedTrace == null) {
                idempotencyService.release(idempotency, error.getMessage());
                throw error;
            }
            try {
                idempotencyService.release(idempotency, error.getMessage());
            } catch (RuntimeException persistenceFailure) {
                // 结果或租约的提交回执可能在网络中丢失，重新读取订单确认。
            } finally { idempotencyService.clear(idempotency); }
            return replayTrace(acceptedTrace);
        } finally {
            if (permit != null) permit.close();
            if (admitted) executionQueue.leave(caller);
        }
    }

    private record Prepared(RulePublished published, Long projectId, ProjectAuthContext caller, RuleIdempotencyService.Decision decision) {}

    private Prepared prepare(String ruleCode, ProjectAuthContext auth, ProjectScope scope,
                             com.hengshucredit.rule.model.RuleExecutionRequest input, String mode) {
        boolean institution = auth != null && auth.isInstitutionAccess();
        var query = new LambdaQueryWrapper<RulePublished>().eq(RulePublished::getRuleCode, ruleCode).eq(RulePublished::getStatus, 1);
        var published = institution ? publishedMapper.selectInstitutionPublication(ruleCode) : publishedMapper.selectOne(appendProjectScope(query, scope));
        if (published == null || institution && !auth.canAccessResourceProject(published.getProjectId()))
            throw new PlatformException(PlatformCode.RULE_NOT_FOUND, "Rule not found");
        Long project = institution ? published.getProjectId() : scope.global ? resolveDefinitionProjectId(published) : scope.projectId;
        if (project == null || !institution && !scope.global && project <= 0)
            throw new PlatformException(PlatformCode.RESOURCE_NOT_FOUND, "Rule project not found");
        var caller = institution ? auth.withExecutionProject(project) : auth;
        boolean trace = input.getTraceEnabled() == null || input.getTraceEnabled();
        var decision = idempotencyService == null ? null : idempotencyService.submit(published, project, input.getParams(),
                ExecutionDispatch.of(caller, input.getClientAppName(), trace, mode), executionQueue != null);
        return new Prepared(published, project, caller, decision);
    }

    private ApiResponse<RuleResult> replayTrace(String trace) {
        try { return replayDecision(idempotencyService.replay(trace)); }
        catch (RuntimeException unavailable) {
            return withTrace(ApiResponse.fail(PlatformCode.EXECUTION_UNKNOWN, "已接单，暂时无法读取订单状态，请按追踪号核实"), trace);
        }
    }

    private ApiResponse<RuleResult> replayDecision(RuleIdempotencyService.Decision decision) {
        String trace = decision.getRootTraceId();
        if (decision.getStatus() == RuleIdempotencyService.Status.COMPLETED) return withTrace(ApiResponse.ok(decision.getResult()), trace);
        if (decision.getStatus() == RuleIdempotencyService.Status.CONFLICT)
            return withTrace(ApiResponse.fail(PlatformCode.IDEMPOTENCY_CONFLICT, null, idempotencyStatus(decision, "CONFLICT")), trace);
        var state = decision.state();
        if (state != null && !"PENDING".equals(ExecutionOrderResult.disposition(state.status(), state.leaseUntil())))
            return ExecutionOrderResult.failure("SUCCEEDED".equals(state.status()) ? "OUTCOME_UNKNOWN" : state.status(), trace, state.attemptNo(), state.errorMessage());
        return withTrace(ApiResponse.fail(PlatformCode.EXECUTION_IN_PROGRESS, null,
                idempotencyStatus(decision, state == null ? "IN_PROGRESS" : state.status())), trace);
    }

    private ApiResponse<RuleResult> withTrace(ApiResponse<RuleResult> response, String trace) {
        response.setTraceId(trace);
        return response;
    }

    static Map<String, Object> buildMultipartBody(Map<String, String[]> fields,
                                                   Map<String, MultipartFile> files) {
        Map<String, Object> body = new LinkedHashMap<>();
        if (fields != null) {
            fields.forEach((path, values) -> {
                Object value = values == null || values.length == 0
                        ? ""
                        : values.length == 1 ? values[0] : Arrays.asList(values);
                putNestedValue(body, path, value);
            });
        }
        if (files != null) {
            files.forEach((path, file) -> putNestedValue(body, path, file));
        }
        return body;
    }

    @SuppressWarnings("unchecked")
    private static void putNestedValue(Map<String, Object> target, String path, Object value) {
        if (path == null || path.trim().isEmpty()) {
            return;
        }
        String[] parts = path.split("\\.");
        Map<String, Object> current = target;
        for (int index = 0; index < parts.length; index++) {
            String part = parts[index];
            if (index == parts.length - 1) {
                current.put(part, value);
            } else {
                Object child = current.get(part);
                if (!(child instanceof Map)) {
                    child = new LinkedHashMap<String, Object>();
                    current.put(part, child);
                }
                current = (Map<String, Object>) child;
            }
        }
    }

    /**
     * 同步项目下所有已启用的函数定义（JAVA/BEAN/SCRIPT），供客户端 SDK 拉取并注册
     */
    @GetMapping("/functions/{projectId}")
    public ApiResponse<List<RuleFunction>> syncFunctions(@PathVariable Long projectId, HttpServletRequest request) {
        ProjectScope scope = resolveProjectScope(request);
        if (scope == null) {
            return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.TOKEN_INVALID, "Unauthorized project token");
        }
        if (!scope.global && !isAuthorizedProject(projectId, scope.projectId)) {
            return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.PERMISSION_DENIED, "Project token does not match requested project");
        }
        var billing = billingScope(scope, request);
        if (billing != null && billing.restricted()) return ApiResponse.ok(List.of());
        return ApiResponse.ok(functionService.listByProject(projectId));
    }

    @GetMapping("/functions/all")
    public ApiResponse<List<RuleFunction>> syncAllFunctions(HttpServletRequest request) {
        ProjectScope scope = resolveProjectScope(request);
        if (scope == null || !scope.global) {
            return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.PERMISSION_DENIED, "Global access is required");
        }
        var billing = billingScope(scope, request);
        if (billing != null && billing.restricted()) return ApiResponse.ok(List.of());
        return ApiResponse.ok(functionService.listAllEnabled());
    }

    private LambdaQueryWrapper<RulePublished> appendProjectScope(LambdaQueryWrapper<RulePublished> wrapper,
                                                                 ProjectScope scope) {
        return scope.global ? wrapper : RulePublishedMapper.restrictToProject(wrapper, scope.projectId);
    }

    private RulePublished withOutputScriptNames(RulePublished published) {
        if (published == null || published.getDefinitionId() == null) {
            return published;
        }
        var ownerDefinition = safeDefinition(published.getDefinitionId());
        if (published.getProjectId() == null && ownerDefinition != null) {
            published.setProjectId(ownerDefinition.getProjectId());
        }
        if (versionBindingService != null && published.getVersionBindingId() == null) published = versionBindingService.resolvePublished(published, null);
        List<RuleDefinitionOutputField> fields;
        ArtifactRuntimeSnapshotService.RuntimeSnapshot snapshot = null;
        if (published.getArtifactId() != null && artifactSnapshotService != null) {
            snapshot = artifactSnapshotService.load(published.getArtifactId(), published.getDefinitionId(),
                    definitionService.getById(published.getDefinitionId()).getProjectId());
            fields = snapshot.getOutputFields();
            published.setFrozenFunctions(List.copyOf(snapshot.getFunctions()));
            published.setOpenApiConfigJson(snapshot.getOpenApiConfigJson());
            published.setImported(snapshot.isImported());
            published.setImportBindings(new LinkedHashMap<>(snapshot.getBindings()));
        } else {
            fields = definitionService.listOutputFields(published.getDefinitionId());
        }
        if (fields != null) {
            published.setOutputScriptNames(fields.stream()
                    .map(RuleDefinitionOutputField::getScriptName)
                    .filter(name -> name != null && !name.trim().isEmpty())
                    .map(String::trim)
                    .collect(Collectors.toList()));
        }
        markServerExecutionRequirement(published, snapshot);
        return published;
    }

    private RuleResult idempotencyStatus(RuleIdempotencyService.Decision decision, String status) {
        RuleResult result = new RuleResult();
        result.setSuccess(false);
        result.setExecutionStatus(status);
        result.setTraceId(decision == null ? null : decision.getRootTraceId());
        result.setRevisionId(decision == null ? null : decision.getCurrentRevisionId());
        return result;
    }

    private void markServerExecutionRequirement(RulePublished published,
                                                ArtifactRuntimeSnapshotService.RuntimeSnapshot snapshot) {
        published.setRequiresServerExecution(false);
        published.setServerExecutionReason(null);
        var script = published.getCompiledScript();
        if (script != null && (script.contains("externalApiValue(") || script.contains("writeRuleList("))) {
            published.setRequiresServerExecution(true);
            published.setServerExecutionReason("包含外数调用或异步名单写入");
            return;
        }
        List<RuleVariable> variables;
        if (snapshot != null) {
            if (!snapshot.getResourceVersions().isEmpty()) {
                published.setRequiresServerExecution(true);
                published.setServerExecutionReason("包含资源固定版本执行");
                return;
            }
            variables = snapshot.getVariables();
        } else {
            // 没有制品的旧协议无法证明依赖闭包，保留原先按项目当前配置的保守门禁。
            var definition = safeDefinition(published.getDefinitionId());
            variables = definition == null || variableService == null ? List.of()
                    : variableService.listByProject(definition.getProjectId(), null);
        }
        for (var variable : variables) {
            String source = variable == null || variable.getVarSource() == null ? ""
                    : variable.getVarSource().trim().toUpperCase(Locale.ROOT);
            if ("API".equals(source) || "DB".equals(source)
                    || "LIST".equals(source) || "SFTP".equals(source) || "DERIVED".equals(source)) {
                published.setRequiresServerExecution(true);
                published.setServerExecutionReason("包含" + source + "变量来源");
                return;
            }
        }
        if (snapshot != null) {
            if (!snapshot.getModels().isEmpty()) {
                published.setRequiresServerExecution(true);
                published.setServerExecutionReason("包含模型执行");
                return;
            }
            for (var field : snapshot.getDataObjectFields()) {
                String source = field == null || field.getObjectSourceType() == null ? ""
                        : field.getObjectSourceType().trim().toUpperCase(Locale.ROOT);
                if ("API".equals(source) || "DB".equals(source) || "DATABASE".equals(source)) {
                    published.setRequiresServerExecution(true);
                    published.setServerExecutionReason("包含" + source + "数据对象来源");
                    return;
                }
            }
        }
        OpenApiContract contract = OpenApiContractCodec.parse(published.getOpenApiConfigJson());
        if (contract.getIdempotency() != null && contract.getIdempotency().isEnabled()) {
            published.setRequiresServerExecution(true);
            published.setServerExecutionReason("包含服务端幂等与恢复");
        }
    }

    private com.hengshucredit.rule.model.entity.RuleDefinition safeDefinition(Long definitionId) {
        if (definitionService == null || definitionId == null) return null;
        try {
            return definitionService.getById(definitionId);
        } catch (RuntimeException ignored) {
            // 同步单测或无持久化预览上下文可能没有 Mapper；不阻断规则同步。
            return null;
        }
    }

    private ProjectScope resolveProjectScope(HttpServletRequest request) {
        ProjectAuthContext auth = ProjectAuthContext.from(request);
        if (auth != null && auth.isInstitutionAccess()) return null;
        if (auth != null && auth.isGlobalAccess()) {
            return new ProjectScope(null, true);
        }
        Long projectId = asLong(request.getAttribute("projectId"));
        if (projectId == null) {
            return null;
        }
        return new ProjectScope(projectId, false);
    }

    private Long resolveDefinitionProjectId(RulePublished published) {
        if (published == null || published.getDefinitionId() == null || definitionService == null) return null;
        RuleDefinition definition = definitionService.getById(published.getDefinitionId());
        if (definition == null) return null;
        return definition.getProjectId() == null && "GLOBAL".equals(definition.getScope()) ? Long.valueOf(0) : definition.getProjectId();
    }

    static boolean isAuthorizedProject(Long requestedProjectId, Long tokenProjectId) {
        return requestedProjectId != null && tokenProjectId != null && requestedProjectId.equals(tokenProjectId);
    }

    private static Long asLong(Object value) {
        if (value instanceof Number) {
            return ((Number) value).longValue();
        }
        if (value instanceof String && !((String) value).isEmpty()) {
            return Long.valueOf((String) value);
        }
        return null;
    }

    private static class ProjectScope {
        private final Long projectId;
        private final boolean global;

        private ProjectScope(Long projectId, boolean global) {
            this.projectId = projectId;
            this.global = global;
        }
    }
}
