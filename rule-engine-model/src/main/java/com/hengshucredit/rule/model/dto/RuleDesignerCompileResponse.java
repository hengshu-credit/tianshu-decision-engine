package com.hengshucredit.rule.model.dto;

import lombok.Data;

/** 设计器本次编译的结果。先判断编译是否成功，再展示生成的脚本和发布前检查问题。 */
@Data
public class RuleDesignerCompileResponse {
    /** 当前模型内容是否编译成功，与保存或任务完成状态分别判断。 */
    private boolean compileSuccess;
    /** 编译器返回的结果说明或失败原因。 */
    private String compileMessage;
    /** 编译器基于当前模型生成的可执行脚本。 */
    private String compiledScript;
    /** 标识应由哪个引擎解释编译产物。 */
    private String compiledType;
    /** 本次编译对应的预检详情，可按问题路径定位配置。 */
    private RulePreflightReport preflightReport;
}
