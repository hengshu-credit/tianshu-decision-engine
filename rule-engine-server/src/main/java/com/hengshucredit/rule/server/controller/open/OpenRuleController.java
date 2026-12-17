package com.hengshucredit.rule.server.controller.open;

import com.hengshucredit.rule.server.service.ExecutionDispatch;
import com.hengshucredit.rule.server.service.ExecutionQueue;
import com.hengshucredit.rule.server.service.ExecutionOrderResult;
import com.hengshucredit.rule.server.service.HttpExecutionReceipts;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.openapi.OpenApiContractCodec;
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
                        var frozen = new FrozenOpen(contract.getPublished().getOpenApiConfigJson(), contract.getOutputReferences());
                        Long id = decision.getStatus() == RuleIdempotencyService.Status.CONFLICT ? null : decision.state().id();
                        return new HttpExecutionReceipts.Registration<>(decision, openDigest(contract.getContract(), headers, body),
                                id, null, CanonicalJson.write(frozen));
                    });
                }
            } catch (HttpExecutionReceipts.Replay replay) {
                var receipt = replay.receipt();
                traceId = receipt.trace();
                var frozen = CanonicalJson.readSnapshot(receipt.contract(), FrozenOpen.class);
                var contract = OpenApiContractCodec.parse(frozen.config());
                submission.contract = new OpenApiContractService.ResolvedContract(null, null, null, contract,
                        List.of(), Map.of(), frozen.outputs());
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

    private ResponseEntity<Object> storedResponse(OpenApiContractService.ResolvedContract resolved,
                                                 RuleIdempotencyService.Decision decision, String traceId) {
        if (decision.getStatus() == RuleIdempotencyService.Status.COMPLETED) {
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

    private static final class OpenSubmission {
        OpenApiContractService.ResolvedContract contract;
        Map<String,Object> params;
        ProjectAuthContext caller;
    }
    private record FrozenOpen(String config, Map<String,String> outputs) {}

    private RuleIdempotencyService.Decision prepare(OpenSubmission submission, ProjectAuthContext auth, HttpHeaders headers,
                                                    Object body, String ruleCode) {
        var resolved = contractService.resolve(auth.getAuthId(), headers.getFirst("X-Auth-Code"), ruleCode);
        submission.contract = resolved;
        if (auth.isInstitutionAccess() && !auth.canAccessResourceProject(resolved.executionProjectId()))
            throw new OpenApiException(OpenApiStatuses.requestProductUnauthorized());
        submission.caller = auth.isInstitutionAccess() ? auth.withExecutionProject(resolved.executionProjectId()) : auth;
        submission.params = requestMapper.map(resolved.getContract(), body, firstHeaders(headers), resolved.getInputReferences());
        fieldValidationService.validateInputFields(resolved.getInputFields(), submission.params);
        var dispatch = ExecutionDispatch.open(auth, resolved.getContract().isRecordTrace() || resolved.getContract().isReturnTrace(),
                resolved.getContract().isRecordTrace());
        return idempotencyService == null ? null : idempotencyService.submit(resolved.getPublished(), resolved.executionProjectId(),
                submission.params, dispatch, executionQueue != null);
    }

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

    private ResponseEntity<Object> deferOpen(OpenApiContractService.ResolvedContract resolved, String traceId) {
        executionQueue.defer(false, traceId);
        return render(resolved.getContract(), new OpenApiStatus(PlatformCode.RESULT_PENDING, null), traceId,
                errorValues("订单已接收，可按追踪号查询执行结果"));
    }

    private boolean releasedWithoutUncertainty(RuleIdempotencyService.Decision decision, String message) {
        if (decision == null) return true;
        try {
            idempotencyService.release(decision, hasText(message) ? message : "规则执行异常");
            return decision.state() == null || decision.state().dispatchJson() == null;
        } catch (RuntimeException unavailable) {
            return false;
        } finally { idempotencyService.clear(decision); }
    }

    private ResponseEntity<Object> uncertain(OpenApiContractService.ResolvedContract resolved, String trace) {
        return renderSafely(resolved, new OpenApiStatus(PlatformCode.EXECUTION_UNKNOWN, "暂时无法确认订单结果，请按追踪号核实"),
                trace, errorValues("订单状态待核实"));
    }

    private OpenApiStatus statusForResult(RuleResult result) {
        return new OpenApiStatus(result.platformStatus(), result.platformDetail());
    }

    private OpenApiStatus capacityStatus(String message) {
        return new OpenApiStatus(PlatformCode.CAPACITY_EXCEEDED, safeMessage(message, "执行资源容量不足，请稍后重试"));
    }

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

    private Map<String, Object> outputValues(OpenApiContractService.ResolvedContract resolved, RuleResult result) {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("result", result.getResult());
        values.put("revisionId", result.getRevisionId());
        values.put("artifactDigest", result.getArtifactDigest());
        values.put("executionStatus", result.getExecutionStatus());
        values.put("attemptNo", result.getAttemptNo());
        values.put("resumed", result.isResumed());
        values.put("reusedCount", result.getReusedCount());
        values.put("reexecutedCount", result.getReexecutedCount());
        for (Map.Entry<String, String> entry : resolved.getOutputReferences().entrySet()) {
            values.put("output." + entry.getKey().replace(':', '.'), readPath(result.getResult(), entry.getValue()));
        }
        Map<String, Object> response = new LinkedHashMap<>();
        for (OpenApiContract.ResponseMapping mapping : resolved.getContract().getResponseMappings()) {
            String reference = OpenRequestMapper.referenceKey(
                    mapping.getSourceRefType(), mapping.getSourceVarId());
            String sourcePath = resolved.getOutputReferences().get(reference);
            response.put(mapping.getTargetField(), readPath(result.getResult(), sourcePath));
        }
        values.put("response", response);
        if (resolved.getContract().isReturnTrace()) values.put("trace", result.getTraces());
        return values;
    }

    private Object readPath(Object root, String path) {
        if (!(root instanceof Map) || !hasText(path)) return null;
        Map<?, ?> map = (Map<?, ?>) root;
        if (map.containsKey(path)) return map.get(path);
        Object current = root;
        for (String part : path.split("\\.")) {
            if (!(current instanceof Map) || !((Map<?, ?>) current).containsKey(part)) return null;
            current = ((Map<?, ?>) current).get(part);
        }
        return current;
    }

    private Map<String, Object> errorValues(String message) {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("error.message", message);
        return values;
    }

    private Map<String, Object> errorValues(RuleResult result) {
        Map<String, Object> values = errorValues(result.getErrorMessage());
        values.put("error.capacityResource", result.getCapacityResource());
        values.put("error.retryAfterMs", result.getRetryAfterMs());
        return values;
    }

    private Map<String, Object> errorValues(ExecutionCapacityException capacity) {
        Map<String, Object> values = errorValues(capacity.getMessage());
        values.put("error.capacityResource", capacity.getResource().name());
        values.put("error.retryAfterMs", ExecutionCapacityException.RETRY_AFTER_MS);
        return values;
    }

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

    private Map<String, String> firstHeaders(HttpHeaders headers) {
        Map<String, String> result = new LinkedHashMap<>();
        if (headers == null) return result;
        for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
            List<String> values = entry.getValue();
            result.put(entry.getKey(), values == null || values.isEmpty() ? null : values.get(0));
        }
        return result;
    }

    private String traceId(OpenApiContractService.ResolvedContract resolved) {
        return resolved.newTraceId();
    }

    private String fallbackTraceId(OpenApiContractService.ResolvedContract resolved) {
        return resolved == null
                ? TraceIdGenerator.generate("AP", "G", TraceIdGenerator.GLOBAL_SCOPE_CODE)
                : traceId(resolved);
    }

    private String safeMessage(String value, String fallback) {
        return hasText(value) ? value : fallback;
    }

    private boolean hasText(String value) {
        return value != null && !value.trim().isEmpty();
    }
}
