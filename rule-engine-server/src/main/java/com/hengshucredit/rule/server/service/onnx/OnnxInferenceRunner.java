package com.hengshucredit.rule.server.service.onnx;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OnnxValue;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;
import ai.onnxruntime.TensorInfo;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** 供预定义图像任务复用的首输入节点推理器。读取尺寸和实际运行均经过相同的设备回退策略。 */
public final class OnnxInferenceRunner {

    private final OnnxRuntimeSessionManager sessionManager;
    private final OnnxRuntimeConfig runtimeConfig;

    /**
     * 采用 CPU 的默认配置，为单输入任务复用模型会话。
     *
     * @param sessionManager 按模型内容与设备配置复用会话的管理器
     */
    public OnnxInferenceRunner(OnnxRuntimeSessionManager sessionManager) {
        this(sessionManager, OnnxRuntimeConfig.cpu());
    }

    /**
     * 关联会话管理器和运行设备，配置为空时使用 CPU。
     *
     * @param sessionManager 按模型内容与设备配置复用会话的管理器
     * @param runtimeConfig 运行设备与CUDA参数
     */
    public OnnxInferenceRunner(OnnxRuntimeSessionManager sessionManager, OnnxRuntimeConfig runtimeConfig) {
        this.sessionManager = sessionManager;
        this.runtimeConfig = runtimeConfig == null ? OnnxRuntimeConfig.cpu() : runtimeConfig;
    }

    /**
     * 将模型运行结果递归转换成列表和普通对象，供任务执行器按行解码。
     *
     * @param modelBytes ONNX模型文件的完整字节
     * @param tensorData 含批次维度的模型输入数组
     * @return 按原始节点名排列的 Java 输出
     */
    public Map<String, Object> run(byte[] modelBytes, Object tensorData) {
        Map<String, Object> nativeOutputs = runNative(modelBytes, tensorData);
        Map<String, Object> outputs = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : nativeOutputs.entrySet()) {
            outputs.put(entry.getKey(), OnnxValueConverter.toJava(entry.getValue()));
        }
        return outputs;
    }

    /**
     * 按模型配置尝试推理，符合回退条件时在 CPU 上重试。
     *
     * @param modelBytes ONNX模型文件的完整字节
     * @param tensorData 含批次维度的模型输入数组
     * @return 尚未转换为列表的原生数组或标量值
     */
    public Map<String, Object> runNative(byte[] modelBytes, Object tensorData) {
        return sessionManager.withCpuFallback(modelBytes, runtimeConfig,
                config -> runNativeExact(modelBytes, tensorData, config));
    }

    /**
     * 租用指定设备的会话，把输入张量绑定到首个节点，提取各输出后关闭结果与张量。
     *
     * @param modelBytes ONNX模型文件的完整字节
     * @param tensorData 含批次维度的模型输入数组
     * @param effectiveConfig 本次实际使用的设备配置
     * @return 按节点名索引的原生 Java 值
     */
    private Map<String, Object> runNativeExact(byte[] modelBytes, Object tensorData,
                                                OnnxRuntimeConfig effectiveConfig) {
        try (OnnxRuntimeSessionManager.SessionLease lease =
                     sessionManager.acquireSession(modelBytes, effectiveConfig)) {
            OrtSession session = lease.session();
            OnnxTensor tensor = null;
            OrtSession.Result result = null;
            try {
                String inputName = session.getInputNames().iterator().next();
                tensor = OnnxTensor.createTensor(sessionManager.getEnvironment(), tensorData);
                result = session.run(Collections.singletonMap(inputName, tensor));
                Map<String, Object> outputs = new LinkedHashMap<>();
                for (Map.Entry<String, OnnxValue> entry : result) {
                    outputs.put(entry.getKey(), entry.getValue().getValue());
                }
                return outputs;
            } catch (OrtException e) {
                throw new IllegalArgumentException("ONNX 推理失败: " + e.getMessage(), e);
            } finally {
                if (result != null) result.close();
                if (tensor != null) tensor.close();
            }
        }
    }

    /**
     * 图像预处理前查询模型首个输入张量的形状，沿用推理的设备策略。
     *
     * @param modelBytes ONNX模型文件的完整字节
     * @return 模型声明的各维长度，动态维度可为负数
     */
    public long[] firstInputShape(byte[] modelBytes) {
        return sessionManager.withCpuFallback(modelBytes, runtimeConfig,
                config -> firstInputShapeExact(modelBytes, config));
    }

    /**
     * 从指定设备的会话读取第一项输入元数据，非张量输入会被拒绝。
     *
     * @param modelBytes ONNX模型文件的完整字节
     * @param effectiveConfig 本次实际使用的设备配置
     * @return 首个输入张量的形状数组
     */
    private long[] firstInputShapeExact(byte[] modelBytes, OnnxRuntimeConfig effectiveConfig) {
        try (OnnxRuntimeSessionManager.SessionLease lease =
                     sessionManager.acquireSession(modelBytes, effectiveConfig)) {
            OrtSession session = lease.session();
            String inputName = session.getInputNames().iterator().next();
            if (!(session.getInputInfo().get(inputName).getInfo() instanceof TensorInfo)) {
                throw new IllegalArgumentException("ONNX 首个输入节点不是 Tensor");
            }
            return ((TensorInfo) session.getInputInfo().get(inputName).getInfo()).getShape();
        } catch (OrtException e) {
            throw new IllegalArgumentException("读取 ONNX 输入尺寸失败: " + e.getMessage(), e);
        }
    }
}
