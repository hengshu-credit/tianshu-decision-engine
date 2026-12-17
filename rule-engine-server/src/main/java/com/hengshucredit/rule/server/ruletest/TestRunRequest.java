package com.hengshucredit.rule.server.ruletest;

import com.hengshucredit.rule.model.dto.RuleTestExecutionSource;

import java.util.List;
import java.util.Map;

/** 单笔与批量共用的测试输入。仅离线模式接收系统字段与来源结果。 */
public record TestRunRequest(String targetType, Long targetId, Long projectId,
                             RuleTestExecutionSource executionSource, Long versionId, String mode,
                             boolean batch, List<Map<String, Object>> rows, String fileDigest,
                             Long scenarioId, String expectationJson, String expectedResponseJson) {
    public TestRunRequest(String targetType, Long targetId, Long projectId, RuleTestExecutionSource source,
                          Long versionId, String mode, boolean batch, List<Map<String,Object>> rows, String digest) {
        this(targetType,targetId,projectId,source,versionId,mode,batch,rows,digest,null,null,null);
    }
    public boolean offline() { return "OFFLINE".equals(mode); }
    public boolean experiment() { return "EXPERIMENT".equals(targetType); }
}
