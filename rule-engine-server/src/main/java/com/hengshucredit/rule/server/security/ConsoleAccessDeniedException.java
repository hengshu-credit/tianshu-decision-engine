package com.hengshucredit.rule.server.security;

/** 控制台模块或目标范围未授权时抛出的异常，交给统一异常处理器生成禁止访问响应。 */
public class ConsoleAccessDeniedException extends RuntimeException {
    /**
     * 构造权限拒绝说明，保留缺少的权限或拒绝原因。
     *
     * @param permission 所需权限编码或业务拒绝说明
     */
    public ConsoleAccessDeniedException(String permission) { super("没有操作权限: " + permission); }
}
