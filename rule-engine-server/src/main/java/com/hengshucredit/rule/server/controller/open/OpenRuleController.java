package com.hengshucredit.rule.server.controller.open;

import com.hengshucredit.rule.server.service.ExecutionDispatch;
import com.hengshucredit.rule.server.service.ExecutionQueue;
import com.hengshucredit.rule.server.service.ExecutionOrderResult;
import com.hengshucredit.rule.server.service.HttpExecutionReceipts;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.openapi.OpenOrderResponse;

import static com.hengshucredit.rule.server.openapi.OpenOrderResponse.outputValues;
import com.hengshucredit.rule.server.auth.ProjectExecutionGuard;

import com.hengshucredit.rule.core.trace.TraceIdGenerator;
import com.hengshucredit.rule.core.engine.ExecutionCapacityException;
import com.hengshucredit.rule.model.dto.RuleResult;
import com.hengshucredit.rule.model.PlatformCode;
import com.hengshucredit.rule.server.auth.ProjectAuthContext;
import com.hengshucredit.rule.server.openapi.OpenApiContract;
import com.hengshucredit.rule.server.openapi.OpenApiContractService;
import com.hengshucredit.rule.server.openapi.OpenApiException;
import com.hengshucredit.rule.server.openapi.OpenApiStatus;
import com.hengshucredit.rule.server.openapi.OpenApiStatuses;
import com.hengshucredit.rule.server.openapi.OpenRequestMapper;
import com.hengshucredit.rule.server.openapi.OpenResponseRenderer;
import com.hengshucredit.rule.server.service.OpenRuleExecutionExecutor;
import com.hengshucredit.rule.server.service.FieldValidationException;
import com.hengshucredit.rule.server.service.FieldValidationViolation;
import com.hengshucredit.rule.server.service.RuleFieldValidationService;
import com.hengshucredit.rule.server.service.RuleExecuteService;
import com.hengshucredit.rule.server.service.RuleIdempotencyService;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import jakarta.annotation.Resource;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 按已发布的开放接口契约映射请求、校验字段并执行规则。携带回执键时记录请求摘要和冻结契约，以便重试时按原契约响应。 */
@RestController
@RequestMapping("/api/rule/openapi")
public class OpenRuleController {

    @Resource
    private OpenApiContractService contractService;

    @Resource
    private OpenRequestMapper requestMapper;

    @Resource
    private OpenResponseRenderer responseRenderer;

    @Resource
    private RuleExecuteService executeService;

    @Resource
    private OpenRuleExecutionExecutor executionExecutor;

    @Resource
    private RuleFieldValidationService fieldValidationService;

    @Resource
    private RuleIdempotencyService idempotencyService;
    @Resource private ExecutionQueue executionQueue;
    @Resource private HttpExecutionReceipts receipts;

    /**
     * 核对调用凭据和规则授权，按契约映射输入。重放时验证请求摘要，只有取得执行资格后才运行新订单。
     *
     * @param ruleCode 调用方使用的原始规则编码
     * @param body 按开放接口契约读取的业务报文
     * @param headers 调用方提交的 HTTP 请求头
     * @param request 携带已验证项目或机构身份的请求
     * @return 按接口契约生成的 HTTP 响应，含已完成结果、等待状态或错误
     */
    @PostMapping("/{ruleCode}")
    public ResponseEntity<Object> execute(@PathVariable String ruleCode,
                                          @RequestBody(required = false) Object body,
                                          @RequestHeader HttpHeaders headers,
                                          HttpServletRequest request) {
        OpenApiContractService.ResolvedContract resolved = null;
        String traceId = null;
        RuleIdempotencyService.Decision activeIdempotency = null;
        ProjectAuthContext authContext = ProjectAuthContext.from(request);
        boolean admitted = false;
        ProjectAuthContext admissionCaller = authContext;
        ProjectExecutionGuard.Permit permit = null;
        try {
            if (authContext == null) {
                throw new OpenApiException(OpenApiStatuses.productUnauthorized());
            }
            var submission = new OpenSubmission();
            String key = HttpExecutionReceipts.key(headers.getFirst(HttpExecutionReceipts.HEADER), authContext, "OPEN", ruleCode);
            RuleIdempotencyService.Decision idempotency;
            try {
                if (key == null) idempotency = prepare(submission, authContext, headers, body, ruleCode);
                else {
                    String authCode = headers.getFirst("X-Auth-Code");
                    if (authCode == null || !authCode.trim().equals(authContext.getAuthCode()))
                        throw new OpenApiException(OpenApiStatuses.productUnauthorized());
                    idempotency = receipts.accept(key, authContext, () -> {
                        var decision = prepare(submission, authContext, headers, body, ruleCode);
                        var contract = submission.contract;
                        var frozen = new OpenOrderResponse(contract.getPublished().getOpenApiConfigJson(), contract.getOutputReferences());
                        Long id = decision.getStatus() == RuleIdempotencyService.Status.CONFLICT ? null : decision.state().id();
                        return new HttpExecutionReceipts.Registration<>(decision, openDigest(contract.getContract(), headers, body),
                                id, null, CanonicalJson.write(frozen));
                    });
                }
            } catch (HttpExecutionReceipts.Replay replay) {
                var receipt = replay.receipt();
                traceId = receipt.trace();
                submission.contract = OpenOrderResponse.restore(receipt.contract());
                var contract = submission.contract.getContract();
                if (!receipt.digest().equals(openDigest(contract, headers, body)))
                    return render(contract, new OpenApiStatus(PlatformCode.IDEMPOTENCY_CONFLICT, null), traceId,
                            errorValues("幂等键已被其他请求使用且请求内容不同"));
                idempotency = idempotencyService.replay(traceId);
            } finally {
                resolved = submission.contract;
            }
            var caller = submission.caller;
            admissionCaller = caller;
            if (traceId == null) traceId = traceId(resolved);
            Map<String,Object> params = submission.params;
            if (idempotency != null && hasText(idempotency.getRootTraceId())) traceId = idempotency.getRootTraceId();
            activeIdempotency = idempotency != null && idempotency.isClaimed() ? idempotency : null;
            if (idempotency == null) {
                OpenApiContractService.ResolvedContract executionContract = resolved;
                RuleResult result = executionExecutor.execute(() -> executeService.executePublished(
                        executionContract.getPublished(), params, executionContract.executionProjectId(),
                        "OPEN_API", caller,
                        executionContract.getContract().isRecordTrace()
                                || executionContract.getContract().isReturnTrace(),
                        executionContract.getContract().isRecordTrace()));
                if (hasText(result.getTraceId())) traceId = result.getTraceId();
                OpenApiStatus status = statusForResult(result);
                return render(resolved.getContract(), status,
                        traceId, result.isSuccess() ? outputValues(resolved, result) : errorValues(result));
            }
            var saved = storedResponse(resolved, idempotency, traceId);
            if (saved != null) return saved;
            OpenApiContractService.ResolvedContract executionContract = resolved;
            if (executionQueue != null) {
                admitted = executionQueue.enter(caller);
                if (!admitted) return deferOpen(resolved, traceId);
                permit = executionQueue.permit(authContext);
                idempotency = idempotencyService.resumeAccepted(idempotency.state(), resolved.getPublished(), params);
                if (!idempotency.isClaimed()) return storedResponse(resolved, idempotencyService.replay(traceId), traceId);
                activeIdempotency = idempotency;
            }
            var decision = idempotency;
            java.util.function.Supplier<RuleResult> run = () -> idempotencyService.withDecision(decision,
                    () -> executeService.executePublished(
                            executionContract.getPublished(), params, executionContract.executionProjectId(),
                            "OPEN_API", caller,
                            executionContract.getContract().isRecordTrace()
                                    || executionContract.getContract().isReturnTrace(),
                            executionContract.getContract().isRecordTrace()));
            RuleResult result = executionQueue == null ? executionExecutor.execute(run::get) : run.get();
            if (hasText(result.getTraceId())) traceId = result.getTraceId();
            idempotencyService.complete(idempotency, result, null);
            activeIdempotency = null;
            if (!result.isSuccess()) {
                return render(resolved.getContract(), statusForResult(result), traceId, errorValues(result));
            }
            return render(resolved.getContract(), OpenApiStatuses.success(),
                    traceId, outputValues(resolved, result));
        } catch (ProjectExecutionGuard.Rejected busy) {
            return deferOpen(resolved, traceId);
        } catch (OpenRuleExecutionExecutor.TimedOut e) {
            if (!releasedWithoutUncertainty(activeIdempotency, e.getMessage())) return uncertain(resolved, traceId);
            return renderSafely(resolved, OpenApiStatuses.requestTimeout(),
                    traceId, errorValues("请求处理超时"));
        } catch (OpenRuleExecutionExecutor.Busy e) {
            if (!releasedWithoutUncertainty(activeIdempotency, e.getMessage())) return uncertain(resolved, traceId);
            return renderSafely(resolved, OpenApiStatuses.qpsConcurrencyExceeded(),
                    traceId, errorValues("QPS 或并发超过限制"));
        } catch (OpenApiException e) {
            if (!releasedWithoutUncertainty(activeIdempotency, e.getMessage())) return uncertain(resolved, traceId);
            return renderSafely(resolved, e.getStatus(), traceId, errorValues(e.getMessage()));
        } catch (com.hengshucredit.rule.model.PlatformException denied) {
            if (!releasedWithoutUncertainty(activeIdempotency, denied.getMessage())) return uncertain(resolved, traceId);
            return renderSafely(resolved, new OpenApiStatus(denied.platformStatus(), denied.getDetail()), traceId, errorValues(denied.getDetail()));
        } catch (FieldValidationException e) {
            if (!releasedWithoutUncertainty(activeIdempotency, e.getMessage())) return uncertain(resolved, traceId);
            return renderSafely(resolved, OpenApiStatuses.parameterValidation(e.getMessage()),
                    traceId, validationErrorValues(e));
        } catch (RuntimeException e) {
            if (!releasedWithoutUncertainty(activeIdempotency, e.getMessage())) return uncertain(resolved, traceId);
            ExecutionCapacityException capacity = ExecutionCapacityException.find(e);
            if (capacity != null) {
                return renderSafely(resolved, capacityStatus(capacity.getMessage()), traceId, errorValues(capacity));
            }
            if (e instanceof IllegalArgumentException) {
                return renderSafely(resolved, OpenApiStatuses.parameterValidation(
                        safeMessage(e.getMessage(), "入参校验失败")), traceId, errorValues(e.getMessage()));
            }
            return renderSafely(resolved, OpenApiStatuses.systemError(),
                    traceId, errorValues("系统执行异常"));
        } finally {
            if (permit != null) permit.close();
            if (admitted) executionQueue.leave(admissionCaller);
        }
    }

    /**
     * 对已完成、冲突或执行中的请求直接构建响应，避免重复运行。
     *
     * @param resolved 本次请求解析出的发布契约与字段引用
     * @param decision 当前请求的幂等判定及持久化执行状态
     * @param traceId 逻辑执行的根追踪号
     * @return 可复用的响应，需要继续进入执行流程时为 null
     */
    private ResponseEntity<Object> storedResponse(OpenApiContractService.ResolvedContract resolved,
                                                 RuleIdempotencyService.Decision decision, String traceId) {
        if (decision.getStatus() == RuleIdempotencyService.Status.COMPLETED) {
            var original = decision.state() == null ? null : decision.state().dispatch();
            if (original != null && original.openContract() && original.openResponse() != null)
                resolved = OpenOrderResponse.restore(original.openResponse());
            RuleResult cached = decision.getResult();
            return render(resolved.getContract(), statusForResult(cached), hasText(cached.getTraceId()) ? cached.getTraceId() : traceId,
                    cached.isSuccess() ? outputValues(resolved, cached) : errorValues(cached));
        }
        if (decision.getStatus() == RuleIdempotencyService.Status.CONFLICT)
            return render(resolved.getContract(), new OpenApiStatus(PlatformCode.IDEMPOTENCY_CONFLICT, null),
                    traceId, errorValues("幂等键已被其他请求使用且请求内容不同"));
        if (decision.getStatus() != RuleIdempotencyService.Status.IN_PROGRESS) return null;
        var state = decision.state();
        if (state != null && !"PENDING".equals(ExecutionOrderResult.disposition(state.status(), state.leaseUntil()))) {
            var failure = ExecutionOrderResult.failure("SUCCEEDED".equals(state.status()) ? "OUTCOME_UNKNOWN" : state.status(),
                    traceId, state.attemptNo(), state.errorMessage());
            return render(resolved.getContract(), new OpenApiStatus(failure.status(), failure.getDetail()),
                    traceId, errorValues(failure.getDetail()));
        }
        return render(resolved.getContract(), new OpenApiStatus(PlatformCode.EXECUTION_IN_PROGRESS, null),
                traceId, errorValues(state == null ? "相同幂等键的请求正在执行" : "订单状态 " + state.status()));
    }

    /** 开放接口提交期间的临时信息，保存分派前解析出的契约、入参和实际执行身份。 */
    private static final class OpenSubmission {
        OpenApiContractService.ResolvedContract contract;
        Map<String,Object> params;
        ProjectAuthContext caller;
    }

    /**
     * 解析规则契约，核验机构执行范围，映射和验证输入后登记幂等状态。
     *
     * @param submission 原地写入本次实际契约、调用人和参数的对象
     * @param auth 鉴权阶段确认的请求身份
     * @param headers 调用方提交的 HTTP 请求头
     * @param body 按开放接口契约读取的业务报文
     * @param ruleCode 调用方使用的原始规则编码
     * @return 幂等受理判定，服务未配置时为 null
     */
    private RuleIdempotencyService.Decision prepare(OpenSubmission submission, ProjectAuthContext auth, HttpHeaders headers,
                                                    Object body, String ruleCode) {
        var resolved = contractService.resolve(auth.getAuthId(), headers.getFirst("X-Auth-Code"), ruleCode);
        submission.contract = resolved;
        if (auth.isInstitutionAccess() && !auth.canAccessResourceProject(resolved.executionProjectId()))
            throw new OpenApiException(OpenApiStatuses.requestProductUnauthorized());
        submission.caller = auth.isInstitutionAccess() ? auth.withExecutionProject(resolved.executionProjectId()) : auth;
        submission.params = requestMapper.map(resolved.getContract(), body, firstHeaders(headers), resolved.getInputReferences());
        fieldValidationService.validateInputFields(resolved.getInputFields(), submission.params);
        var dispatch = ExecutionDispatch.open(auth, resolved);
        return idempotencyService == null ? null : idempotencyService.submit(resolved.getPublished(), resolved.executionProjectId(),
                submission.params, dispatch, executionQueue != null);
    }

    /**
     * 从请求体与契约映射的请求头首值生成摘要，请求头名转小写并排序。
     *
     * @param contract 控制响应和字段映射的接口契约
     * @param headers 调用方提交的 HTTP 请求头
     * @param body 按开放接口契约读取的业务报文
     * @return 用于识别回执重放内容变化的请求摘要
     */
    private String openDigest(OpenApiContract contract, HttpHeaders headers, Object body) {
        Map<String,String> mappedHeaders = new java.util.TreeMap<>();
        for (var mapping : contract.getRequestMappings()) {
            if ("HEADER".equalsIgnoreCase(mapping.getSourceType())) {
                String name = mapping.getSourcePath().trim().toLowerCase(java.util.Locale.ROOT);
                mappedHeaders.put(name, headers.getFirst(name));
            }
        }
        return HttpExecutionReceipts.requestDigest(java.util.Arrays.asList(body, mappedHeaders));
    }

    /**
     * 即时执行容量不足时把已受理规则交给队列延后处理。
     *
     * @param resolved 本次请求解析出的发布契约与字段引用
     * @param traceId 逻辑执行的根追踪号
     * @return 按原契约返回的待完成响应，调用方可按追踪号查询
     */
    private ResponseEntity<Object> deferOpen(OpenApiContractService.ResolvedContract resolved, String traceId) {
        executionQueue.defer(false, traceId);
        return render(resolved.getContract(), new OpenApiStatus(PlatformCode.RESULT_PENDING, null), traceId,
                errorValues("订单已接收，可按追踪号查询执行结果"));
    }

    /**
     * 异常退出时释放已领取的幂等状态并清理上下文，检查订单是否仍有待核实的分派记录。
     *
     * @param decision 当前请求的幂等判定及持久化执行状态
     * @param message 记录到释放操作中的错误说明
     * @return 无判定或释放后没有分派记录时为 true，释放异常时为 false
     */
    private boolean releasedWithoutUncertainty(RuleIdempotencyService.Decision decision, String message) {
        if (decision == null) return true;
        try {
            idempotencyService.release(decision, hasText(message) ? message : "规则执行异常");
            return decision.state() == null || decision.state().dispatchJson() == null;
        } catch (RuntimeException unavailable) {
            return false;
        } finally { idempotencyService.clear(decision); }
    }

    /**
     * 无法确认订单结果时提示调用方按追踪号核对。
     *
     * @param resolved 本次请求解析出的发布契约与字段引用
     * @param trace 当前订单的根追踪号
     * @return 带 EXECUTION_UNKNOWN 状态的安全响应
     */
    private ResponseEntity<Object> uncertain(OpenApiContractService.ResolvedContract resolved, String trace) {
        return renderSafely(resolved, new OpenApiStatus(PlatformCode.EXECUTION_UNKNOWN, "暂时无法确认订单结果，请按追踪号核实"),
                trace, errorValues("订单状态待核实"));
    }

    /**
     * 从领域执行结果提取平台状态与具体原因。
     *
     * @param result 规则引擎返回的执行结果
     * @return 供开放接口渲染的状态对象
     */
    private OpenApiStatus statusForResult(RuleResult result) {
        return new OpenApiStatus(result.platformStatus(), result.platformDetail());
    }

    /**
     * 为容量不足构建统一错误，并为缺失原因提供默认提示。
     *
     * @param message 服务端返回的限制原因
     * @return 容量限制状态及可展示说明
     */
    private OpenApiStatus capacityStatus(String message) {
        return new OpenApiStatus(PlatformCode.CAPACITY_EXCEEDED, safeMessage(message, "执行资源容量不足，请稍后重试"));
    }

    /**
     * 优先按当前契约生成响应，契约缺失或渲染失败时采用默认契约，缺少追踪号时补发。
     *
     * @param resolved 本次请求解析出的发布契约与字段引用
     * @param status 待返回的平台状态与本次说明
     * @param traceId 逻辑执行的根追踪号
     * @param values 响应模板可用的业务值或错误属性
     * @return 携带追踪号的 HTTP 响应
     */
    private ResponseEntity<Object> renderSafely(OpenApiContractService.ResolvedContract resolved,
                                                OpenApiStatus status, String traceId,
                                                Map<String, Object> values) {
        OpenApiContract contract = resolved == null ? contractService.defaultContract() : resolved.getContract();
        String actualTraceId = hasText(traceId) ? traceId : fallbackTraceId(resolved);
        try {
            return render(contract, status, actualTraceId, values);
        } catch (RuntimeException ignored) {
            return render(contractService.defaultContract(), status, actualTraceId, values);
        }
    }

    /**
     * 按契约输出状态、头和正文，限流时补充重试秒数及对应资源或队列信息。
     *
     * @param contract 控制响应和字段映射的接口契约
     * @param status 待返回的平台状态与本次说明
     * @param traceId 逻辑执行的根追踪号
     * @param values 响应模板可用的业务值或错误属性
     * @return 包含 HTTP 状态和渲染结果的完整响应
     */
    private ResponseEntity<Object> render(OpenApiContract contract, OpenApiStatus status,
                                          String traceId, Map<String, Object> values) {
        OpenResponseRenderer.RenderedResponse rendered = responseRenderer.render(contract, status, traceId, values);
        HttpHeaders responseHeaders = new HttpHeaders();
        rendered.getHeaders().forEach(responseHeaders::set);
        if (status.getHttpStatus() == 429) {
            Object retryAfter = values.get("error.retryAfterMs");
            long retryAfterMs = retryAfter instanceof Number number && number.longValue() > 0
                    ? number.longValue() : ExecutionCapacityException.RETRY_AFTER_MS;
            responseHeaders.set("Retry-After", String.valueOf((retryAfterMs - 1) / 1000 + 1));
            ExecutionCapacityException.Resource capacity = ExecutionCapacityException.Resource.fromCode(
                    values.get("error.capacityResource"));
            if (capacity != null) {
                responseHeaders.set("X-Rule-Limit-Name", capacity.getLimitName());
                responseHeaders.remove("X-Rule-Queue-Depth");
            } else {
                responseHeaders.set("X-Rule-Queue-Depth", String.valueOf(
                        executionExecutor.snapshot().getOrDefault("queueDepth", 0)));
                responseHeaders.set("X-Rule-Limit-Name",
                        OpenApiStatuses.QPS_CONCURRENCY_EXCEEDED.equals(status.getCode())
                                ? "open-execution-queue" : "project-quota");
            }
        }
        return ResponseEntity.status(rendered.getHttpStatus()).headers(responseHeaders).body(rendered.getBody());
    }

    /**
     * 将单条失败说明放入开放接口模板可读取的错误位置。
     *
     * @param message 本次调用的具体错误
     * @return 含错误说明的模板参数
     */
    private Map<String, Object> errorValues(String message) {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("error.message", message);
        return values;
    }

    /**
     * 将执行失败原因和容量限制信息提供给响应模板。
     *
     * @param result 规则引擎返回的执行结果
     * @return 包含错误提示、资源编码和建议重试时间的映射
     */
    private Map<String, Object> errorValues(RuleResult result) {
        Map<String, Object> values = errorValues(result.getErrorMessage());
        values.put("error.capacityResource", result.getCapacityResource());
        values.put("error.retryAfterMs", result.getRetryAfterMs());
        return values;
    }

    /**
     * 从容量异常提取资源及退避建议，供限流响应使用。
     *
     * @param capacity 执行资源不足时抛出的异常
     * @return 可写入限流响应的错误信息
     */
    private Map<String, Object> errorValues(ExecutionCapacityException capacity) {
        Map<String, Object> values = errorValues(capacity.getMessage());
        values.put("error.capacityResource", capacity.getResource().name());
        values.put("error.retryAfterMs", ExecutionCapacityException.RETRY_AFTER_MS);
        return values;
    }

    /**
     * 提取首个违规字段和校验规则的标识，同时保留完整违规清单。
     *
     * @param exception 请求输入字段校验异常
     * @return 供模板展示的校验错误映射
     */
    private Map<String, Object> validationErrorValues(FieldValidationException exception) {
        Map<String, Object> values = errorValues(exception.getMessage());
        FieldValidationViolation first = exception.getFirstViolation();
        if (first != null) {
            values.put("error.field", first.getField());
            values.put("error.validationId", first.getValidationId());
            values.put("error.validationCode", first.getValidationCode());
            values.put("error.validationName", first.getValidationName());
        }
        values.put("error.violations", exception.getViolations());
        return values;
    }

    /**
     * 将多值 HTTP 请求头转换为字段映射使用的单值表。
     *
     * @param headers 调用方提交的 HTTP 请求头
     * @return 各请求头对应的首个值，缺少请求头时为空映射
     */
    private Map<String, String> firstHeaders(HttpHeaders headers) {
        Map<String, String> result = new LinkedHashMap<>();
        if (headers == null) return result;
        for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
            List<String> values = entry.getValue();
            result.put(entry.getKey(), values == null || values.isEmpty() ? null : values.get(0));
        }
        return result;
    }

    /**
     * 根据已解析契约的规则与项目归属创建本次追踪标识。
     *
     * @param resolved 本次请求解析出的发布契约与字段引用
     * @return 新生成的接口执行追踪号
     */
    private String traceId(OpenApiContractService.ResolvedContract resolved) {
        return resolved.newTraceId();
    }

    /**
     * 为尚未完成契约解析的错误响应补充追踪号。
     *
     * @param resolved 本次请求解析出的发布契约与字段引用
     * @return 优先按契约分配，缺失时生成全局接口追踪号
     */
    private String fallbackTraceId(OpenApiContractService.ResolvedContract resolved) {
        return resolved == null
                ? TraceIdGenerator.generate("AP", "G", TraceIdGenerator.GLOBAL_SCOPE_CODE)
                : traceId(resolved);
    }

    /**
     * 为可空的异常文本选择默认提示。
     *
     * @param value 原始错误说明
     * @param fallback 没有说明时使用的文字
     * @return 有内容时保留原文，否则采用备用提示
     */
    private String safeMessage(String value, String fallback) {
        return hasText(value) ? value : fallback;
    }

    /**
     * 判断可选追踪号或提示是否含有效文字。
     *
     * @param value 待检查的可空文本
     * @return 去除首尾空白后仍有内容时为 true
     */
    private boolean hasText(String value) {
        return value != null && !value.trim().isEmpty();
    }
}
