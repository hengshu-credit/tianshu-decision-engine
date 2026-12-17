package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.server.service.python.PythonInferenceTrace;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** 内部已绑定模型输入，避免再次执行输入表达式或回读实时字段元信息。 */
final class BoundModelInputs extends LinkedHashMap<String, Object> {
    private final Map<String, Object> references;
    private final Map<String, String> referencePaths;
    private final boolean frozen;
    private final boolean pythonPreview;
    private final PythonInferenceTrace pythonTrace;

    /**
     * 使用默认配置完成绑定的模型输入的初始化。
     *
     * @param values 按字段名或资源键组织的取值
     * @param references 本次解析的引用集合
     * @param referencePaths 引用路径
     * @param frozen 是否冻结
     */
    BoundModelInputs(Map<String, Object> values, Map<String, Object> references, Map<String, String> referencePaths, boolean frozen) {
        this(values,references,referencePaths,frozen,false);
    }

    /**
     * 使用默认配置完成绑定的模型输入的初始化。
     *
     * @param values 按字段名或资源键组织的取值
     * @param references 本次解析的引用集合
     * @param referencePaths 引用路径
     * @param frozen 是否冻结
     * @param pythonPreview 是否Python预览
     */
    BoundModelInputs(Map<String, Object> values, Map<String, Object> references, Map<String, String> referencePaths,
                     boolean frozen, boolean pythonPreview) {
        this(values, references, referencePaths, frozen, pythonPreview, null);
    }

    /**
     * 初始化绑定的模型输入的运行参数。
     *
     * @param values 按字段名或资源键组织的取值
     * @param references 本次解析的引用集合
     * @param referencePaths 引用路径
     * @param frozen 是否冻结
     * @param pythonPreview 是否Python预览
     * @param pythonTrace Python追踪
     */
    BoundModelInputs(Map<String, Object> values, Map<String, Object> references, Map<String, String> referencePaths,
                     boolean frozen, boolean pythonPreview, PythonInferenceTrace pythonTrace) {
        super(values);
        this.pythonTrace = pythonTrace;
        this.references = Collections.unmodifiableMap(new LinkedHashMap<>(references));
        this.referencePaths = Collections.unmodifiableMap(new LinkedHashMap<>(referencePaths));
        this.frozen = frozen;
        this.pythonPreview = pythonPreview;
    }

    /**
     * 读取输入绑定中涉及的字段引用。
     *
     * @return 输入绑定中涉及的字段引用
     */
    Map<String, Object> references() { return references; }
    /**
     * 收集已绑定的模型输入路径。
     *
     * @return 已绑定的模型输入路径
     */
    Map<String, String> referencePaths() { return referencePaths; }
    /**
     * 使用冻结字段构造模型输入，避免重复计算表达式。
     *
     * @return 本次操作是否成功
     */
    boolean frozen() { return frozen; }
    /**
     * 为Python推理追踪整理实际入参。
     *
     * @return {@code PythonInferenceTrace} 实例
     */
    PythonInferenceTrace pythonTrace() { return pythonTrace; }
    /**
     * 为Python模型试算准备预览输入。
     *
     * @return 本次操作是否成功
     */
    boolean pythonPreview() { return pythonPreview; }
}
