package com.hengshucredit.rule.model.dto;

import lombok.Data;

/** 为指定审批单补充处理意见。批准或驳回由调用的审核操作决定。 */
@Data
public class GovernanceReviewRequest {
    /** 审批人对本次处理的说明或驳回原因。 */
    private String comment;
}
