package com.hengshucredit.rule.server.health;

/**
 * 生产规则预热阶段，区分尚未开始、准备中、可用和失败。
 */
public enum RuleWarmupState {
    NOT_STARTED,
    WARMING,
    READY,
    FAILED
}
