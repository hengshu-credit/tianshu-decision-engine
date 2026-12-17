package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import java.time.LocalDateTime;

/** 指定项目访问模式下的账户授权清单。每行授予一个项目的访问范围，实际操作仍需模块权限。 */
@Data
@TableName("console_user_project")
public class ConsoleUserProject {
    /** 账户项目授权主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 控制台账户标识。 */
    private Long userId;
    /** 指定访问范围内获授权的项目主键。 */
    private Long projectId;
    /** 创建人标识。 */
    private String createBy;
    /** 记录创建时间。 */
    private LocalDateTime createTime;
}
