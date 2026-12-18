package com.hengshucredit.rule.server.service;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.hengshucredit.rule.model.entity.RuleModel;
import com.hengshucredit.rule.model.entity.RuleModelInputField;
import com.hengshucredit.rule.model.entity.RuleModelOutputField;
import com.hengshucredit.rule.server.model.ModelFileFormat;
import com.hengshucredit.rule.server.model.ModelValidationReport;
import com.hengshucredit.rule.server.artifact.CanonicalJson;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** 只从已验证的运行端契约派生字段；字段绑定仍使用模型原有的稳定数据库 ID。 */
final class PythonModelContract {
    static final String MODEL_TYPE = "PYTHON";

    /** 仅提供静态操作，禁止外部实例化。 */
    private PythonModelContract() {}

    /**
     * 判断字段是否由Python模型契约控制。调用入口见 {@code RuleModelService.pendingPythonFile}。
     *
     * @param input 供本次处理读取的输入字段
     * @return 控制项映射
     */
    static JSONObject controls(JSONObject input) {
        if (input == null) throw new IllegalArgumentException("Python 模型缺少环境、入口及预热配置");
        JSONObject result = com.hengshucredit.rule.server.service.python.PythonRuntimeClient.controlConfiguration(input);
        if (result.getString("environmentVersionId") == null || result.getString("environmentVersionId").isBlank()
                || result.getJSONObject("entrypoint") == null || result.getJSONArray("warmupCases") == null
                || result.getJSONArray("warmupCases").isEmpty()) {
            throw new IllegalArgumentException("Python 模型需要已发布的环境版本、入口和预热用例");
        }
        return result;
    }

    /**
     * 将冻结契约映射到模型配置。调用入口见 {@code RuleModelService.preparePythonReplacement}。
     *
     * @param model 模型配置与文件信息
     * @param prepared 本次准备阶段得到的配置或数据
     */
    static void apply(RuleModel model, JSONObject prepared) {
        applyRuntime(model,prepared);
        JSONObject input = prepared.getJSONObject("inputSchema");
        JSONObject output = prepared.getJSONObject("outputSchema");
        Map<String,RuleModelInputField> oldInputs = new LinkedHashMap<>();
        if (model.getInputFields() != null) model.getInputFields().forEach(f -> oldInputs.put(f.getFieldName(), f));
        List<RuleModelInputField> inputs = new ArrayList<>();
        for (var property : properties(input).entrySet()) {
            String name = property.getKey();
            JSONObject schema = (JSONObject) JSON.toJSON(property.getValue());
            var field = oldInputs.getOrDefault(name, new RuleModelInputField());
            field.setFieldName(name);
            if (field.getFieldLabel() == null) field.setFieldLabel(schema.getString("title") == null ? name : schema.getString("title"));
            field.setFieldType(type(schema));
            if (field.getStatus() == null) field.setStatus(1);
            inputs.add(field);
        }
        Map<String,RuleModelOutputField> oldOutputs = new LinkedHashMap<>();
        if (model.getOutputFields() != null) model.getOutputFields().forEach(f -> oldOutputs.put(f.getFieldName(), f));
        List<RuleModelOutputField> outputs = new ArrayList<>();
        for (var property : properties(output).entrySet()) {
            String name = property.getKey();
            JSONObject schema = (JSONObject) JSON.toJSON(property.getValue());
            var field = oldOutputs.getOrDefault(name, new RuleModelOutputField());
            field.setFieldName(name);
            if (field.getFieldLabel() == null) field.setFieldLabel(schema.getString("title") == null ? name : schema.getString("title"));
            field.setFieldType(type(schema));
            outputs.add(field);
        }
        model.setInputFields(inputs);
        model.setOutputFields(outputs);
        model.setInputFieldCount(inputs.size());
        model.setOutputFieldCount(outputs.size());
    }

    /**
     * 同一契约更换环境时只更新执行配置和检查报告，字段顺序、启用状态及现有绑定原样保留。
     *
     * @param model 模型配置与文件信息
     * @param prepared 本次准备阶段得到的配置或数据
     */
    static void applyRuntime(RuleModel model, JSONObject prepared) {
        JSONObject input = prepared.getJSONObject("inputSchema");
        JSONObject output = prepared.getJSONObject("outputSchema");
        if (input == null || output == null) throw new IllegalArgumentException("Python Runtime 未返回输入输出契约");
        JSONObject prior = model.getModelConfig() == null ? null : JSON.parseObject(model.getModelConfig());
        if (prior != null) {
            for (String key : List.of("protectedTestParams", "testParamsSource")) {
                if (prior.containsKey(key)) prepared.put(key, prior.get(key));
            }
        }
        Map<String,Object> constraints = new LinkedHashMap<>();
        for (String key : List.of("environmentVersionId", "envDigest", "baseProfileDigest", "executionVersion",
                "executionDigest", "packageDigest", "workers")) {
            if (prepared.containsKey(key)) constraints.put(key, prepared.get(key));
        }
        var report = new ModelValidationReport();
        report.setValid(true);
        report.setModelFormat(ModelFileFormat.PYTHON);
        report.setModelDigest(model.getModelDigest());
        report.setSampleStatus("PASSED");
        report.setRuntimeConstraints(constraints);
        report.setInputSchema(input);
        report.setOutputSchema(output);
        model.setModelType(MODEL_TYPE);
        model.setModelFormat(ModelFileFormat.PYTHON);
        model.setModelConfig(CanonicalJson.write(prepared));
        model.setValidationReportJson(JSON.toJSONString(report));
        model.setRuntimeConstraintsJson(JSON.toJSONString(constraints));
        model.setInputSchemaJson(CanonicalJson.write(input));
        model.setOutputSchemaJson(CanonicalJson.write(output));
    }

    /**
     * 读取契约中声明的字段属性。供 {@code apply} 使用。
     *
     * @param schema 字段结构描述
     * @return 契约中声明的字段属性
     */
    private static JSONObject properties(JSONObject schema) {
        JSONObject properties = schema.getJSONObject("properties");
        return properties == null ? new JSONObject(true) : properties;
    }

    /**
     * 检查模型契约与预期内容是否一致。调用入口见 {@code RuleModelService.verifyPythonBinding}。
     *
     * @param model 模型配置与文件信息
     * @throws IllegalArgumentException Python 模型输入输出契约与已检查的执行版本不一致
     */
    static void verify(RuleModel model) {
        JSONObject config = JSON.parseObject(model.getModelConfig());
        JSONObject inputs = config.getJSONObject("inputSchema");
        JSONObject outputs = config.getJSONObject("outputSchema");
        if (inputs == null || outputs == null || !inputs.equals(JSON.parseObject(model.getInputSchemaJson()))
                || !outputs.equals(JSON.parseObject(model.getOutputSchemaJson()))) {
            throw new IllegalArgumentException("Python 模型输入输出契约与已检查的执行版本不一致");
        }
        if (model.getInputFields() != null) {
            verifyFields(inputs, model.getInputFields().stream().map(RuleModelInputField::getFieldName).toList(),
                    model.getInputFields().stream().map(RuleModelInputField::getFieldType).toList());
        }
        if (model.getOutputFields() != null) {
            verifyFields(outputs, model.getOutputFields().stream().map(RuleModelOutputField::getFieldName).toList(),
                    model.getOutputFields().stream().map(RuleModelOutputField::getFieldType).toList());
        }
    }

    /**
     * 逐项核对字段名称和类型。供 {@code verify} 使用。
     *
     * @param schema 字段结构描述
     * @param names 名称集合
     * @param types 类型
     */
    private static void verifyFields(JSONObject schema, List<String> names, List<String> types) {
        JSONObject fields = properties(schema);
        if (names.size() != fields.size() || !new java.util.HashSet<>(names).equals(fields.keySet()))
            throw new IllegalArgumentException("Python 模型字段与已检查的执行契约不一致");
        for (int i = 0; i < names.size(); i++) {
            if (!type(fields.getJSONObject(names.get(i))).equals(types.get(i)))
                throw new IllegalArgumentException("Python 模型字段类型与执行契约不一致：" + names.get(i));
        }
    }

    /**
     * 将契约类型转换成引擎字段类型。供 {@code apply} 使用。
     *
     * @param schema 字段结构描述
     * @return 类型
     */
    private static String type(JSONObject schema) {
        Object type = schema.get("type");
        if (type instanceof String name) return name.toUpperCase(Locale.ROOT);
        if (type instanceof List<?> types) {
            var nonnull = types.stream().filter(t -> !"null".equals(t)).toList();
            if (nonnull.size() == 1) return nonnull.get(0).toString().toUpperCase(Locale.ROOT);
        }
        var alternatives = schema.getJSONArray("anyOf");
        if (alternatives != null) {
            var nonnull = alternatives.toJavaList(JSONObject.class).stream()
                    .filter(branch -> !"null".equals(branch.getString("type"))).toList();
            if (nonnull.size() == 1) return type(nonnull.get(0));
        }
        return schema.containsKey("anyOf") || schema.containsKey("oneOf") || type instanceof List<?> ? "UNION" : "ANY";
    }
}
