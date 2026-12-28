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

/** 为 SDK 提供规则及函数同步、直接执行和异步接单。同步前按调用项目和计费授权裁剪规则内容，受限规则由服务端执行。 */
@RestController
@RequestMapping("/api/rule/sync")
public class RuleSyncController {
    @jakarta.annotation.Resource private com.hengshucredit.rule.server.billing.BillingExecution billingExecution;

    /**
     * 结合鉴权配置主键和项目范围取得本次同步的计费限制。
     *
     * @param scope 当前凭据可以访问的同步范围
     * @param request 携带已核验业务身份的 HTTP 请求
     * @return 计费同步范围，未接入计费服务时可为空
     */
    private BillingSyncScope billingScope(ProjectScope scope, HttpServletRequest request) {
        var auth = ProjectAuthContext.from(request);
        return billingExecution == null ? null : billingExecution.syncScope(auth == null ? null : auth.getAuthId(), scope.projectId);
    }

    /**
     * 根据计费路由过滤规则。必须服务端执行时原地移除脚本、模型、开放接口配置和冻结函数。
     *
     * @param published 待下发的上线规则记录
     * @param scope 当前凭据可以访问的同步范围
     * @param billing 该凭据在本次同步中适用的计费范围
     * @return 可下发规则或路由信息，禁止同步或无法确认目标时为空
     */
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
                published.setInputFields(null);
                return published;
            }
        }
        return withOutputScriptNames(published);
    }
    @Resource private com.hengshucredit.rule.server.service.RuleVersionBindingService versionBindingService;
    @Resource private com.hengshucredit.rule.server.service.RuleFieldValidationService fieldValidationService;
    @Resource private com.hengshucredit.rule.server.artifact.ArtifactRuntimeSnapshotService artifactSnapshotService;

    /**
     * 按定义主键读取当前上线规则，可选择具体业务版本绑定，返回前执行下发检查。
     *
     * @param definitionId 规则定义主键
     * @param versionBindingId 可选的业务版本绑定主键，省略时使用当前版本
     * @param request 携带已核验业务身份的 HTTP 请求
     * @return 允许同步的版本和执行限制，无法访问时返回错误
     */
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

    /**
     * 按编码在可见范围内查找上线规则并应用下发策略。
     *
     * @param ruleCode 调用方使用的原始规则编码
     * @param request 携带已核验业务身份的 HTTP 请求
     * @return 客户端可以接收的规则，未匹配或受限时返回错误
     */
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

    /**
     * 批量同步凭据范围内允许下发的规则，过滤未授权目标。
     *
     * @param request 携带已核验业务身份的 HTTP 请求
     * @return 当前可用的规则清单及服务端执行提示
     */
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

    /**
     * 为客户端增量刷新提供当前可见的上线版本。
     *
     * @param request 携带已核验业务身份的 HTTP 请求
     * @return 按规则编码索引的版本号
     */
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

    /**
     * 接收 SDK 或 HTTP 的 JSON 执行请求，进入共同执行流程。
     *
     * @param ruleCode 调用方使用的原始规则编码
     * @param body 包含 params、调用应用名及可选追踪开关的请求对象
     * @param request 携带已核验业务身份的 HTTP 请求
     * @return 同步规则结果或幂等处理状态
     */
    @PostMapping("/execute/{ruleCode}")
    public ApiResponse<RuleResult> execute(@PathVariable String ruleCode,
                                 @RequestBody Map<String, Object> body,
                                 HttpServletRequest request) {
        return executeBody(ruleCode, body, request, false);
    }

    /**
     * 要求 Idempotency-Key 请求头并登记异步执行订单，重试时复用原回执。
     *
     * @param ruleCode 调用方使用的原始规则编码
     * @param body 包含 params、调用应用名及可选追踪开关的请求对象
     * @param request 携带已核验业务身份的 HTTP 请求
     * @return 含追踪号的接单状态或已存在的执行结果
     */
    @PostMapping("/orders/{ruleCode}")
    public ApiResponse<RuleResult> submitOrder(@PathVariable String ruleCode, @RequestBody Map<String,Object> body,
                                               HttpServletRequest request) {
        if (request.getHeader(HttpExecutionReceipts.HEADER) == null)
            return ApiResponse.fail(PlatformCode.REQUIRED_FIELD_MISSING, "接单请求须提供 Idempotency-Key");
        return executeBody(ruleCode, body, request, true);
    }

    /**
     * 将表单字段和文件按路径组装后交给通用规则执行入口。
     *
     * @param ruleCode 调用方使用的原始规则编码
     * @param request 含普通字段及上传文件的多段表单请求
     * @return 规则执行结果或请求错误
     */
    @PostMapping(value = "/execute/{ruleCode}", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ApiResponse<RuleResult> executeMultipart(@PathVariable String ruleCode,
                                          MultipartHttpServletRequest request) {
        var body = buildMultipartBody(request.getParameterMap(), request.getFileMap());
        // Servlet 参数集合还包含 Query，只接受真实的 multipart 表单项。
        if (request.getMultipartHeaders(ExecutionRecoveryMode.FIELD) == null) body.remove(ExecutionRecoveryMode.FIELD);
        return executeBody(ruleCode, body, request, false);
    }

    /**
     * 解析业务参数和恢复策略，核对调用范围后处理回执、排队、重放和实际执行。
     *
     * @param ruleCode 调用方使用的原始规则编码
     * @param body 包含 params、调用应用名及可选追踪开关的请求对象
     * @param request 携带已核验业务身份的 HTTP 请求
     * @param asyncReceipt 是否按异步接单方式返回回执
     * @return 保留追踪号和平台状态的规则执行结果
     */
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
            mode = ExecutionRecoveryMode.resolve(body.get(ExecutionRecoveryMode.FIELD));
            String key = HttpExecutionReceipts.key(request.getHeader(HttpExecutionReceipts.HEADER), auth, "SYNC", ruleCode);
            if (key == null) submission = prepare(ruleCode, auth, scope, input, mode);
            else {
                var payload = new LinkedHashMap<>(body);
                payload.remove(ExecutionRecoveryMode.FIELD);
                String digest = HttpExecutionReceipts.ruleDigest(payload, mode);
                try {
                    submission = receipts.accept(key, auth, () -> {
                        var prepared = prepare(ruleCode, auth, scope, input, mode);
                        var decision = prepared.decision();
                        Long stateId = decision.getStatus() == RuleIdempotencyService.Status.CONFLICT ? null : decision.state().id();
                        return new HttpExecutionReceipts.Registration<>(prepared, digest, stateId, null, null);
                    });
                } catch (HttpExecutionReceipts.Replay replay) {
                    var receipt = replay.receipt();
                    if (!receipt.digest().equals(digest) && !(ExecutionRecoveryMode.DEFAULT.equals(mode)
                            && receipt.digest().equals(HttpExecutionReceipts.ruleDigest(payload, null))))
                        return withTrace(ApiResponse.fail(PlatformCode.IDEMPOTENCY_CONFLICT, null), receipt.trace());
                    return replayTrace(receipt.trace());
                }
            }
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

    /**
     * 规则执行所需的冻结配置与调用上下文。
     *
     * @param published 本次选定的上线规则
     * @param projectId 实际运行项目主键
     * @param caller 绑定执行项目的调用身份
     * @param decision 当前订单的幂等决定
     */
    private record Prepared(RulePublished published, Long projectId, ProjectAuthContext caller, RuleIdempotencyService.Decision decision) {}

    /**
     * 校验上线规则与调用人实际项目，确定追踪开关并提交幂等分派信息。
     *
     * @param ruleCode 调用方使用的原始规则编码
     * @param auth 鉴权拦截器确认的身份
     * @param scope 当前凭据可以访问的同步范围
     * @param input 已解析的业务参数和执行选项
     * @param mode 本次执行的恢复模式
     * @return 已定位的规则、执行项目、身份与受理判定
     */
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

    /**
     * 按回执追踪号重新读取订单，读取异常时保留原标识供继续核实。
     *
     * @param trace 同一逻辑执行的根追踪号
     * @return 回放响应或结果未知提示
     */
    private ApiResponse<RuleResult> replayTrace(String trace) {
        try { return replayDecision(idempotencyService.replay(trace)); }
        catch (RuntimeException unavailable) {
            return withTrace(ApiResponse.fail(PlatformCode.EXECUTION_UNKNOWN, "已接单，暂时无法读取订单状态，请按追踪号核实"), trace);
        }
    }

    /**
     * 将重复请求归入完成、冲突、执行中或结果不可确认的分支，避免重复执行。
     *
     * @param decision 当前订单的幂等判定与状态
     * @return 带原订单追踪号的执行或状态响应
     */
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

    /**
     * 把原订单追踪号写入响应外层。
     *
     * @param response 待返回的规则响应
     * @param trace 同一逻辑执行的根追踪号
     * @return 写入追踪号后的同一响应
     */
    private ApiResponse<RuleResult> withTrace(ApiResponse<RuleResult> response, String trace) {
        response.setTraceId(trace);
        return response;
    }

    /**
     * 先放入普通字段，再按相同路径合并上传文件。多个同名普通值保留为列表。
     *
     * @param fields 表单字段路径和各自的值数组
     * @param files 文件字段路径和上传对象
     * @return 可交给统一执行入口的嵌套请求对象
     */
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

    /**
     * 按点号拆分表单路径并写入嵌套映射，缺失或非映射的中间层会被新映射替代。
     *
     * @param target 接收字段的根映射
     * @param path 表单项完整路径，空白时跳过
     * @param value 字符串、值列表或上传文件
     */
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
     * 为 SDK 加载项目可用的脚本和原生函数。普通凭据须与目标项目一致，受限计费范围下不下发函数。
     *
     * @param projectId 所属项目主键
     * @param request 携带已核验业务身份的 HTTP 请求
     * @return 客户端可注册的函数列表或访问错误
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

    /**
     * 仅全局凭据可跨项目同步函数，受计费限制时返回空清单。
     *
     * @param request 携带已核验业务身份的 HTTP 请求
     * @return 按可见范围汇集的函数定义
     */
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

    /**
     * 对普通项目追加自有及已关联全局规则的查询条件，全局凭据保留原查询。
     *
     * @param wrapper 已设置上线状态等基础条件的查询
     * @param scope 当前凭据可以访问的同步范围
     * @return 追加项目边界后的查询对象
     */
    private LambdaQueryWrapper<RulePublished> appendProjectScope(LambdaQueryWrapper<RulePublished> wrapper,
                                                                 ProjectScope scope) {
        return scope.global ? wrapper : RulePublishedMapper.restrictToProject(wrapper, scope.projectId);
    }

    /**
     * 为同步结果补充输出脚本名和冻结函数，核对是否依赖服务端运行能力。
     *
     * @param published 待下发的上线规则记录
     * @return 补充客户端执行信息后的发布对象
     */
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
        published.setInputFields(null);
        if (!published.isRequiresServerExecution()) {
            var inputs = snapshot == null ? definitionService.listInputFields(published.getDefinitionId())
                    : snapshot.getInputFields();
            String modelJson = snapshot == null || snapshot.getModelJson() == null
                    ? published.getModelJson() : snapshot.getModelJson();
            try {
                var contract = fieldValidationService.sdkInputs(published.getProjectId(), inputs, modelJson);
                published.setInputFields(contract);
            } catch (IllegalArgumentException unavailable) {
                // 单条规则的校验配置失效不能拖垮整批同步，也不能继续按无校验脚本执行。
                published.setRequiresServerExecution(true);
                published.setServerExecutionReason("输入契约需要服务端解析或重新核验");
            }
        }
        return published;
    }

    /**
     * 用幂等判定构造尚未成功执行的规则结果，保留根追踪号。
     *
     * @param decision 当前订单的幂等判定与状态
     * @param status 本次需要报告的运行阶段
     * @return 可携带在冲突或进行中响应内的状态对象
     */
    private RuleResult idempotencyStatus(RuleIdempotencyService.Decision decision, String status) {
        RuleResult result = new RuleResult();
        result.setSuccess(false);
        result.setExecutionStatus(status);
        result.setTraceId(decision == null ? null : decision.getRootTraceId());
        result.setRevisionId(decision == null ? null : decision.getCurrentRevisionId());
        return result;
    }

    /**
     * 检查外部来源、固定版本、模型及幂等恢复等依赖，原地设置仅服务端执行标志和原因。
     *
     * @param published 待下发的上线规则记录
     * @param snapshot 制品冻结的依赖信息，旧协议缺失时按项目变量保守判断
     */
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
                if (field != null && field.referencesValue()) {
                    published.setRequiresServerExecution(true);
                    published.setServerExecutionReason("包含需服务端绑定的对象来源变量");
                    return;
                }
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

    /**
     * 为旧版同步逻辑尝试加载规则定义，避免读取异常中断兼容检查。
     *
     * @param definitionId 规则定义主键
     * @return 规则定义，服务缺失、目标为空或读取异常时为 null
     */
    private com.hengshucredit.rule.model.entity.RuleDefinition safeDefinition(Long definitionId) {
        if (definitionService == null || definitionId == null) return null;
        try {
            return definitionService.getById(definitionId);
        } catch (RuntimeException ignored) {
            // 同步单测或无持久化预览上下文可能没有 Mapper；不阻断规则同步。
            return null;
        }
    }

    /**
     * 将已验证身份转换为全局或指定项目范围，机构身份不能使用同步接口。
     *
     * @param request 携带已核验业务身份的 HTTP 请求
     * @return 可用同步范围，缺少项目或使用机构凭据时为空
     */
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

    /**
     * 通过发布记录中的定义主键查找规则实际归属，不按项目编码猜测。
     *
     * @param published 待下发的上线规则记录
     * @return 定义所属项目主键，无法确定时为空
     */
    private Long resolveDefinitionProjectId(RulePublished published) {
        if (published == null || published.getDefinitionId() == null || definitionService == null) return null;
        RuleDefinition definition = definitionService.getById(published.getDefinitionId());
        if (definition == null) return null;
        return definition.getProjectId() == null && "GLOBAL".equals(definition.getScope()) ? Long.valueOf(0) : definition.getProjectId();
    }

    /**
     * 核对请求项目与普通项目凭据是否一致。
     *
     * @param requestedProjectId 请求路径中的项目主键
     * @param tokenProjectId 凭据绑定项目主键
     * @return 两个主键均非空且相等时为 true
     */
    static boolean isAuthorizedProject(Long requestedProjectId, Long tokenProjectId) {
        return requestedProjectId != null && tokenProjectId != null && requestedProjectId.equals(tokenProjectId);
    }

    /**
     * 读取请求属性中以数字或字符串提供的项目主键。
     *
     * @param value 项目主键属性，非空文本须为十进制整数
     * @return 转换后的长整数，不支持的类型或空字符串返回 null
     */
    private static Long asLong(Object value) {
        if (value instanceof Number) {
            return ((Number) value).longValue();
        }
        if (value instanceof String && !((String) value).isEmpty()) {
            return Long.valueOf((String) value);
        }
        return null;
    }

    /** 当前同步请求的可见范围，区分全局身份与仅可访问指定项目的凭据。 */
    private static class ProjectScope {
        private final Long projectId;
        private final boolean global;

        /**
         * 从可信鉴权上下文创建同步范围。
         *
         * @param projectId 项目凭据绑定的主键，全局身份可为空
         * @param global 是否为全局同步身份
         */
        private ProjectScope(Long projectId, boolean global) {
            this.projectId = projectId;
            this.global = global;
        }
    }
}
