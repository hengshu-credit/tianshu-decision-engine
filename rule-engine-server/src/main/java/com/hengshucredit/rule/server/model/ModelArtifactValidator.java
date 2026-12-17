package com.hengshucredit.rule.server.model;

import com.hengshucredit.rule.core.pmml.PMMLModelExecutor;
import com.hengshucredit.rule.server.artifact.Sha256Digests;
import com.hengshucredit.rule.server.service.onnx.OnnxModelExecutionService;
import com.hengshucredit.rule.server.service.onnx.OnnxRuntimeSessionManager;
import jakarta.annotation.Resource;
import org.jpmml.evaluator.Evaluator;
import org.jpmml.evaluator.InputField;
import org.jpmml.evaluator.LoadingModelEvaluatorBuilder;
import org.jpmml.evaluator.OutputField;
import org.jpmml.evaluator.TargetField;
import org.springframework.stereotype.Service;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 校验 PMML 和 ONNX 原件、输入输出字段及运行时兼容性。提供样例时还会执行模型并核对可选的期望输出。
 */
@Service
public class ModelArtifactValidator {
    @Resource
    private OnnxRuntimeSessionManager onnxRuntimeSessionManager;
    @Resource
    private OnnxModelExecutionService onnxModelExecutionService;

    private final PMMLModelExecutor pmmlExecutor = new PMMLModelExecutor();

    /**
     * 按默认运行配置校验模型制品与字段，提供样例时同时执行预测。
     *
     * @param format PMML 或 ONNX
     * @param bytes 模型原始字节
     * @param declaredInputs 声明的输入字段原名
     * @param declaredOutputs 声明的输出字段原名
     * @param sample 可选样例输入和预期输出
     * @return 文件摘要、输入输出契约及样例结论
     */
    public ModelValidationReport validate(String format, byte[] bytes,
                                          List<String> declaredInputs,
                                          List<String> declaredOutputs,
                                          Map<String, Object> sample) {
        return validate(format, bytes, declaredInputs, declaredOutputs, sample, null);
    }

    /**
     * 检查格式与精确字段集合，生成摘要和运行约束。未提供样例时记录警告，否则验证输出及可选期望值。
     *
     * @param format 模型格式
     * @param bytes 模型文件字节
     * @param declaredInputs 配置中的输入字段名
     * @param declaredOutputs 配置中的输出字段名
     * @param sample 直接输入或带预期输出的样例
     * @param runtimeConfigJson ONNX 样例执行所用配置
     * @return 通过校验的制品报告
     * @throws IllegalArgumentException 制品、字段或样例不符合要求
     */
    public ModelValidationReport validate(String format, byte[] bytes,
                                          List<String> declaredInputs,
                                          List<String> declaredOutputs,
                                          Map<String, Object> sample,
                                          String runtimeConfigJson) {
        if (bytes == null || bytes.length == 0) {
            throw new IllegalArgumentException("Model file must not be empty");
        }
        String modelFormat = format == null ? null : format.trim().toUpperCase(Locale.ROOT);
        if (!"PMML".equals(modelFormat) && !"ONNX".equals(modelFormat)) {
            throw new IllegalArgumentException("Only PMML and ONNX model formats are supported");
        }

        List<String> actualInputs;
        List<String> actualOutputs;
        Map<String, Object> runtime = new LinkedHashMap<>();
        if ("PMML".equals(modelFormat)) {
            Evaluator evaluator = loadPmml(bytes);
            actualInputs = evaluator.getInputFields().stream().map(InputField::getName).toList();
            actualOutputs = evaluator.getOutputFields().stream().map(OutputField::getName).toList();
            if (actualOutputs.isEmpty()) {
                actualOutputs = evaluator.getTargetFields().stream().map(TargetField::getName).toList();
            }
            runtime.put("jpmmlVersion", "1.7.7");
        } else {
            Map<String, Object> metadata = inspectOnnx(bytes);
            actualInputs = exactNodeNames(metadata.get("inputs"), "inputs");
            actualOutputs = exactNodeNames(metadata.get("outputs"), "outputs");
            runtime.put("onnxRuntimeVersion", "1.26.0");
            runtime.put("nodeMetadata", metadata);
        }

        assertExactNames("Input", declaredInputs, actualInputs);
        assertExactNames("Output", declaredOutputs, actualOutputs);

        ModelValidationReport report = new ModelValidationReport();
        report.setValid(true);
        report.setModelFormat(modelFormat);
        report.setModelDigest(Sha256Digests.bytes(bytes));
        report.setInputSchema(schema(actualInputs));
        report.setOutputSchema(schema(actualOutputs));
        report.setRuntimeConstraints(runtime);
        if (sample == null || sample.isEmpty()) {
            report.setSampleStatus("NOT_PROVIDED");
            report.getWarnings().add("No model sample was supplied; sample execution was skipped");
            return report;
        }

        SamplePayload samplePayload = samplePayload(sample);
        assertExactNames("Sample input", new ArrayList<>(samplePayload.input.keySet()), actualInputs);
        Map<String, Object> result = "PMML".equals(modelFormat)
                ? pmmlExecutor.evaluate(Base64.getEncoder().encodeToString(bytes), samplePayload.input)
                : executeOnnx(bytes, runtimeConfigJson, samplePayload.input);
        if (result == null) {
            throw new IllegalArgumentException("Model sample execution returned no result");
        }
        Set<String> missingOutputs = new LinkedHashSet<>(actualOutputs);
        missingOutputs.removeAll(result.keySet());
        if (!missingOutputs.isEmpty()) {
            throw new IllegalArgumentException("Model sample execution is missing exact output fields: "
                    + missingOutputs);
        }
        if (samplePayload.expectedOutput != null) {
            assertExactNames("Sample expected output",
                    new ArrayList<>(samplePayload.expectedOutput.keySet()), actualOutputs);
            for (String output : actualOutputs) {
                Object expected = samplePayload.expectedOutput.get(output);
                Object actual = result.get(output);
                if (!equivalent(expected, actual)) {
                    throw new IllegalArgumentException("Model sample expected output mismatch for exact field '"
                            + output + "': expected " + expected + ", actual " + actual);
                }
            }
        }
        report.setSampleStatus("PASSED");
        return report;
    }

    /**
     * 区分直接传入的样例和带 $input、$expectedOutput 的封装，拒绝额外属性或错误类型。
     *
     * @param sample 申报的模型样例
     * @return 分离后的输入与可选预期输出
     */
    @SuppressWarnings("unchecked")
    private SamplePayload samplePayload(Map<String, Object> sample) {
        if (!sample.containsKey("$input") && !sample.containsKey("$expectedOutput")) {
            return new SamplePayload(sample, null);
        }
        Set<String> wrapperKeys = new LinkedHashSet<>(sample.keySet());
        wrapperKeys.remove("$input");
        wrapperKeys.remove("$expectedOutput");
        if (!wrapperKeys.isEmpty() || !(sample.get("$input") instanceof Map<?, ?> input)) {
            throw new IllegalArgumentException("Model sample envelope only supports $input and optional "
                    + "$expectedOutput objects");
        }
        Object expected = sample.get("$expectedOutput");
        if (expected != null && !(expected instanceof Map<?, ?>)) {
            throw new IllegalArgumentException("Model sample $expectedOutput must be an object");
        }
        return new SamplePayload((Map<String, Object>) input,
                expected == null ? null : (Map<String, Object>) expected);
    }

    /**
     * 递归比较样例结果，数字按数值比较，映射按键集合、列表按原顺序比较。
     *
     * @param expected 样例期望值
     * @param actual 模型实际输出值
     * @return 预期值与实际值等价时为 true
     */
    private boolean equivalent(Object expected, Object actual) {
        if (expected instanceof Number left && actual instanceof Number right) {
            try {
                return new java.math.BigDecimal(left.toString())
                        .compareTo(new java.math.BigDecimal(right.toString())) == 0;
            } catch (NumberFormatException ignored) {
                return Double.compare(left.doubleValue(), right.doubleValue()) == 0;
            }
        }
        if (expected instanceof Map<?, ?> left && actual instanceof Map<?, ?> right) {
            if (!left.keySet().equals(right.keySet())) return false;
            for (Object key : left.keySet()) {
                if (!equivalent(left.get(key), right.get(key))) return false;
            }
            return true;
        }
        if (expected instanceof List<?> left && actual instanceof List<?> right) {
            if (left.size() != right.size()) return false;
            for (int index = 0; index < left.size(); index++) {
                if (!equivalent(left.get(index), right.get(index))) return false;
            }
            return true;
        }
        return java.util.Objects.equals(expected, actual);
    }

    /**
     * 分离验证样例中的输入和可选期望输出，兼容直接使用输入对象的旧样例格式。
     */
    private static final class SamplePayload {
        private final Map<String, Object> input;
        private final Map<String, Object> expectedOutput;

        /**
         * 保存一次模型样例的原始入参与断言目标。
         *
         * @param input 以模型字段原名组织的输入
         * @param expectedOutput 可选的预期值映射
         */
        private SamplePayload(Map<String, Object> input, Map<String, Object> expectedOutput) {
            this.input = input;
            this.expectedOutput = expectedOutput;
        }
    }

    /**
     * 在内存中构建 PMML 评估器并调用自检，格式和兼容性错误转为参数异常。
     *
     * @param bytes PMML 文件原始字节
     * @return 已验证可加载的评估器
     */
    private Evaluator loadPmml(byte[] bytes) {
        try {
            Evaluator evaluator = new LoadingModelEvaluatorBuilder()
                    .load(new ByteArrayInputStream(bytes)).build();
            evaluator.verify();
            return evaluator;
        } catch (Exception e) {
            throw new IllegalArgumentException("PMML format or runtime compatibility validation failed: "
                    + e.getMessage(), e);
        }
    }

    /**
     * 从 ONNX 节点元数据中提取字段原名，拒绝缺失映射或非文本键。
     *
     * @param value 输入或输出节点映射
     * @param label 诊断用的节点类别
     * @return 保持原始命名的节点列表
     */
    private List<String> exactNodeNames(Object value, String label) {
        if (!(value instanceof Map<?, ?> nodes)) {
            throw new IllegalArgumentException("ONNX metadata is missing " + label);
        }
        List<String> result = new ArrayList<>();
        for (Object key : nodes.keySet()) {
            if (!(key instanceof String name)) {
                throw new IllegalArgumentException("ONNX node name is invalid");
            }
            result.add(name);
        }
        return result;
    }

    /**
     * 按原名精确核验字段集合，重复、缺少或多余字段分别报告。
     *
     * @param label 输入、输出或样例字段类别
     * @param declared 调用方声明的名称列表
     * @param actual 模型中读取的真实名称
     */
    private void assertExactNames(String label, List<String> declared, List<String> actual) {
        List<String> safeDeclared = declared == null ? Collections.emptyList() : declared;
        Set<String> declaredSet = new LinkedHashSet<>(safeDeclared);
        Set<String> actualSet = new LinkedHashSet<>(actual);
        if (declaredSet.size() != safeDeclared.size()) {
            throw new IllegalArgumentException(label + " field names contain duplicates: " + safeDeclared);
        }
        if (!declaredSet.equals(actualSet)) {
            Set<String> missing = new LinkedHashSet<>(actualSet);
            missing.removeAll(declaredSet);
            Set<String> unexpected = new LinkedHashSet<>(declaredSet);
            unexpected.removeAll(actualSet);
            throw new IllegalArgumentException(label + " field names must match exactly; missing "
                    + missing + ", undeclared " + unexpected);
        }
    }

    /**
     * 基于真实字段生成全部必填、禁止额外属性的对象契约。
     *
     * @param names 原始字段名列表
     * @return 模型输入或输出的结构约束
     */
    private Map<String, Object> schema(List<String> names) {
        Map<String, Object> properties = new LinkedHashMap<>();
        for (String name : names) {
            properties.put(name, Map.of());
        }
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", names);
        schema.put("additionalProperties", false);
        return schema;
    }

    /**
     * 经会话管理器读取 ONNX 输入输出及运行时元数据。
     *
     * @param bytes ONNX 模型原件
     * @return 原生节点信息
     */
    protected Map<String, Object> inspectOnnx(byte[] bytes) {
        if (onnxRuntimeSessionManager == null) {
            throw new IllegalStateException("ONNX Runtime is not configured");
        }
        return onnxRuntimeSessionManager.inspect(bytes);
    }

    /**
     * 使用已配置的 ONNX 服务验证样例预测是否符合字段约定。
     *
     * @param bytes ONNX 原件
     * @param configJson 运行配置 JSON
     * @param sample 已核对的样例输入
     * @return 以原始输出名为键的预测结果
     */
    protected Map<String, Object> executeOnnx(byte[] bytes, String configJson,
                                              Map<String, Object> sample) {
        if (onnxModelExecutionService == null) {
            throw new IllegalStateException("ONNX execution service is not configured");
        }
        return onnxModelExecutionService.execute(bytes, configJson, sample);
    }
}
