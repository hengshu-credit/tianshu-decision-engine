package com.hengshucredit.rule.server.auth;

import java.io.IOException;

/** 项目请求体实际读取量超出允许上限时终止缓存，由入口过滤器转为 HTTP 413。 */
public class RequestBodyTooLargeException extends IOException {

    /** 创建受保护报文超限异常，错误中不包含请求原文。 */
    public RequestBodyTooLargeException() {
        super("Protected request body exceeds the configured limit");
    }
}
