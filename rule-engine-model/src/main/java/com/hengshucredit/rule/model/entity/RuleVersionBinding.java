package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.*;
import lombok.Data;
import java.time.LocalDateTime;

/** 对外业务版本到不可变发布快照的当前指向。覆盖时保留绑定主键并递增代次，供并发校验。 */
@Data
@TableName("rule_version_binding")
public class RuleVersionBinding {
    /** 业务版本绑定主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 规则定义标识。 */
    private Long definitionId;
    /** 规则对外展示的业务版本号。 */
    private Integer versionNo;
    /** 版本绑定代数，每次覆盖该业务版本递增。 */
    private Long generation;
    /** 业务版本当前指向的不可变规则版本快照标识。 */
    private Long snapshotId;
    /** 当前依赖投影。原始发布快照仅用于审计、回放和恢复。 */
    private Long runtimeArtifactId;
    private String runtimeArtifactDigest;
    private String runtimeCompiledScript;
    /** 业务版本状态，0=不可用，1=可用。 */
    private Integer status;
    /** 记录最后更新时间。 */
    private LocalDateTime updateTime;
}
