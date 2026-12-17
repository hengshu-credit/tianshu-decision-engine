package com.hengshucredit.rule.model.dto;

import lombok.Data;

/** 导入预览中的对象字段。保留原始名称和嵌套层级，保存时把临时父子引用转换为持久化主键。 */
@Data
public class ParsedField {
    /** 源字段名，保留导入时的大小写和下划线。 */
    private String fieldName;
    /** 从字段说明等信息取得的展示名称。 */
    private String fieldLabel;
    /** 脚本中的字段名 */
    private String scriptName;
    /** 解析阶段临时 ID，用于 JSON 嵌套字段落库时重建父子关系 */
    private Long tempId;
    /** 引擎识别的字段数据类型。 */
    private String varType;
    /** 来源对象编码，供导入预览和旧格式兼容使用。 */
    private String refObjectCode;
    /** 已绑定时保存目标数据对象主键，落库按 ID 关联。 */
    private Long refObjectId;
    /** 集合元素类型，用于还原列表字段的结构。 */
    private String genericType;
    /**
     * 父字段 ID（用于表达嵌套层级关系）。
     * 顶层字段 parentFieldId 为 null。
     * 嵌套在某个 OBJECT 字段内部的子字段，其 parentFieldId 指向父字段在同对象中的字段 ID。
     */
    private Long parentFieldId;
}
