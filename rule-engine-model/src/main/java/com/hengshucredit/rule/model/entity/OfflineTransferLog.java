package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** 离线迁移包的导出或导入记录。按包摘要核对同一份迁移内容，详情保留根资源、映射和预检结论。 */
@Data
@TableName("offline_transfer_log")
public class OfflineTransferLog implements AccountOwnedRecord {
    /** 服务端记录的控制台账户 ID，历史归属不明时可为空。 */
    @com.baomidou.mybatisplus.annotation.TableField(fill = com.baomidou.mybatisplus.annotation.FieldFill.INSERT, updateStrategy = com.baomidou.mybatisplus.annotation.FieldStrategy.NEVER)
    private Long actorUserId;
    /** 离线迁移记录主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 迁移操作，EXPORT=导出，IMPORT=导入。 */
    private String operationType;
    /** 操作状态，SUCCESS=成功，FAILED=失败。 */
    private String status;
    /** 操作人标识。 */
    private String operator;
    /** 完整离线迁移包的 SHA-256 摘要。 */
    private String packageDigest;
    /** 离线导出或导入的根资源标识列表 JSON。 */
    private String rootsJson;
    /** 迁移涉及的资源数量。 */
    private Integer resourceCount;
    /** 迁移预检、映射及处理结果详情 JSON。 */
    private String contentJson;
    /** 失败原因或异常说明。 */
    private String errorMessage;
    /** 记录创建时间。 */
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;
}
