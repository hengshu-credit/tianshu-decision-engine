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

    BoundModelInputs(Map<String, Object> values, Map<String, Object> references, Map<String, String> referencePaths, boolean frozen) {
        this(values,references,referencePaths,frozen,false);
    }

    BoundModelInputs(Map<String, Object> values, Map<String, Object> references, Map<String, String> referencePaths,
                     boolean frozen, boolean pythonPreview) {
        this(values, references, referencePaths, frozen, pythonPreview, null);
    }

    BoundModelInputs(Map<String, Object> values, Map<String, Object> references, Map<String, String> referencePaths,
                     boolean frozen, boolean pythonPreview, PythonInferenceTrace pythonTrace) {
        super(values);
        this.pythonTrace = pythonTrace;
        this.references = Collections.unmodifiableMap(new LinkedHashMap<>(references));
        this.referencePaths = Collections.unmodifiableMap(new LinkedHashMap<>(referencePaths));
        this.frozen = frozen;
        this.pythonPreview = pythonPreview;
    }

    Map<String, Object> references() { return references; }
    Map<String, String> referencePaths() { return referencePaths; }
    boolean frozen() { return frozen; }
    PythonInferenceTrace pythonTrace() { return pythonTrace; }
    boolean pythonPreview() { return pythonPreview; }
}
