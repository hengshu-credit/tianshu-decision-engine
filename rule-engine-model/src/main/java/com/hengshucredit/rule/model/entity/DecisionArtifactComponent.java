package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** 制品清单中一个组件的索引。通过制品主键和组件标识查找包内路径，读取时可核对内容摘要。 */
@Data
@TableName("decision_artifact_component")
public class DecisionArtifactComponent {
    /** 制品组件记录主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 决策制品标识。 */
    private Long artifactId;
    /** 制品包内稳定且唯一的组件标识。 */
    private String componentId;
    /** 包内组件类别，区分规则、字段、模型、函数与外部资源绑定等内容。 */
    private String componentType;
    /** 组件来自的修订、导入内容或业务资源类型。 */
    private String sourceType;
    /** 组件来源在原环境中的主键，结合 sourceType 解释。 */
    private Long sourceId;
    /** 来源资源版本号快照。 */
    private Integer sourceVersion;
    /** 组件在制品压缩包内的相对路径。 */
    private String packagePath;
    /** 组件内容的媒体类型，例如 application/json、application/octet-stream。 */
    private String mediaType;
    /** 内容规范快照的 SHA-256 摘要。 */
    private String contentDigest;
    /** 组件内容大小，单位字节。 */
    private Long contentSize;
    /** 组件来源、版本及其他元数据 JSON。 */
    private String metadataJson;
    /** 记录创建时间。 */
    private LocalDateTime createTime;
}
