package com.hengshucredit.rule.server.model;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 模型制品的校验报告，包含原件摘要、字段契约、运行环境约束及样例是否实际执行。
 */
@Data
public class ModelValidationReport {
    private boolean valid;
    private String modelFormat;
    private String modelDigest;
    private String sampleStatus;
    private Map<String, Object> inputSchema;
    private Map<String, Object> outputSchema;
    private Map<String, Object> runtimeConstraints;
    private List<String> warnings = new ArrayList<>();
}
