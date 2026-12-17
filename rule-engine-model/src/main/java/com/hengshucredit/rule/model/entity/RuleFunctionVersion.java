package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** 函数定义的历史快照。版本对比和恢复按快照定位，区分不可变序号和控制台展示的业务版本。 */
@Data
@TableName("rule_function_version")
public class RuleFunctionVersion implements AccountOwnedRecord {
    /** 服务端记录的控制台账户 ID，历史归属不明时可为空。 */
    @com.baomidou.mybatisplus.annotation.TableField(fill = com.baomidou.mybatisplus.annotation.FieldFill.INSERT, updateStrategy = com.baomidou.mybatisplus.annotation.FieldStrategy.NEVER)
    private Long actorUserId;
    /** 函数版本快照主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 所属函数标识，关联 rule_function.id。 */
    private Long functionId;
    /** 不可变函数快照序号。 */
    private Integer version;
    /** 可供展示和复用的业务版本号。 */
    private Integer businessVersion;
    /**
     * 为函数版本列表和历史对比读取展示版本。
     *
     * @return 优先返回业务版本号，未记录业务版本的旧数据回退到快照序号
     */
    public Integer getDisplayVersion() { return businessVersion == null ? version : businessVersion; }
    /** 函数定义的版本快照 JSON。 */
    private String functionJson;
    /** 版本变更说明。 */
    private String changeLog;
    /** 保存版本快照的操作人。 */
    private String publishBy;

    /** 版本快照保存时间。 */
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime publishTime;
}
