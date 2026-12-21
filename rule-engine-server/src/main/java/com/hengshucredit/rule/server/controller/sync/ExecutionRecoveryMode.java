package com.hengshucredit.rule.server.controller.sync;

import com.hengshucredit.rule.server.openapi.OpenApiContract;
import jakarta.servlet.http.HttpServletRequest;

/** 标准规则、分流执行共用的 HTTP 外数恢复选项。 */
final class ExecutionRecoveryMode {
    static final String FIELD = "externalRecoveryMode";
    static final String DEFAULT = "ORIGINAL_ONLY";

    private ExecutionRecoveryMode() {}

    /** 兼容旧 Query 和客户端为可选字段发送的空串，拒绝相互矛盾的计费意图。 */
    static String resolve(Object bodyValue, HttpServletRequest request) {
        String body = validate(bodyValue);
        String query = validate(request.getParameter(FIELD));
        if (body != null && query != null && !body.equals(query)) {
            throw new IllegalArgumentException("请求体与查询参数中的 externalRecoveryMode 不一致");
        }
        if (body != null) return body;
        return query == null ? DEFAULT : query;
    }

    private static String validate(Object value) {
        if (value == null) return null;
        if (!(value instanceof String mode)) throw new IllegalArgumentException("externalRecoveryMode 必须为字符串");
        return mode.isBlank() ? null : OpenApiContract.IdempotencyConfig.requireRecoveryMode(mode);
    }
}
