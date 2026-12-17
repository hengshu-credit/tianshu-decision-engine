package com.hengshucredit.rule.server.service.onnx;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

/** 定义内置 ONNX 任务的逻辑输入和输出契约。通用任务的字段改由模型实际节点元数据确定。 */
public enum OnnxTaskType {

    GENERIC(fields(), fields()),
    YUNET_FACE_DETECTION(
            fields(field("image", "图片 Base64", "STRING")),
            fields(field("faces", "人脸列表", "LIST"))),
    FACENOX_ANTISPOOF(
            fields(field("image", "图片 Base64", "STRING"), field("faces", "人脸列表", "LIST")),
            fields(field("results", "逐人脸 logits", "LIST"), field("rawOutputs", "原始节点输出", "OBJECT"))),
    MN3_ANTISPOOF(
            fields(field("image", "图片 Base64", "STRING"), field("faces", "人脸列表", "LIST")),
            fields(field("results", "逐人脸 probs", "LIST"), field("rawOutputs", "原始节点输出", "OBJECT"))),
    SCRFD_FACE_DETECTION(
            fields(field("image", "图片 Base64", "STRING")),
            fields(field("faces", "人脸列表", "LIST"), field("rawOutputs", "原始节点输出", "OBJECT"))),
    ARCFACE_RECOGNITION(
            fields(field("image", "图片 Base64", "STRING"), field("faces", "人脸列表", "LIST")),
            fields(field("results", "逐人脸特征向量", "LIST"), field("rawOutputs", "原始节点输出", "OBJECT"))),
    LANDMARK_2D106(
            fields(field("image", "图片 Base64", "STRING"), field("faces", "人脸列表", "LIST")),
            fields(field("results", "逐人脸二维关键点", "LIST"), field("rawOutputs", "原始节点输出", "OBJECT"))),
    LANDMARK_3D68(
            fields(field("image", "图片 Base64", "STRING"), field("faces", "人脸列表", "LIST")),
            fields(field("results", "逐人脸三维关键点", "LIST"), field("rawOutputs", "原始节点输出", "OBJECT"))),
    GENDER_AGE(
            fields(field("image", "图片 Base64", "STRING"), field("faces", "人脸列表", "LIST")),
            fields(field("results", "逐人脸性别年龄", "LIST"), field("rawOutputs", "原始节点输出", "OBJECT")));

    private final List<FieldSpec> inputs;
    private final List<FieldSpec> outputs;

    /**
     * 按声明顺序固定当前任务模板中的字段列表。
     *
     * @param inputs 逻辑输入字段列表
     * @param outputs 逻辑输出字段列表
     */
    OnnxTaskType(List<FieldSpec> inputs, List<FieldSpec> outputs) {
        this.inputs = Collections.unmodifiableList(inputs);
        this.outputs = Collections.unmodifiableList(outputs);
    }

    /**
     * 上传模型生成任务入参时读取模板。
     *
     * @return 按声明顺序排列的只读输入定义
     */
    public List<FieldSpec> getInputs() {
        return inputs;
    }

    /**
     * 生成模型输出配置时读取模板。
     *
     * @return 按声明顺序排列的只读输出定义
     */
    public List<FieldSpec> getOutputs() {
        return outputs;
    }

    /**
     * 按模板核对任务输入字段名称。
     *
     * @return 保留声明顺序的输入名列表
     */
    public List<String> inputNames() {
        return inputs.stream().map(FieldSpec::getName).collect(Collectors.toList());
    }

    /**
     * 对照模型映射检查任务输出名称。
     *
     * @return 保留声明顺序的输出名列表
     */
    public List<String> outputNames() {
        return outputs.stream().map(FieldSpec::getName).collect(Collectors.toList());
    }

    /**
     * 从配置编码解析任务，忽略首尾空白与大小写，缺失或不支持时拒绝加载。
     *
     * @param code 配置中的onnxTaskType字段
     * @return 对应的内置任务类型
     */
    public static OnnxTaskType fromCode(String code) {
        if (code == null || code.trim().isEmpty()) {
            throw new IllegalArgumentException("ONNX 任务类型不能为空");
        }
        try {
            return valueOf(code.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("不支持的 ONNX 任务类型: " + code);
        }
    }

    /**
     * 为枚举中的单个逻辑输入或输出创建字段定义。
     *
     * @param name 任务对外使用的字段名
     * @param label 控制台展示名称
     * @param type 平台字段类型
     * @return 包含调用名、展示名和类型的字段
     */
    private static FieldSpec field(String name, String label, String type) {
        return new FieldSpec(name, label, type);
    }

    /**
     * 按模板声明顺序收集一组字段。
     *
     * @param fields 按顺序声明的字段定义
     * @return 可交由枚举构造器封装的字段列表
     */
    private static List<FieldSpec> fields(FieldSpec... fields) {
        return new ArrayList<>(Arrays.asList(fields));
    }

    /** 描述一个任务逻辑字段，区分请求使用的名称、展示标签和平台类型。 */
    public static final class FieldSpec {
        private final String name;
        private final String label;
        private final String type;

        /**
         * 绑定任务字段与控制台元数据。
         *
         * @param name 任务对外使用的字段名
         * @param label 控制台展示名称
         * @param type 平台字段类型
         */
        private FieldSpec(String name, String label, String type) {
            this.name = name;
            this.label = label;
            this.type = type;
        }

        /**
         * 生成调用参数或结果映射时取字段名。
         *
         * @return 请求或响应中的逻辑键
         */
        public String getName() {
            return name;
        }

        /**
         * 在控制台生成字段配置时提供说明。
         *
         * @return 面向使用者展示的字段标签
         */
        public String getLabel() {
            return label;
        }

        /**
         * 决定平台采用何种类型描述该输入或输出。
         *
         * @return 字段的逻辑类型编码
         */
        public String getType() {
            return type;
        }
    }
}
