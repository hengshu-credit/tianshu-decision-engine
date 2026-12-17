package com.hengshucredit.rule.model.dto;

import lombok.Data;
import java.util.ArrayList;
import java.util.List;

/** Java 源码或 JSON 解析得到的一组常量。导入时逐项生成常量配置，组信息供组织和展示。 */
@Data
public class ParsedConstantGroup {
    /** 源类型或导入请求提供的常量组编码。 */
    private String groupCode;
    /** 导入预览中的分组名称。 */
    private String groupLabel;
    /** 脚本中的常量组引用名 */
    private String scriptName;
    /** 本组解析出的常量，按解析顺序排列。 */
    private List<ParsedConstant> constants = new ArrayList<>();
}
