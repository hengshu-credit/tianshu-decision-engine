package com.hengshucredit.rule.model.dto;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/** 名单变更暂存后的校验摘要。先查看能否提交和错误行，再按批次主键及摘要继续处理申请。 */
@Data
public class RuleListChangeBatchResult {
    /** 暂存变更批次的主键。 */
    private Long batchId;
    /** 关联的治理申请主键，尚未创建时可为空。 */
    private Long approvalRequestId;
    /** 当前批次是否满足送审条件。 */
    private boolean submittable;
    /** 提交校验的原始行数。 */
    private Integer totalCount;
    /** 拟新增的记录数。 */
    private Integer addCount;
    /** 拟更新的记录数。 */
    private Integer updateCount;
    /** 拟删除的记录数。 */
    private Integer deleteCount;
    /** 被识别为重复的行数。 */
    private Integer duplicateCount;
    /** 未通过有效性校验的行数。 */
    private Integer invalidCount;
    /** 规范化后的批次内容摘要，供核对送审内容。 */
    private String contentDigest;
    /** 校验中发现的行级错误或整批问题。 */
    private List<String> errors = new ArrayList<>();
}
