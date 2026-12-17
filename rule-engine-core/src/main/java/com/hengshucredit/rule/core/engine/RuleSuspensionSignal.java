package com.hengshucredit.rule.core.engine;

/** 受控暂停信号，交给执行协调器保留订单与检查点，不转换为普通脚本失败。 */
public class RuleSuspensionSignal extends IllegalStateException {
    /**
     * 将受控暂停向外层协调器传播，保留触发等待的原始原因。
     *
     * @param message 暂停说明
     * @param cause 触发暂停的异常
     */
    public RuleSuspensionSignal(String message, Throwable cause) {
        super(message, cause);
    }
}
