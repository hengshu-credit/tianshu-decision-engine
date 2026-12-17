package com.hengshucredit.rule.model.dto;

import java.util.List;

/**
 * 已确认处理的 SDK 日志批次。按原请求下标回查拒收项。
 *
 * @param received 服务端收到的总条数，包含拒收项
 * @param rejected 本批次拒收明细，无拒收时为空列表
 */
public record ClientLogReceipt(int received, List<Rejection> rejected) {
    /** 客户端设为 1 时请求返回逐条拒收信息的协议头。 */
    public static final String HEADER = "X-Rule-Log-Receipt";
    /**
     * 一条未被接收的上报日志，位置对应客户端提交时的顺序。
     *
     * @param index 原请求中的零起始下标
     * @param code 该条日志拒收对应的平台标准码
     */
    public record Rejection(int index, String code) { }
}
