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
    private RuleRevision revision;
    /** 规则定义的设计版本，不能代替某一份草稿的乐观锁。 */
    private Integer designVersion;
    private boolean compileSuccess;
    private String compileMessage;
    private List<RuleValidationIssue> issues = new ArrayList<>();
}
