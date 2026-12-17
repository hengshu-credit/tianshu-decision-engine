package com.hengshucredit.rule.model.dto;

import lombok.Data;

/** 更新规则草稿的模型及可选接口配置。按定义与修订主键定位目标，提交读取时的锁版本以防并发覆盖。 */
@Data
public class RuleDraftSaveRequest {
    /** 草稿所属的规则定义主键。 */
    private Long definitionId;
    /** 待更新的草稿修订主键。 */
    private Long revisionId;
    /** 上次读取草稿时取得的并发校验版本。 */
    private Integer lockVersion;
    /** 完整的规则设计模型 JSON 文本。 */
    private String modelJson;
    /** 规则开放接口的请求映射与响应模板 JSON。 */
    private String openApiConfigJson;
    /** 仅显式指定 true 时使用此次传入的接口配置。 */
    private Boolean updateOpenApiConfig;
}
