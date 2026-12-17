package com.hengshucredit.rule.server.health;

/**
 * ONNX 预热的未启动、执行中、已就绪与失败四种状态。
 */
public enum OnnxWarmupState {
    NOT_STARTED,
    WARMING,
    READY,
    FAILED
}
