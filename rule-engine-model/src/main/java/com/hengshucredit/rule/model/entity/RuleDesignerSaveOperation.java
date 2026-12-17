package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import java.time.LocalDateTime;

/** 设计器保存请求的幂等记录。相同请求标识重试时先比较请求摘要，一致才可复用原保存响应。 */
@Data
@TableName("rule_designer_save_operation")
public class RuleDesignerSaveOperation {
    /** 设计器保存操作主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 规则定义标识。 */
    private Long definitionId;
    /** 调用方请求标识。 */
    private String requestId;
    /** 请求内容的 SHA-256 摘要，用于检查幂等重试内容是否相同。 */
    private String requestDigest;
    /** 首次处理结果快照 JSON。 */
    private String responseJson;
    /** 创建人标识。 */
    private String createBy;
    /** 记录创建时间。 */
    private LocalDateTime createTime;
}
