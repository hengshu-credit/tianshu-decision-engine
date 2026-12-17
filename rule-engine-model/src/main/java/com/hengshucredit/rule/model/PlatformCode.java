package com.hengshucredit.rule.model;

/** 平台状态字典。六位标准码按领域、子类和原因划分为 DMMNNN，仅 000000 表示成功。按内部状态选择 HTTP 状态码后再应用对外映射。 */
public enum PlatformCode {
    /** 已完成本次调用，规则的业务判定仍以返回数据为准。 */
    SUCCESS("000000", "成功", 200),
    /** 请求可解析，但字段类型、取值或组合不符合约定。 */
    PARAMETER_INVALID("100001", "入参校验失败", 400),
    /** 缺少必需字段，例如未提供规则执行的 params。 */
    REQUIRED_FIELD_MISSING("100002", "必填字段缺失", 400),
    /** 请求报文无法按约定格式解析。 */
    MALFORMED_REQUEST("100003", "请求格式无效", 400),
    /** 请求使用了接口不支持的 HTTP 方法。 */
    METHOD_NOT_ALLOWED("100004", "请求方法不支持", 405),
    /** 请求体的媒体类型不受支持。 */
    MEDIA_TYPE_UNSUPPORTED("100005", "请求内容类型不支持", 415),
    /** 请求超过接收端的大小限制。 */
    REQUEST_TOO_LARGE("100006", "请求内容超过大小限制", 413),
    /** 报文可识别，但业务约束阻止继续处理。 */
    REQUEST_REJECTED("100007", "请求内容不满足业务约束", 422),
    /** 无法按请求指定的媒体类型返回结果。 */
    RESPONSE_TYPE_UNSUPPORTED("100008", "请求的响应类型不支持", 406),
    /** 规则运行失败且没有更具体的平台错误分类。 */
    RESULT_ERROR("200001", "规则执行失败", 422),
    /** 指定调用范围内找不到可执行的已发布规则。 */
    RULE_NOT_FOUND("201001", "已发布规则不存在", 404),
    /** 当前规则依赖服务端能力，客户端无法直接执行。 */
    LOCAL_EXECUTION_UNSUPPORTED("201002", "规则需要服务端执行", 422),
    /** 设计模型或脚本未通过编译。 */
    RULE_COMPILE_ERROR("201003", "规则编译失败", 422),
    /** 模型推理阶段执行失败。 */
    MODEL_EXECUTION_ERROR("202001", "模型执行失败", 422),
    /** 分流实验执行失败，未提供更具体的错误码。 */
    EXPERIMENT_EXECUTION_ERROR("203001", "分流实验执行失败", 422),
    /** 调用规则函数时出错。 */
    FUNCTION_EXECUTION_ERROR("204001", "函数执行失败", 422),
    /** 调用令牌已失效或超过允许使用的期限。 */
    TOKEN_INVALID("300001", "Token 已过期或失效", 401),
    /** 提交的身份凭据未通过校验。 */
    CREDENTIAL_INVALID("300002", "鉴权凭据无效", 401),
    /** 调用来源地址未通过 IP 白名单校验。 */
    IP_RESTRICTED("300003", "IP 不在访问白名单", 403),
    /** 调用域名未通过白名单校验。 */
    DOMAIN_RESTRICTED("300004", "域名不在访问白名单", 403),
    /** 当前账户已停用，无法继续访问。 */
    ACCOUNT_DISABLED("300005", "账户已停用", 403),
    /** 控制台会话缺失或已失效，需要重新登录。 */
    LOGIN_REQUIRED("301001", "登录会话已失效，请重新登录", 401),
    /** 当前身份无权执行所请求的操作。 */
    PERMISSION_DENIED("301002", "无操作权限", 403),
    /** 可用执行容量或并发许可不足。 */
    CAPACITY_EXCEEDED("400001", "执行容量或并发超过限制", 429),
    /** 单位时间内的请求次数超过限制。 */
    REQUEST_TOO_FREQUENT("400002", "请求过于频繁", 429),
    /** 等待本次请求处理完成的时间超过限制。 */
    REQUEST_TIMEOUT("400003", "请求处理超时", 504),
    /** 同一幂等键已绑定到内容不同的请求。 */
    IDEMPOTENCY_CONFLICT("400004", "幂等键已被不同请求使用", 409),
    /** 原请求仍在运行，调用方可按原标识查询进度。 */
    EXECUTION_IN_PROGRESS("400005", "请求正在执行", 409),
    /** 执行已暂停，等待外数就绪后查询或恢复。 */
    WAITING_EXTERNAL("400006", "外数结果尚未就绪，请查询状态或恢复执行", 202),
    /** 无法确认本次执行的最终结果，重试前应先核对状态。 */
    EXECUTION_UNKNOWN("400007", "执行结果未知，请查询状态后再决定是否重试", 504),
    /** 请求已受理，尚无最终结果。 */
    RESULT_PENDING("400008", "执行结果尚未就绪", 202),
    /** 调用方没有目标产品的访问权限。 */
    PRODUCT_UNAUTHORIZED("500001", "产品无访问权限", 403),
    /** 当日调用额度已用尽。 */
    DAILY_QUOTA_EXCEEDED("500002", "已超过日调用限额", 429),
    /** 当月调用额度已用尽。 */
    MONTHLY_QUOTA_EXCEEDED("500003", "已超过月调用限额", 429),
    /** 请求产品不存在或未授权，对外合并返回这两种情况。 */
    REQUEST_PRODUCT_UNAUTHORIZED("500004", "请求产品不存在或未授权", 403),
    /** 按请求标识未找到目标资源。 */
    RESOURCE_NOT_FOUND("501001", "资源不存在", 404),
    /** 当前资源状态与写入操作的前置条件冲突。 */
    RESOURCE_CONFLICT("501002", "资源状态冲突", 409),
    /** 获取外部数据时供应商接口调用失败。 */
    EXTERNAL_API_ERROR("601001", "外数接口调用失败", 502),
    /** 数据库访问出错，包括异常链中的 SQL 异常。 */
    DATABASE_ERROR("602001", "数据库调用失败", 502),
    /** 名单读写或匹配过程出错。 */
    LIST_ERROR("603001", "名单操作失败", 502),
    /** 远程文件服务调用失败。 */
    SFTP_ERROR("604001", "文件服务调用失败", 502),
    /** 审批或生效时发现治理状态冲突。 */
    GOVERNANCE_CONFLICT("700001", "资源治理状态冲突", 409),
    /** 发布前检查存在阻断项。 */
    PREFLIGHT_FAILED("700002", "发布前校验未通过", 422),
    /** 未能归入其他已知类别的系统错误。 */
    SYSTEM_ERROR("900001", "系统执行异常", 500),
    /** 服务当前无法受理请求。 */
    SERVICE_UNAVAILABLE("900002", "服务暂不可用", 503),
    /** 上游已返回报文，但内容与约定格式不符。 */
    UPSTREAM_RESPONSE_INVALID("900003", "上游响应格式无效", 502),
    /** 上游调用失败，包括未进一步分类的网关错误。 */
    UPSTREAM_CALL_FAILED("900004", "上游调用失败", 502);

    /** 保留前导零的六位标准码。 */
    private final String code;
    /** 不含具体请求数据的平台固定提示。 */
    private final String message;
    /** 向 HTTP 调用方返回该状态时使用的状态码。 */
    private final int httpStatus;

    /**
     * 登记平台结果到统一响应和 HTTP 状态的对应关系。
     *
     * @param code 保留前导零的标准码
     * @param message 固定提示，不拼入本次请求的细节
     * @param httpStatus 对外发送的 HTTP 状态码
     */
    PlatformCode(String code, String message, int httpStatus) {
        this.code = code;
        this.message = message;
        this.httpStatus = httpStatus;
    }

    /**
     * 读取未应用对外映射的标准码。
     *
     * @return 六位字符串，适合记录执行结果和跨端传输
     */
    public String code() { return code; }
    /**
     * 读取状态字典中的默认描述。
     *
     * @return 未覆盖的固定中文提示
     */
    public String message() { return message; }
    /**
     * 为 HTTP 响应选择状态行中的数值。
     *
     * @return 与内部平台状态对应的 HTTP 状态码
     */
    public int httpStatus() { return httpStatus; }

    /**
     * 按标准码原文精确查找，用于恢复已保存的平台状态。
     *
     * @param code 六位平台标准码，保留前导零
     * @return 匹配的枚举，传入 null 或未知码时返回 null
     */
    public static PlatformCode find(String code) {
        if (code == null) return null;
        for (PlatformCode value : values()) if (value.code.equals(code)) return value;
        return null;
    }

    /**
     * 为容器和框架产生的 HTTP 错误选择兜底状态。已掌握业务原因时直接使用对应枚举。
     *
     * @param status 容器或框架提供的 HTTP 状态码
     * @return 通用平台状态，202 表示待处理，未列出的状态归为系统错误
     */
    public static PlatformCode fromHttpStatus(int status) {
        return switch (status) {
            case 200, 201, 204 -> SUCCESS;
            case 202 -> RESULT_PENDING;
            case 400 -> PARAMETER_INVALID;
            case 401 -> TOKEN_INVALID;
            case 403 -> PERMISSION_DENIED;
            case 404 -> RESOURCE_NOT_FOUND;
            case 405 -> METHOD_NOT_ALLOWED;
            case 406 -> RESPONSE_TYPE_UNSUPPORTED;
            case 408, 504 -> REQUEST_TIMEOUT;
            case 409 -> RESOURCE_CONFLICT;
            case 413 -> REQUEST_TOO_LARGE;
            case 415 -> MEDIA_TYPE_UNSUPPORTED;
            case 422 -> REQUEST_REJECTED;
            case 429 -> CAPACITY_EXCEEDED;
            case 502 -> UPSTREAM_CALL_FAILED;
            case 503 -> SERVICE_UNAVAILABLE;
            default -> SYSTEM_ERROR;
        };
    }

    /**
     * 把规则执行结果归一为平台状态。成功标记优先，失败时先查显式标准码，再按运行阶段判断。
     *
     * @param success 执行是否成功，与业务数据中的通过或拒绝分开
     * @param code 失败时记录的平台标准码，可为空
     * @param status 等待、限流或幂等处理等运行阶段，可为空
     * @return 本次执行的状态，无法细分的失败返回 {@link #RESULT_ERROR}
     */
    public static PlatformCode execution(boolean success, String code, String status) {
        if (success) return SUCCESS;
        PlatformCode explicit = find(code);
        if (explicit != null && explicit != SUCCESS) return explicit;
        if (status == null) return RESULT_ERROR;
        return switch (status) {
            case "WAITING_EXTERNAL" -> WAITING_EXTERNAL;
            case "THROTTLED" -> CAPACITY_EXCEEDED;
            case "UNKNOWN", "UNKNOWN_RETRYABLE" -> EXECUTION_UNKNOWN;
            case "CONFLICT" -> IDEMPOTENCY_CONFLICT;
            case "IN_PROGRESS", "RUNNING" -> EXECUTION_IN_PROGRESS;
            default -> RESULT_ERROR;
        };
    }
}
