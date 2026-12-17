package com.hengshucredit.rule.model.dto;

import com.hengshucredit.rule.model.enums.RuleDraftSourceType;
import lombok.Data;

/**
 * 编译和保存共用的画布快照。外层请求是 JSON 对象，其中 modelJson 是序列化一次的字符串。
 * 例如脚本模型的内层内容为 {@code {"script":"return 42;"}}。
 */
@Data
public class RuleDesignerCompileRequest {
    /** 当前画布的完整模型，允许包含未保存的修改。复用编译结果时须保持原文一致。 */
    private String modelJson;
    /** 与 sourceId 同传或同省。省略时以当前工作区为基础，指定时按修订或发布快照解释来源。 */
    private RuleDraftSourceType sourceType;
    /** REVISION 传修订主键，VERSION 传发布快照主键。业务版本号不用于此处。 */
    private Long sourceId;
}
