package com.hengshucredit.rule.server.service;

import com.alibaba.fastjson.JSONObject;
import com.hengshucredit.rule.model.entity.RuleExternalApiConfig;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 供应商在一次异步提交的原始响应里明确返回布尔收费标志。
 *
 * @param stepId 步骤标识
 * @param flagPath 标记路径
 */
record ExternalApiStepBilling(String stepId, String flagPath) {
    static final String MODE = "STEP_RESPONSE";
    private static final Pattern FLAG_PATH = Pattern.compile(
            "response\\.body(?:\\.[\\p{L}_$][\\p{L}\\p{N}_$-]*|\\[\\d+]|\\['[^'\\r\\n]+'\\]|\\[\"[^\"\\r\\n]+\"\\])+");

    /**
     * 读取当前步骤的计费条件。调用入口见 {@code ExternalApiConfigValidator.validate}。
     *
     * @param billing 计费
     * @return 外数接口步骤计费
     */
    static ExternalApiStepBilling from(JSONObject billing) {
        return billing != null && MODE.equalsIgnoreCase(billing.getString("mode"))
                ? new ExternalApiStepBilling(billing.getString("stepId"), billing.getString("flagPath")) : null;
    }

    /**
     * 校验步骤计费配置。
     *
     * @param api 当前接口配置
     */
    void validate(RuleExternalApiConfig api) {
        if (!"ASYNC".equalsIgnoreCase(api.getRequestMode())) throw new IllegalArgumentException("步骤响应计费需要异步 HTTP 接口");
        var steps = ExternalApiRequestPlan.specification(api).getJSONArray("steps");
        boolean eligible = steps != null && steps.toJavaList(JSONObject.class).stream().anyMatch(step ->
                stepId != null && stepId.equals(step.getString("id")) && "HTTP".equals(step.getString("type"))
                        && step.getJSONObject("poll") == null);
        if (!eligible) throw new IllegalArgumentException("请选择有效的非轮询 HTTP 提交步骤作为计费步骤");
        if (flagPath == null || !FLAG_PATH.matcher(flagPath).matches())
            throw new IllegalArgumentException("收费标志须为 response.body 下的单个布尔字段路径");
    }

    /**
     * 根据实际调用结果记录本步骤费用。
     *
     * @param response 本次响应的字段和值
     * @return 本次操作是否成功
     */
    boolean charge(Map<String,Object> response) {
        return Boolean.TRUE.equals(response.get("success")) && !Boolean.TRUE.equals(response.get("cached"))
                && !Boolean.TRUE.equals(response.get("fallback")) && !"COALESCED".equals(response.get("cacheStatus"))
                && Boolean.TRUE.equals(ExternalApiRequestPlan.read(response, flagPath));
    }
}
