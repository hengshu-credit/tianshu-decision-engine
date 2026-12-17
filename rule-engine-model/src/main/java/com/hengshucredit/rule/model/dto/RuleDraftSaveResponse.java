package com.hengshucredit.rule.model.dto;

import com.hengshucredit.rule.model.entity.RuleRevision;
import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 保存成功后交给编辑器的新基线。即使 compileSuccess 为 false，草稿也可能已保存。
 * 用 revision.id 和 revision.lockVersion 继续编辑，按 issues 定位错误和警告。
 */
@Data
public class RuleDraftSaveResponse {
    /** 保存后的草稿快照，后续编辑使用其中的主键和锁版本。 */
    private RuleRevision revision;
    /** 规则定义的设计版本，不能代替某一份草稿的乐观锁。 */
    private Integer designVersion;
    /** 当前模型内容是否编译成功，与保存或任务完成状态分别判断。 */
    private boolean compileSuccess;
    /** 编译器返回的结果说明或失败原因。 */
    private String compileMessage;
    /** 编译和校验发现的问题，含严重程度及定位路径。 */
    private List<RuleValidationIssue> issues = new ArrayList<>();
}
