package com.hengshucredit.rule.model.dto;
import lombok.Data;
/**
 * 设计器送审请求。revisionId 与 lockVersion 取自最近读到的草稿。
 * 新增发布使用 NEW 或 NEW_FIXED，覆盖发布还需从同一行发布版本数据中取出绑定主键和代次。
 */
@Data
public class RuleDesignerPublishRequest {
    /** 本次请求送审的草稿主键。 */
    private Long revisionId;
    /** 重新读取草稿后取得的乐观锁版本。 */
    private Integer lockVersion;
    /** NEW 新增并设为最新版，NEW_FIXED 新增并保留原最新版，OVERWRITE 覆盖所选业务版本。 */
    private String publishMode;
    /** OVERWRITE 使用 published-versions 返回的 bindingId。行 id 指向历史快照。 */
    private Long targetVersionId;
    /** 目标绑定的 generation。若版本已被其他人覆盖，应重新选择和核对。 */
    private Long targetGeneration;
    /** 审批人可见的变更说明。空白时服务端按修订号生成摘要。 */
    private String comment;
}
