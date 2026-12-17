package com.hengshucredit.rule.server.service;

import com.alibaba.fastjson.JSONObject;
import com.hengshucredit.rule.model.entity.RuleExternalApiConfig;
import com.hengshucredit.rule.server.artifact.CanonicalJson;

import java.util.LinkedHashMap;
import java.util.Map;

/** 用已保存的步骤样例走实际响应组装逻辑。忽略未提供样例的前序步骤，不执行请求、鉴权和计费。 */
public final class ExternalStepResponsePreview {
    /** 仅提供静态操作，禁止外部实例化。 */
    private ExternalStepResponsePreview() { }

    /**
     * 预览当前步骤可用于后续引用的响应值。
     *
     * @param service 服务
     * @param api 当前接口配置
     * @param stepId 步骤标识
     * @param sample 样例
     * @return 当前结果
     */
    public static Map<String, Object> preview(ExternalApiInvokeService service, RuleExternalApiConfig api,
                                               String stepId, Map<String, Object> sample) {
        var spec = ExternalApiRequestPlan.specification(api);
        if (spec == null || spec.getIntValue("version") != 2 || !"ASYNC".equals(api.getRequestMode())
                || spec.getJSONArray("steps") == null || stepId == null || stepId.isBlank()) {
            throw new IllegalArgumentException("请指定外数异步链路的请求步骤");
        }
        ExternalApiExecutionConfig.validate(api);
        var steps = spec.getJSONArray("steps").toJavaList(JSONObject.class);
        var target = steps.stream().filter(step -> stepId.equals(step.getString("id"))).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("找不到指定的响应步骤"));
        if (!"HTTP".equals(target.getString("type"))) throw new IllegalArgumentException("只支持预览 HTTP 步骤响应");
        var previous = new LinkedHashMap<String, Object>();
        for (JSONObject step : steps) {
            boolean selected = stepId.equals(step.getString("id"));
            if (!selected && !step.containsKey("responseSample")) continue;
            var original = new LinkedHashMap<String, Object>();
            if (selected) {
                if (!sample.containsKey("body")) throw new IllegalArgumentException("请先提供本步骤的响应样例");
                original.putAll(sample);
            } else {
                original.put("httpStatus", 200);
                original.put("body", step.get("responseSample"));
            }
            var result = new LinkedHashMap<>(original);
            result.put("response", original);
            if ("HTTP".equals(step.getString("type"))) {
                var stage = new RuleExternalApiConfig();
                var branchSpec = new LinkedHashMap<String, Object>();
                branchSpec.put("version", 2);
                branchSpec.put("responseBranches", step.getJSONArray("responseBranches"));
                stage.setExecutionConfig(CanonicalJson.write(branchSpec));
                result.put("steps", previous);
                service.assembleResponse(stage, result);
                result.remove("steps");
            }
            if (selected) {
                result.put("stepId", stepId);
                result.put("networkCalled", false);
                return result;
            }
            previous.put(step.getString("id"), result);
        }
        throw new IllegalArgumentException("找不到指定的响应步骤");
    }
}
