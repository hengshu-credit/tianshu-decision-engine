package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** 执行追踪号的资源归属登记。用追踪号查找作用域、资源类型和主键，沿父追踪号还原调用关系。 */
@Data
@TableName("rule_trace_registry")
public class RuleTraceRegistry {
    /** 全局唯一追踪 ID。 */
    @TableId
    private String traceId;
    /** 标识模型或调用模块的追踪类型短码，供区分不同执行来源。 */
    private String traceType;
    /** 追踪作用域，G=全局，P=项目级。 */
    private String scopeType;
    /** 四位三十六进制作用域码，全局为 0000，项目级由项目标识编码。 */
    private String scopeCode;
    /** 项目 ID。 */
    private Long projectId;
    /** 产生追踪号的业务资源类型，和资源主键一起定位来源。 */
    private String resourceType;
    /** 资源 ID。 */
    private Long resourceId;
    /** 资源编码快照。 */
    private String resourceCode;
    /** 父规则追踪 ID。 */
    private String parentTraceId;
    /** 执行追踪登记的创建时间。 */
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;
}
