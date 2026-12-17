package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** 已冻结或导入的决策制品。按清单和组件摘要核验执行内容，下载校验另用完整压缩包摘要。 */
@Data
@TableName("decision_artifact")
public class DecisionArtifact {
    /** 决策制品主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 规则定义标识。 */
    private Long definitionId;
    /** 规则修订标识。 */
    private Long revisionId;
    /** 决策内容的 SHA-256 摘要，用于核对执行身份。 */
    private String artifactDigest;
    /** 完整制品包的 SHA-256 摘要。 */
    private String packageDigest;
    /** 标识清单和组件布局的制品包格式版本。 */
    private String formatVersion;
    /** 制品清单，包含组件和依赖身份 JSON。 */
    private String manifestJson;
    /** 制品或模型的校验报告 JSON。 */
    private String validationReportJson;
    /** 运行环境与依赖版本约束 JSON。 */
    private String runtimeConstraintsJson;
    /** 制品包的二进制内容或不可变存储引用，备份与恢复须保留原始字节。 */
    private byte[] packageContent;
    /** 完整制品压缩包大小，单位字节。 */
    private Long packageSize;
    /** 创建人标识。 */
    private String createBy;
    /** 记录创建时间。 */
    private LocalDateTime createTime;
}
