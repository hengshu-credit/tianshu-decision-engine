package com.hengshucredit.rule.model.dto;

import com.hengshucredit.rule.model.enums.RuleDraftSourceType;
import lombok.Data;

/** 指定新草稿要复制的修订或发布快照。暂存当前画布时可同时提交模型文本和接口配置。 */
@Data
public class RuleDraftSourceRequest {
    /** REVISION 从规则修订复制，VERSION 从发布快照复制。 */
    private RuleDraftSourceType sourceType;
    /** 与来源类型对应的修订主键或快照主键。 */
    private Long sourceId;
    /** 仅在显式暂存时提交当前页面副本；省略则保持原有来源复制行为。 */
    private String modelJson;
    /** 规则开放接口的请求映射与响应模板 JSON。 */
    private String openApiConfigJson;
    /** 仅显式指定 true 时使用此次传入的接口配置。 */
    private Boolean updateOpenApiConfig;
}
