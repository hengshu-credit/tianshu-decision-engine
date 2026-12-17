package com.hengshucredit.rule.model.dto;

import lombok.Data;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/** 台账文章草稿与发布快照的共同内容；引用仅保存稳定 ID。 */
@Data
public class LedgerContent {
    /** 台账文章标题。 */
    private String title;
    /** 手工填写或发布时从正文提取的摘要。 */
    private String summary;
    /** 发布时是否从正文重新生成摘要。 */
    private Boolean summaryAuto;
    /** 台账正文，引用素材时保留素材标识。 */
    private String body;
    /** 文章分类对应的类型主键，以字符串传输。 */
    private String category;
    /** 发布到 GLOBAL 或 PROJECT，未定范围的草稿可为 PRIVATE。 */
    private String scope;
    /** 项目级文章的归属项目主键，全局发布时清空。 */
    private Long projectId;
    /** 文章所记业务的发生时间。 */
    private LocalDateTime occurredAt;
    /** 与文章关联的事件主键列表。 */
    private List<Long> eventIds = new ArrayList<>();
    /** 本次修订相对上一版的变更说明。 */
    private String changeSummary;
}
