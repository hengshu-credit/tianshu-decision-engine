package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.annotation.Version;
import lombok.Data;

import java.time.LocalDateTime;

/** 资源的当前生效指针。用资源类型和业务主键查询，再通过生效版本主键读取不可变快照。 */
@Data
@TableName("governed_resource")
public class GovernedResource {
    /** 资源治理记录主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 受治理的业务资源类型，与资源主键配合定位原始配置。 */
    private String resourceType;
    /** 业务资源 ID。 */
    private Long resourceId;
    /** 所属项目 ID。 */
    private Long projectId;
    /** 当前生效治理版本 ID。 */
    private Long effectiveVersionId;
    /** 当前生效版本号。 */
    private Integer effectiveVersionNo;
    /** 生效状态，ACTIVE=启用，DISABLED=停用，DELETED=已删除。 */
    private String effectiveStatus;
    /** 乐观锁版本。 */
    @Version
    private Integer lockVersion;
    /** 资源治理记录的创建时间。 */
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;
    /** 资源治理记录最近一次更新的时间。 */
    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updateTime;
}
