package com.hengshucredit.rule.server.openapi;

import com.hengshucredit.rule.model.PlatformCode;
import com.hengshucredit.rule.model.PlatformException;
import com.hengshucredit.rule.model.dto.RuleResult;
import com.hengshucredit.rule.server.artifact.CanonicalJson;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 冻结开放接口返回给调用方的字段及追踪设置，供异步查单和恢复时还原。
 *
 * @param config 接单时序列化的响应配置
 * @param outputs 输出引用身份到原始结果路径的映射
 */
public record OpenOrderResponse(String config, Map<String,String> outputs) {
    /**
     * 仅保留重建对外响应所需的配置和输出路径，避免后续发布改变已接订单的响应。
     *
     * @param resolved 当前请求已经解析的开放接口契约
     * @return 可随执行订单持久化的响应快照文本
     */
    public static String freeze(OpenApiContractService.ResolvedContract resolved) {
        var contract = resolved.getContract();
        var response = new OpenApiContract();
        response.setEnabled(contract.isEnabled());
        response.setReturnTrace(contract.isReturnTrace());
        response.setResponseMappings(contract.getResponseMappings());
        response.setSuccessDataTemplate(contract.getSuccessDataTemplate());
        response.setErrorDataTemplate(contract.getErrorDataTemplate());
        response.setResponseHeaders(contract.getResponseHeaders());
        return CanonicalJson.write(new OpenOrderResponse(CanonicalJson.write(response), resolved.getOutputReferences()));
    }

    /**
     * 从原接单记录重建响应契约。缺失或损坏时提示核实原回执，不使用当前版本替代。
     *
     * @param frozen 由 freeze 写入的快照文本
     * @return 仅供渲染响应使用的契约和输出字段映射
     */
    public static OpenApiContractService.ResolvedContract restore(String frozen) {
        try {
            var snapshot = CanonicalJson.readSnapshot(frozen, OpenOrderResponse.class);
            var contract = OpenApiContractCodec.parse(snapshot.config());
            if (!contract.isEnabled() || snapshot.outputs() == null) throw new IllegalArgumentException();
            return new OpenApiContractService.ResolvedContract(null, null, null, contract, List.of(), Map.of(), snapshot.outputs());
        } catch (RuntimeException missing) {
            throw new PlatformException(PlatformCode.EXECUTION_UNKNOWN, "缺少原开放接口响应契约，请使用原接单回执核实");
        }
    }

    /**
     * 保留通用轮询接口的状态和追踪号，成功时只把原开放接口允许展示的 data 内容放入结果。
     *
     * @param frozen 原订单冻结的开放接口响应快照
     * @param result 内部保存的完整执行结果
     * @param trace 原接单的根追踪号
     * @param renderer 按开放接口约定渲染结果的组件
     * @return 调用方可见的执行状态和业务结果
     */
    public static RuleResult project(String frozen, RuleResult result, String trace, OpenResponseRenderer renderer) {
        var resolved = restore(frozen);
        var visible = new RuleResult();
        visible.setTraceId(trace);
        visible.setSuccess(result.isSuccess());
        if (result.isSuccess()) {
            var response = renderer.render(resolved.getContract(), OpenApiStatuses.success(), trace, outputValues(resolved, result));
            visible.setResult(((Map<?,?>) response.getBody()).get("data"));
        } else {
            visible.setPlatformCode(result.platformStatus().code());
            visible.setExecutionStatus(result.getExecutionStatus());
        }
        return visible;
    }

    /**
     * 按冻结引用提取输出和目标字段，同时补充执行身份、恢复计数及按需开放的轨迹。
     *
     * @param resolved 本次请求解析出的发布契约与字段引用
     * @param result 规则引擎返回的执行结果
     * @return 供响应模板读取的结果、映射字段和执行元信息
     */
    public static Map<String, Object> outputValues(OpenApiContractService.ResolvedContract resolved, RuleResult result) {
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

    /**
     * 优先按原始完整键取值，未命中时再依次访问点分隔的嵌套字段。
     *
     * @param root 规则输出根对象
     * @param path 配置的字段键或嵌套路径
     * @return 匹配值，非对象或无法定位时为 null
     */
    private static Object readPath(Object root, String path) {
        if (!(root instanceof Map) || path == null || path.isBlank()) return null;
        Map<?, ?> map = (Map<?, ?>) root;
        if (map.containsKey(path)) return map.get(path);
        Object current = root;
        for (String part : path.split("\\.")) {
            if (!(current instanceof Map) || !((Map<?, ?>) current).containsKey(part)) return null;
            current = ((Map<?, ?>) current).get(part);
        }
        return current;
    }
}
