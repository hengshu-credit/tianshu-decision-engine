package com.hengshucredit.rule.server.service.onnx;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;

/** 将推理任务、检测阈值和设备配置合并为一份可复用的模型配置。 */
public final class OnnxTaskConfig {

    private final OnnxTaskType taskType;
    private final JSONObject values;
    private final OnnxRuntimeConfig runtimeConfig;

    /**
     * 保存解析后的任务类型、补齐默认值的参数和运行配置。
     *
     * @param taskType 模型选定的任务类型
     * @param values 待规范化的任务参数
     * @param runtimeConfig 运行设备与CUDA参数
     */
    private OnnxTaskConfig(OnnxTaskType taskType, JSONObject values, OnnxRuntimeConfig runtimeConfig) {
        this.taskType = taskType;
        this.values = values;
        this.runtimeConfig = runtimeConfig;
    }

    /**
     * 读取模型配置并解析必需的任务类型，补充检测器默认参数和规范设备值。
     *
     * @param json 模型配置的JSON文本
     * @return 可用于预热及推理的任务配置
     */
    public static OnnxTaskConfig parse(String json) {
        JSONObject values;
        try {
            values = json == null || json.trim().isEmpty() ? new JSONObject() : JSON.parseObject(json);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("ONNX 配置不是有效 JSON", e);
        }
        OnnxTaskType taskType = OnnxTaskType.fromCode(values.getString("onnxTaskType"));
        values.put("onnxTaskType", taskType.name());
        applyDefaults(taskType, values);
        OnnxRuntimeConfig runtimeConfig = OnnxRuntimeConfig.from(values);
        runtimeConfig.applyTo(values);
        return new OnnxTaskConfig(taskType, values, runtimeConfig);
    }

    /**
     * 按检测任务补齐阈值、候选数量或输入尺寸，保留调用方已有的非空值。
     *
     * @param taskType 模型选定的任务类型
     * @param values 待规范化的任务参数
     */
    private static void applyDefaults(OnnxTaskType taskType, JSONObject values) {
        if (taskType == OnnxTaskType.YUNET_FACE_DETECTION) {
            putIfAbsent(values, "confidenceThreshold", 0.8d);
            putIfAbsent(values, "nmsThreshold", 0.3d);
            putIfAbsent(values, "topK", 5000);
            putIfAbsent(values, "minFaceSize", 60);
            return;
        }
        if (taskType == OnnxTaskType.SCRFD_FACE_DETECTION) {
            putIfAbsent(values, "confidenceThreshold", 0.5d);
            putIfAbsent(values, "nmsThreshold", 0.4d);
            putIfAbsent(values, "inputWidth", 640);
            putIfAbsent(values, "inputHeight", 640);
        }
    }

    /**
     * 对缺失或显式为空的配置项填入任务默认值。
     *
     * @param values 待规范化的任务参数
     * @param key 任务参数名
     * @param value 该任务提供的默认取值
     */
    private static void putIfAbsent(JSONObject values, String key, Object value) {
        if (!values.containsKey(key) || values.get(key) == null) {
            values.put(key, value);
        }
    }

    /**
     * 执行模型时确定应分派到哪个任务处理器。
     *
     * @return 已校验的任务枚举
     */
    public OnnxTaskType getTaskType() {
        return taskType;
    }

    /**
     * 创建或租用会话时读取任务使用的设备参数。
     *
     * @return 规范化后的运行配置
     */
    public OnnxRuntimeConfig getRuntimeConfig() {
        return runtimeConfig;
    }

    /**
     * 按名称读取可选的文本设置。
     *
     * @param key 任务参数名
     * @return 该项的字符串值，缺失时为空
     */
    public String getString(String key) {
        return values.getString(key);
    }

    /**
     * 读取检测尺寸或候选上限等必需整数配置，缺失时指出参数名。
     *
     * @param key 任务参数名
     * @return 解析后的整数值
     */
    public int getInt(String key) {
        Integer value = values.getInteger(key);
        if (value == null) throw new IllegalArgumentException("ONNX 配置缺少整数参数: " + key);
        return value;
    }

    /**
     * 读取置信度或重叠阈值等必需数值配置，缺失时指出参数名。
     *
     * @param key 任务参数名
     * @return 解析后的双精度数值
     */
    public double getDouble(String key) {
        Double value = values.getDouble(key);
        if (value == null) throw new IllegalArgumentException("ONNX 配置缺少数值参数: " + key);
        return value;
    }

    /**
     * 将当前参数封装为 JSON 对象，供上层组合模型配置。
     *
     * @return 含任务默认值与设备参数的 JSON 对象
     */
    public JSONObject toJsonObject() {
        return new JSONObject(values);
    }

    /**
     * 在模型配置持久化前序列化规范化后的参数。
     *
     * @return 完整任务配置的 JSON 文本
     */
    public String toJson() {
        return values.toJSONString();
    }
}
