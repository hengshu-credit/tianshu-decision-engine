package com.hengshucredit.rule.core.script;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 脚本静态分析的只读结果，汇总外部读取路径、局部变量、顶层赋值与可公开输出，并保留诊断信息。
 */
public final class QLScriptAnalysis {

    private final List<String> directInputs;
    private final List<String> localSymbols;
    private final Map<String, String> localAssignments;
    private final List<OutputField> publicOutputs;
    private final List<Diagnostic> diagnostics;
    private final boolean explicitResult;

    /**
     * 固化一次脚本分析的结果，复制集合以隔离后续遍历时的修改。
     *
     * @param directInputs 脚本直接读取的外部路径
     * @param localSymbols 按出现位置排列的局部符号
     * @param localAssignments 顶层变量的最终赋值表达式
     * @param publicOutputs 静态识别到的公开输出
     * @param diagnostics 解析及结构诊断
     * @param explicitResult 是否显式给 _result 赋值
     */
    public QLScriptAnalysis(List<String> directInputs,
                            List<String> localSymbols,
                            Map<String, String> localAssignments,
                            List<OutputField> publicOutputs,
                            List<Diagnostic> diagnostics,
                            boolean explicitResult) {
        this.directInputs = List.copyOf(directInputs);
        this.localSymbols = List.copyOf(localSymbols);
        this.localAssignments = Collections.unmodifiableMap(
                new LinkedHashMap<>(localAssignments));
        this.publicOutputs = List.copyOf(publicOutputs);
        this.diagnostics = List.copyOf(diagnostics);
        this.explicitResult = explicitResult;
    }

    /**
     * 组装仅含一条错误诊断的失败分析结果。
     *
     * @param code 错误类别
     * @param path 错误位置
     * @param message 展示给脚本作者的原因
     * @return 输入、符号和输出均为空的分析结果
     */
    public static QLScriptAnalysis parseError(String code, String path, String message) {
        return new QLScriptAnalysis(
                Collections.emptyList(),
                Collections.emptyList(),
                Collections.emptyMap(),
                Collections.emptyList(),
                Collections.singletonList(new Diagnostic(code, "ERROR", path, message)),
                false);
    }

    /**
     * 读取脚本对外部字段的直接依赖。
     *
     * @return 按读取顺序去重的输入路径
     */
    public List<String> getDirectInputs() {
        return directInputs;
    }

    /**
     * 读取声明、循环或函数引入的局部标识符。
     *
     * @return 按首次出现位置排列的符号名
     */
    public List<String> getLocalSymbols() {
        return localSymbols;
    }

    /**
     * 查询顶层变量最终对应的赋值表达式。
     *
     * @return 变量名到表达式文本的只读映射
     */
    public Map<String, String> getLocalAssignments() {
        return localAssignments;
    }

    /**
     * 获取编译器可以公开返回的字段。
     *
     * @return 显式结果字段或从顶层赋值推断的输出列表
     */
    public List<OutputField> getPublicOutputs() {
        return publicOutputs;
    }

    /**
     * 获取解析过程中记录的错误与警告。
     *
     * @return 只读诊断列表
     */
    public List<Diagnostic> getDiagnostics() {
        return diagnostics;
    }

    /**
     * 判断编译器是否应保留脚本自行设置的结果。
     *
     * @return 存在顶层 _result 赋值时为 true
     */
    public boolean hasExplicitResult() {
        return explicitResult;
    }

    /**
     * 区分阻止编译的错误和仅需提示的警告。
     *
     * @return 至少存在一条 ERROR 诊断时为 true
     */
    public boolean hasErrors() {
        return diagnostics.stream().anyMatch(item -> "ERROR".equals(item.getSeverity()));
    }

    /**
     * 一个可对外返回的脚本字段，记录字段名、推断来源和可选值类型。
     */
    public static final class OutputField {

        private final String name;
        private final String sourceExpression;
        private final String valueType;

        /**
         * 描述一个脚本输出及其可静态追溯的来源。
         *
         * @param name 输出键名
         * @param sourceExpression 产生该值的表达式文本
         * @param valueType 可选的值类型
         */
        public OutputField(String name, String sourceExpression, String valueType) {
            this.name = name;
            this.sourceExpression = sourceExpression;
            this.valueType = valueType;
        }

        /**
         * 为生成结果映射读取脚本声明的原始键名。
         *
         * @return 输出字段名
         */
        public String getName() {
            return name;
        }

        /**
         * 供静态依赖分析查看输出值的由来。
         *
         * @return 来源表达式文本，可能为空
         */
        public String getSourceExpression() {
            return sourceExpression;
        }

        /**
         * 读取分析阶段提供的输出类型。
         *
         * @return 类型标记，未推断时为 null
         */
        public String getValueType() {
            return valueType;
        }
    }

    /**
     * 脚本诊断条目，用编码和级别区分阻断错误与警告，并提供原始配置位置。
     */
    public static final class Diagnostic {

        private final String code;
        private final String severity;
        private final String path;
        private final String message;

        /**
         * 保存一条与脚本或字段路径关联的诊断。
         *
         * @param code 诊断编码
         * @param severity 严重程度
         * @param path 诊断位置
         * @param message 可读的原因说明
         */
        public Diagnostic(String code, String severity, String path, String message) {
            this.code = code;
            this.severity = severity;
            this.path = path;
            this.message = message;
        }

        /**
         * 用稳定编码标识诊断类别。
         *
         * @return 诊断编码
         */
        public String getCode() {
            return code;
        }

        /**
         * 判断问题是否阻止脚本继续编译时读取。
         *
         * @return 诊断级别，如 ERROR 或 WARNING
         */
        public String getSeverity() {
            return severity;
        }

        /**
         * 供设计器定位脚本问题。
         *
         * @return 关联的输入路径、输出字段或脚本位置
         */
        public String getPath() {
            return path;
        }

        /**
         * 读取适合展示的脚本诊断详情。
         *
         * @return 问题原因说明
         */
        public String getMessage() {
            return message;
        }
    }
}
