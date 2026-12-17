package com.hengshucredit.rule.model.dto;

import com.hengshucredit.rule.model.entity.RuleListRecord;
import lombok.Data;

/** 暂存一条名单变更。按操作类型解析记录，修改和删除时须定位已有记录。 */
@Data
public class RuleListRecordChangeRequest {
    /** 名单操作，ADD 新增，UPDATE 修改，DELETE 删除。 */
    private String operation;
    /** 待应用的记录内容和目标记录主键。 */
    private RuleListRecord record;
}
