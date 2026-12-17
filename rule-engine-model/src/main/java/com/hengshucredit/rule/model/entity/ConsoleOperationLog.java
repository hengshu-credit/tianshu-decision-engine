package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import java.time.LocalDateTime;

/** 控制台页面和接口的操作记录。连续相同操作可合并，首次进入、最后完成和累计耗时分别记录。 */
@Data
@TableName("console_operation_log")
public class ConsoleOperationLog {
    /** 控制台操作日志主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 控制台账户标识。 */
    private Long userId;
    /** 操作账户名称快照。 */
    private String username;
    /** 发生操作的控制台模块编码。 */
    private String module;
    /** 本次业务动作，区分查看、编辑、测试和发布等操作。 */
    private String action;
    /** 业务请求的 HTTP 方法，内部通知事件使用 INTERNAL。 */
    private String requestMethod;
    /** 接口请求路径。 */
    private String requestPath;
    /** 发起操作的控制台页面路径。 */
    private String pagePath;
    /** 操作发生时的资源类型，与目标标识一起定位对象。 */
    private String targetType;
    /** 操作目标标识快照。 */
    private String targetId;
    /** 操作目标名称快照。 */
    private String targetName;
    /** 操作结果，SUCCESS=成功，FAILED=失败，DENIED=鉴权或权限拒绝。 */
    private String outcome;
    /** 本次操作返回的 HTTP 状态码。 */
    private Integer resultCode;
    /** 本次操作关联的业务版本标识。 */
    private String targetVersion;
    /** 操作与变更摘要。 */
    private String changeSummary;
    /** 操作客户端网络地址。 */
    private String clientIp;
    /** 本次控制台请求携带的浏览器标识、语言及客户端提示请求头的白名单摘要。 */
    private String browserHeadersJson;
    /** 连续相同操作累计耗时，单位毫秒。 */
    private Long durationMs;
    /** 首次操作进入时间。 */
    private LocalDateTime createTime;
    /** 连续相同操作最后一次完成的时间。 */
    private LocalDateTime leaveTime;
}
