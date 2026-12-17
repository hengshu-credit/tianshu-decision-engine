package com.hengshucredit.rule.model;

/** 按异常类型归类，不依赖可能变化的异常文本。业务模块可用 PlatformException 保留来源。 */
public final class PlatformErrors {
    /** 仅提供静态异常分类与详情提取方法。 */
    private PlatformErrors() { }

    /**
     * 沿异常链查找首个已识别的平台、数据库、超时或容量错误，再判断最外层的参数和权限异常。
     *
     * @param error 待分类的最外层异常，允许为空
     * @return 命中的内部状态，无法识别时为系统错误
     */
    public static PlatformCode classify(Throwable error) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (current instanceof PlatformException platform) return platform.platformStatus();
            if (current instanceof java.sql.SQLException) return PlatformCode.DATABASE_ERROR;
            if (current instanceof java.util.concurrent.TimeoutException
                    || current instanceof java.net.SocketTimeoutException) return PlatformCode.REQUEST_TIMEOUT;
            if (current instanceof java.util.concurrent.RejectedExecutionException) return PlatformCode.CAPACITY_EXCEEDED;
            if (current == current.getCause()) break;
        }
        if (error instanceof IllegalArgumentException) return PlatformCode.PARAMETER_INVALID;
        if (error instanceof SecurityException) return PlatformCode.PERMISSION_DENIED;
        return PlatformCode.SYSTEM_ERROR;
    }

    /**
     * 提取本次失败原因，供调用方按响应可见范围处理。
     *
     * @param error 非空的最外层异常
     * @return 平台异常的独立详情，普通异常的消息，二者均可能为空
     */
    public static String detail(Throwable error) {
        return error instanceof PlatformException platform ? platform.getDetail() : error.getMessage();
    }
}
