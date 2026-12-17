package com.hengshucredit.rule.model.dto;

import lombok.Data;

/** 以已有资源快照创建恢复申请。选择新业务版本或复用来源版本号，历史快照本身保持不变。 */
@Data
public class GovernanceRestoreRequest {
    /** 待恢复的历史治理版本主键。 */
    private Long sourceVersionId;
    /** 默认 NEW 创建新业务版本，REUSE 复用来源业务版本号。 */
    private String restoreMode = "NEW";
}
