package com.hengshucredit.rule.model.dto;

import lombok.Data;

/** 审批列表的分页条件。在当前账户可见范围内，先限定任务视角，再按资源类别和审批信息筛选。 */
@Data
public class GovernanceApprovalQuery {
    /** 页码，从 1 开始。 */
    private int pageNum = 1;
    /** 每页申请数，默认 20，服务端限制为 1 到 100。 */
    private int pageSize = 20;
    /** 任务视角，ALL 为全部可见，MINE 为本人申请，PENDING 为待审，COMPLETED 为已结束。 */
    private String taskScope;
    /** 按页签限定资源类型组，有匹配组时优先于单个资源类型。 */
    private String tab;
    /** 筛选一种治理资源类型。 */
    private String resourceType;
    /** 审批单状态，待审视角固定查询 PENDING。 */
    private String status;
    /** 按申请的业务操作筛选。 */
    private String action;
    /** 限定申请所属项目的主键。 */
    private Long projectId;
    /** 按申请人名称模糊匹配。 */
    private String applicant;
    /** 在审批单号或变更摘要中查找的文本。 */
    private String keyword;
}
