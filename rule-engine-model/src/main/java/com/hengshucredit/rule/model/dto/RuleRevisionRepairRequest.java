package com.hengshucredit.rule.model.dto;

import lombok.Data;

/** 根据修复预览创建规则修订。提交预览时读取的摘要，供服务端确认来源和修复内容仍然一致。 */
@Data
public class RuleRevisionRepairRequest {
    /** 修复预览识别的来源修订主键，无来源时按预览结果留空。 */
    private Long sourceRevisionId;
    /** 服务端上次返回的预览摘要，提交修复时原样回传。 */
    private String previewDigest;
}
