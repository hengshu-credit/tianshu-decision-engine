package com.hengshucredit.rule.model;

/** 跨模块传播的类型化错误；异常描述与响应描述来自同一字典。 */
public class PlatformException extends RuntimeException {
    /** 跨模块传播的内部错误分类。 */
    private final PlatformCode platformStatus;
    /** 与具体请求相关的失败原因。 */
    private final String detail;
    /** 将内部错误转换为对外码和提示的映射快照。 */
    private transient ExternalCodeMapping externalMapping = ExternalCodeMapping.DEFAULT;

    /**
     * 按已知的平台分类报告失败。
     *
     * @param status 用于生成标准码和固定提示的非空状态
     * @param detail 本次失败的具体原因
     */
    public PlatformException(PlatformCode status, String detail) {
        this(status, detail, null);
    }

    /**
     * 包装底层异常，同时保留供平台识别的错误分类和独立诊断。
     *
     * @param status 非空的内部状态
     * @param detail 可单独读取的本次错误说明
     * @param cause 原始异常，可为空
     */
    public PlatformException(PlatformCode status, String detail, Throwable cause) {
        super(status.message(), cause);
        this.platformStatus = status;
        this.detail = detail;
    }

    /**
     * 为调用方读取错误码。
     *
     * @return 当前映射生效后的对外码
     */
    public String getCode() { return externalMapping.code(platformStatus); }
    /**
     * 按当前映射读取异常提示，诊断详情另取 {@link #getDetail()}。
     *
     * @return 对外描述或平台默认提示
     */
    @Override public String getMessage() { return externalMapping.message(platformStatus); }
    /**
     * 替换本异常的展示配置，保留原始分类和异常链。
     *
     * @param mapping 本次调用采用的非空码表
     * @return 当前异常，便于抛出或继续包装
     */
    public PlatformException mapExternal(ExternalCodeMapping mapping) { externalMapping = java.util.Objects.requireNonNull(mapping); return this; }
    /**
     * 读取包装响应时可复用的配置。
     *
     * @return 当前异常使用的映射快照
     */
    public ExternalCodeMapping externalMapping() { return externalMapping; }
    /**
     * 获取供错误分类和 HTTP 状态选择使用的内部状态。
     *
     * @return 构造异常时指定的平台状态
     */
    public PlatformCode platformStatus() { return platformStatus; }
    /**
     * 读取可与固定提示分开展示的诊断。
     *
     * @return 本次失败的具体原因，未提供时为空
     */
    public String getDetail() { return detail; }
}
