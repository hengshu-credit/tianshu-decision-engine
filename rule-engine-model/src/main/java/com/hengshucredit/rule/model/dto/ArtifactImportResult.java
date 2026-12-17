package com.hengshucredit.rule.model.dto;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/** 制品包导入后的核验结果。先检查兼容性，再按缺少绑定的组件标识准备部署请求。 */
@Data
public class ArtifactImportResult {
    /** 导入后可用于部署的本地制品主键。 */
    private Long artifactId;
    /** 核对决策内容的制品摘要。 */
    private String artifactDigest;
    /** 校验完整压缩包的摘要。 */
    private String packageDigest;
    /** 制品封装的决策模型类型。 */
    private String modelType;
    /** 本次导入是否识别到已有制品。 */
    private boolean duplicate;
    /** 该制品能否满足当前运行环境的兼容性要求。 */
    private boolean compatible;
    /** 环境和依赖的兼容性检查报告 JSON。 */
    private String compatibilityReportJson;
    /** 部署前需逐项指定目标资源的包内组件标识。 */
    private List<String> requiredBindingComponentIds = new ArrayList<>();
}
