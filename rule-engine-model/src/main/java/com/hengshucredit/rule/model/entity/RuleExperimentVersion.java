package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** 同时冻结实验定义与分组的历史快照。还原路由时读取同一版本的两份配置，避免混用现行分组。 */
@Data
@TableName("rule_experiment_version")
public class RuleExperimentVersion implements AccountOwnedRecord {
    /** 服务端记录的控制台账户 ID，历史归属不明时可为空。 */
    @com.baomidou.mybatisplus.annotation.TableField(fill = com.baomidou.mybatisplus.annotation.FieldFill.INSERT, updateStrategy = com.baomidou.mybatisplus.annotation.FieldStrategy.NEVER)
    private Long actorUserId;
    /** 实验版本快照主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 所属分流实验标识。 */
    private Long experimentId;
    /** 不可变实验快照序号。 */
    private Integer version;
    /** 可供展示和复用的业务版本号。 */
    private Integer businessVersion;
    /**
     * 为实验版本列表和历史对比读取展示版本。
     *
     * @return 优先返回业务版本号，未记录业务版本的旧数据回退到快照序号
     */
    public Integer getDisplayVersion() { return businessVersion == null ? version : businessVersion; }
    /** 实验定义版本快照 JSON。 */
    private String experimentJson;
    /** 实验组配置版本快照 JSON。 */
    private String groupsJson;
    /** 版本变更说明。 */
    private String changeLog;
    /** 保存版本快照的操作人。 */
    private String publishBy;

    /** 版本快照保存时间。 */
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime publishTime;
}
