package com.hengshucredit.rule.model;

/**
 * 平台 JSON 响应。使用 {@code ok(data)} 提取领域状态，失败时通过 {@code fail} 分开传递固定提示和具体原因。
 *
 * @param <T> 接口约定的业务数据或诊断报告类型
 */
public class ApiResponse<T> {
    /** 平台内部状态，决定成功标记和 HTTP 状态码。 */
    private PlatformCode status = PlatformCode.SUCCESS;
    /** 这次请求的补充说明，与结果码的固定提示分开。 */
    private String detail;
    /** 用于回查这次请求的执行日志。 */
    private String traceId;
    /** 业务返回值或随错误返回的诊断报告。 */
    private T data;
    /** 当前响应采用的对外码表，仅影响展示。 */
    private transient ExternalCodeMapping externalMapping = ExternalCodeMapping.DEFAULT;

    /** {@return 应用当前对外映射后的结果码} */
    public String getCode() { return externalMapping.code(status); }
    /** {@return 对外结果码对应的固定提示} */
    public String getMessage() { return externalMapping.message(status); }
    /** {@return 内部状态是否为成功，不受结果码映射影响} */
    public boolean isSuccess() { return status == PlatformCode.SUCCESS; }
    /** {@return 当前请求特有的诊断信息，可能为空} */
    public String getDetail() { return detail; }
    /**
     * 补充本次请求的具体原因。
     *
     * @param detail 可对调用方展示的诊断说明
     */
    public void setDetail(String detail) { this.detail = detail; }
    /** {@return 关联调用记录的追踪号，无追踪时可为空} */
    public String getTraceId() { return traceId; }
    /**
     * 关联执行记录。
     *
     * @param traceId 本次调用已经生成的追踪号
     */
    public void setTraceId(String traceId) { this.traceId = traceId; }
    /** {@return 原始业务数据，失败响应也可能携带诊断报告} */
    public T getData() { return data; }
    /**
     * 替换数据并保留原响应状态。
     *
     * @param data 新的响应数据，需要从领域结果提取状态时使用 ok(data)
     */
    public void setData(T data) { this.data = data; }
    /** {@return 用于内部判断及 HTTP 状态选择的平台状态} */
    public PlatformCode status() { return status; }
    /**
     * 为当前响应和已知的嵌套执行结果应用同一套对外码表。内部状态仍用于选择 HTTP 状态。
     *
     * @param mapping 本次响应使用的非空映射快照
     * @return 当前响应对象，便于发送前串联调用
     */
    public ApiResponse<T> mapExternal(ExternalCodeMapping mapping) {
        externalMapping = java.util.Objects.requireNonNull(mapping);
        if (data instanceof com.hengshucredit.rule.model.dto.RuleResult result) result.mapExternal(mapping);
        if (data instanceof com.hengshucredit.rule.model.dto.RuleExperimentExecuteResult result) result.mapExternal(mapping);
        if (data instanceof com.hengshucredit.rule.model.dto.RuleExecutionStatus execution && execution.getResult() != null) execution.getResult().mapExternal(mapping);
        return this;
    }
    /**
     * 设置内部平台状态。
     *
     * @param status 非空状态枚举，外部显示码由映射决定
     */
    public void setStatus(PlatformCode status) { this.status = java.util.Objects.requireNonNull(status); }

    /**
     * 显式设置响应状态、详情和数据，保留已设置的追踪号。
     *
     * @param status 发送响应时采用的非空平台状态
     * @param detail 本次请求的具体原因
     * @param data 随响应返回的业务数据，允许为空
     */
    protected void initialize(PlatformCode status, String detail, T data) {
        setStatus(status);
        this.detail = detail;
        this.data = data;
    }

    /**
     * 包装业务数据。仅当数据实现 {@link PlatformOutcome} 时同步覆盖状态、详情和追踪号。
     *
     * @param data 原样返回的业务对象，普通对象中的同名属性不参与状态判断
     */
    protected void initializeData(T data) {
        this.data = data;
        if (data instanceof PlatformOutcome outcome) {
            setStatus(outcome.platformStatus());
            this.detail = outcome.platformDetail();
            this.traceId = outcome.platformTraceId();
        }
    }

    /**
     * 包装领域结果。若数据实现 {@link PlatformOutcome}，同时提取状态、详情和追踪号。
     * 例如编译失败时仍能带回编译诊断，调用方要检查响应状态。
     *
     * @param <T> 响应数据类型
     * @param data 领域对象或普通数据，允许为空
     * @return 保留原数据的统一响应
     */
    public static <T> ApiResponse<T> ok(T data) {
        ApiResponse<T> response = new ApiResponse<>();
        response.initializeData(data);
        return response;
    }

    /**
     * 创建无需返回数据的成功响应。
     *
     * @param <T> 接口约定的数据类型
     * @return 数据为空的成功响应
     */
    public static <T> ApiResponse<T> ok() { return ok(null); }

    /**
     * 按平台错误分类生成失败响应。
     *
     * @param <T> 接口约定的数据类型
     * @param error 本次调用发生的异常
     * @return 含平台码及诊断的响应
     */
    public static <T> ApiResponse<T> fail(Throwable error) {
        return fail(PlatformErrors.classify(error), PlatformErrors.detail(error));
    }

    /**
     * 构造不附带数据的失败响应。
     *
     * @param <T> 接口约定的响应数据类型
     * @param code 失败对应的平台状态
     * @param detail 本次请求的具体原因，避免包含凭据和内部堆栈
     * @return 固定提示和具体原因分开的响应
     * @throws IllegalArgumentException 错误地传入成功状态
     */
    public static <T> ApiResponse<T> fail(PlatformCode code, String detail) {
        if (code == PlatformCode.SUCCESS) throw new IllegalArgumentException("失败响应不能使用成功码");
        ApiResponse<T> response = new ApiResponse<>();
        response.initialize(code, detail, null);
        return response;
    }

    /**
     * 保留失败请求附带的数据，例如完整的预检报告。
     *
     * @param <T> 诊断数据类型
     * @param code 失败对应的平台状态
     * @param detail 本次失败的具体原因
     * @param data 供调用方继续定位的数据
     * @return 状态仍为失败的响应
     */
    public static <T> ApiResponse<T> fail(PlatformCode code, String detail, T data) {
        ApiResponse<T> response = fail(code, detail);
        response.setData(data);
        return response;
    }
}
