package com.hengshucredit.rule.runtime;

import com.hengshucredit.rule.core.trace.ServiceTrace;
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

    /**
     * 由运行时容器注入已配置的执行入口。
     *
     * @param executor 接收规则编码与请求的本机 SDK 执行函数
     * @param env 提供允许运行的规则范围和接入令牌
     */
    public RuntimeController(BiFunction<String, com.hengshucredit.rule.model.RuleExecutionRequest, RuleResult> executor, Environment env) {
        this.executor = executor;
        this.access = new RuntimeAccess(env);
    }

    /**
     * sdk 配置下的本机执行入口。先验证接入身份和规则范围，再交给本机 SDK。
     *
     * @param ruleCode URL 路径中的规则编码
     * @param header Authorization 头，值为 Bearer 加空格和运行时接入令牌
     * @param body 与 RuleExecutionRequest 共用的请求体，示例为 {@code {"params":{},"traceEnabled":false}}
     * @return 按领域状态选择 HTTP 状态，存在追踪号时写入 X-Trace-Id。429 的 Retry-After 按秒向上取整
     */
    @PostMapping("/execute/{ruleCode}")
    public ResponseEntity<?> execute(@PathVariable String ruleCode,
                                     @RequestHeader(value = "Authorization", defaultValue = "") String header,
                                     @RequestBody Map<String, Object> body) {
        access.authenticate(header);
        access.authorize(ruleCode);
        RuleExecutionRequest input = RuleExecutionRequest.fromBody(body);
        RuleResult result = executor.apply(ruleCode, input);
        ServiceTrace.result(result, null);
        ApiResponse<RuleResult> response = ApiResponse.ok(result);
        var builder = ResponseEntity.status(response.status().httpStatus());
        if (result.getTraceId() != null) builder.header("X-Trace-Id", result.getTraceId());
        if (response.status().httpStatus() == 429) builder.header("Retry-After", String.valueOf(
                result.getRetryAfterMs() == null ? 1 : Math.max(1, (result.getRetryAfterMs() + 999) / 1000)));
        return builder.body(response);
    }

}
