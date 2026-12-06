package com.hengshucredit.rule.runtime;

import com.hengshucredit.rule.model.dto.RuleResult;
import com.hengshucredit.rule.model.ApiResponse;
import com.hengshucredit.rule.model.RuleExecutionRequest;
import org.springframework.core.env.Environment;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.function.BiFunction;

/** 单项目正式执行入口；接入令牌和上游项目令牌分别配置，均不返回给调用方。 */
@RestController
@org.springframework.context.annotation.Profile("sdk")
@RequestMapping("/api/rule")
public class RuntimeController {
    private final BiFunction<String, com.hengshucredit.rule.model.RuleExecutionRequest, RuleResult> executor;
    private final RuntimeAccess access;

    public RuntimeController(BiFunction<String, com.hengshucredit.rule.model.RuleExecutionRequest, RuleResult> executor, Environment env) {
        this.executor = executor;
        this.access = new RuntimeAccess(env);
    }

    @PostMapping("/execute/{ruleCode}")
    public ResponseEntity<?> execute(@PathVariable String ruleCode,
                                     @RequestHeader(value = "Authorization", defaultValue = "") String header,
                                     @RequestBody Map<String, Object> body) {
        access.authenticate(header);
        access.authorize(ruleCode);
        RuleExecutionRequest input = RuleExecutionRequest.fromBody(body);
        RuleResult result = executor.apply(ruleCode, input);
        ApiResponse<RuleResult> response = ApiResponse.ok(result);
        var builder = ResponseEntity.status(response.status().httpStatus());
        if (result.getTraceId() != null) builder.header("X-Trace-Id", result.getTraceId());
        if (response.status().httpStatus() == 429) builder.header("Retry-After", String.valueOf(
                result.getRetryAfterMs() == null ? 1 : Math.max(1, (result.getRetryAfterMs() + 999) / 1000)));
        return builder.body(response);
    }

}
