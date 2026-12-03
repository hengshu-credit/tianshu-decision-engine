package com.hengshucredit.rule.model.dto;

import java.util.List;

/** 已确认处理的 SDK 日志批次。拒收下标以原请求顺序从零开始。 */
public record ClientLogReceipt(int received, List<Rejection> rejected) {
    public static final String HEADER = "X-Rule-Log-Receipt";
    public record Rejection(int index, String code) { }
}
