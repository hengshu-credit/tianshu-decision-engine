package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** 一次制品部署的目标与处理结果。按部署主键查询组件绑定，用兼容性报告和绑定报告定位未能落地的资源。 */
@Data
@TableName("artifact_deployment")
public class ArtifactDeployment {
    /** 制品部署主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 决策制品标识。 */
    private Long artifactId;
    /** 目标部署环境编码。 */
    private String environmentCode;
    /** 部署到目标环境的规则定义标识。 */
    private Long targetDefinitionId;
    /** 是否在目标环境新建规则，0=绑定已有规则，1=新建规则。 */
    private Integer createRule;
    /** 部署结果状态，DEPLOYED=已成功部署。 */
    private String status;
    /** 目标环境兼容性校验报告 JSON。 */
    private String compatibilityReportJson;
    /** 制品组件与目标资源绑定报告 JSON。 */
    private String bindingReportJson;
    /** 失败原因或异常说明。 */
    private String errorMessage;
    /** 部署操作人标识。 */
    private String deployBy;
    /** 制品部署完成时间。 */
    private LocalDateTime deployTime;
    /** 记录创建时间。 */
    private LocalDateTime createTime;
}
