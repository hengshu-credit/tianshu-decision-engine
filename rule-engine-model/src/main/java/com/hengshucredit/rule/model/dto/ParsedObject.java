package com.hengshucredit.rule.model.dto;

import lombok.Data;
import java.util.ArrayList;
import java.util.List;

/** 数据对象导入时的解析结果。按本层字段和嵌套对象还原源结构，供界面预览和确认导入。 */
@Data
public class ParsedObject {
    /** 源对象编码，保留原始名称。 */
    private String objectCode;
    /** 导入预览中的对象名称。 */
    private String objectLabel;
    /** 脚本中的对象引用名 */
    private String scriptName;
    /** 本对象下识别出的字段及嵌套层级。 */
    private List<ParsedField> fields = new ArrayList<>();
    /** 源结构中解析出的其他嵌套对象定义。 */
    private List<ParsedObject> nestedObjects = new ArrayList<>();
}
