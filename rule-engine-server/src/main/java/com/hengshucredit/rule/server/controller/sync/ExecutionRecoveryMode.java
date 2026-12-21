package com.hengshucredit.rule.server.controller.sync;

import com.hengshucredit.rule.server.openapi.OpenApiContract;

import java.util.Map;
import java.util.function.Predicate;

/** 标准规则、分流执行共用的 HTTP 外数恢复选项。 */
final class ExecutionRecoveryMode {
    static final String FIELD = "externalRecoveryMode";
    static final String DEFAULT = "ORIGINAL_ONLY";

    private ExecutionRecoveryMode() {}

    /** 只读取执行请求的顶层字段，兼容客户端为可选字段发送的空串。 */
    static String resolve(Object value) {
        if (value == null) return DEFAULT;
        if (!(value instanceof String mode)) throw new IllegalArgumentException("externalRecoveryMode 必须为字符串");
        return mode.isBlank() ? DEFAULT : OpenApiContract.IdempotencyConfig.requireRecoveryMode(mode);
    }

    record Resume(Map<String, Object> params, String mode) {}

    /** 旧 SDK 直接提交原业务对象。先核对原单，避免把同名业务字段当作恢复选项。 */
    static Resume resume(Map<String, Object> body, Predicate<Map<String, Object>> matchesOriginal) {
        if (body == null || body.isEmpty()) return new Resume(null, DEFAULT);
        if ((!body.containsKey("params") && !body.containsKey(FIELD)) || matchesOriginal.test(body)) {
            return new Resume(body, DEFAULT);
        }
        if (!java.util.Set.of("params", FIELD).containsAll(body.keySet())) {
            throw new IllegalArgumentException("恢复请求的业务参数应放在 params 内");
        }
        String mode = resolve(body.get(FIELD));
        if (!body.containsKey("params")) return new Resume(null, mode);
        return new Resume(com.hengshucredit.rule.model.RuleExecutionRequest.fromBody(body).getParams(), mode);
    }
}
