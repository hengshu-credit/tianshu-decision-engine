package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** 制品组件在指定部署中的本地对应关系。以部署主键和包内组件标识定位，再按资源类型解析目标主键。 */
@Data
@TableName("artifact_resource_binding")
public class ArtifactResourceBinding {
    /** 部署组件绑定主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 关联制品部署记录标识。 */
    private Long deploymentId;
    /** 制品包内稳定且唯一的组件标识。 */
    private String componentId;
    /** 目标资源的类型，决定从哪个资源表解析 targetResourceId。 */
    private String resourceType;
    /** 经部署方明确指定的本地资源主键。 */
    private Long targetResourceId;
    /** 资源绑定配置的 SHA-256 摘要。 */
    private String bindingDigest;
    /** 记录创建时间。 */
    private LocalDateTime createTime;
}
