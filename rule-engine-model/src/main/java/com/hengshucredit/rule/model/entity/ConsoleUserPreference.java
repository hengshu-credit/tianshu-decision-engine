package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** 一个账户的一项控制台偏好。按账户主键和偏好键读写，值按该偏好的版本约定解析。 */
@Data
@TableName("console_user_preference")
public class ConsoleUserPreference {
    /** 用户偏好主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 控制台用户 ID。 */
    private Long userId;
    /** 区分主题等偏好设置的键。 */
    private String preferenceKey;
    /** 与偏好键对应的配置 JSON。 */
    private String preferenceValue;
    /** 创建用户偏好的操作人。 */
    private String createBy;
    /** 用户偏好的创建时间。 */
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;
    /** 最近更新用户偏好的操作人。 */
    private String updateBy;
    /** 用户偏好最近一次更新的时间。 */
    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updateTime;
}
