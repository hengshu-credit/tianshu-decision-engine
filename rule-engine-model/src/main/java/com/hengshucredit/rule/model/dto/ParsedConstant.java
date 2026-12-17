package com.hengshucredit.rule.model.dto;

import lombok.Data;

/** 导入时识别的一条常量定义。保留原编码、类型和值文本，供预览和后续创建变量草稿。 */
@Data
public class ParsedConstant {
    /** 源内容中的常量标识，保留原始命名。 */
    private String constCode;
    /** 常量的可读名称或来源说明。 */
    private String constLabel;
    /** 脚本中的常量名 */
    private String scriptName;
    /** 从声明或值识别的引擎数据类型。 */
    private String constType;
    /** 导入预览使用的常量值文本。 */
    private String constValue;
}
