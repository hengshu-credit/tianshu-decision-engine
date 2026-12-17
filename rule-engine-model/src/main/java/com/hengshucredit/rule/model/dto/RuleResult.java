package com.hengshucredit.rule.model.dto;

import lombok.Data;
import com.hengshucredit.rule.model.PlatformCode;
import com.hengshucredit.rule.model.PlatformOutcome;
import java.util.List;

/**
 * 一次规则运行的领域结果。success 表示执行是否完成且成功，业务结论取 result。
 * 例如规则正常返回 false 时，success 仍可为 true。追踪号用于关联执行日志和恢复请求。
 */
@Data
public class RuleResult implements PlatformOutcome {
    /** 本次逻辑执行的根追踪号，恢复请求沿用此值。 */
    private String traceId;
    /** 规则产出的业务结果，按接口定义解析。 */
    private Object result;
    /** 按需采集的执行轨迹，关闭追踪时可为空。 */
    private List<Object> traces;
    /** 引擎是否成功执行，与业务通过或拒绝分开。 */
    private boolean success;
    /** 执行未成功时向调用方说明的原因。 */
    private String errorMessage;
    /** 本次规则执行耗时，单位为毫秒。 */
    private long executeTimeMs;
    /** 跨请求恢复信息；不引入新的执行 ID，始终以 traceId 作为根关联。 */
    private boolean resumed;
    /** 同一根追踪号下的执行尝试序号。 */
    private int attemptNo;
    /** 恢复执行时复用已有结果的步骤数。 */
    private int reusedCount;
    /** 恢复执行时重新运行的步骤数。 */
    private int reexecutedCount;
    /** 恢复与容量控制等路径的状态，如 WAITING_EXTERNAL、UNKNOWN、THROTTLED，可为空。 */
    private String executionStatus;
    /** THROTTLED 时的平台容量资源编码，不以错误文案推断资源类型。 */
    private String capacityResource;
    /** 平台错误码；执行成功时为空。 */
    private String platformCode;
    /** 服务端建议重试等待时间（毫秒）。 */
    private Long retryAfterMs;
    /** 本次实际使用的规则修订主键，无法归属到修订时可为空。 */
    private Long revisionId;
    /** 配合修订主键核对执行制品，避免按当前线上版本反推历史执行。 */
    private String artifactDigest;
    /** 显式选择控制台测试来源时回传，供页面核对结果归属。 */
    private RuleTestExecutionIdentity executionIdentity;
    /** 可定位到本次执行模型的业务诊断，不包含输入值或凭据。 */
    private List<RuleValidationIssue> executionIssues;
    /** 保留底层执行信息，控制台按需展开。 */
    private String executionErrorDetail;

    /** 仅影响对外结果码和固定提示的映射快照。 */
    @lombok.Getter(lombok.AccessLevel.NONE)
    @lombok.Setter(lombok.AccessLevel.NONE)
    private transient com.hengshucredit.rule.model.ExternalCodeMapping externalMapping = com.hengshucredit.rule.model.ExternalCodeMapping.DEFAULT;
    /**
     * 指定此结果对外展示的码表。
     *
     * @param mapping 当前生效的非空映射快照
     * @return 当前结果，内部执行状态保持不变
     */
    public RuleResult mapExternal(com.hengshucredit.rule.model.ExternalCodeMapping mapping) { externalMapping = java.util.Objects.requireNonNull(mapping); return this; }
    /** {@return 按当前映射输出的执行结果码} */
    public String getCode() { return externalMapping.code(platformStatus()); }
    /** {@return 与对外结果码对应的说明} */
    public String getMessage() { return externalMapping.message(platformStatus()); }
    /** {@return 失败时的具体错误信息，成功时为 null} */
    public String getDetail() { return platformDetail(); }
    /**
     * 按成功标记、内部错误码和执行阶段依次解析统一响应状态。
     *
     * @return 本次运行的内部状态，保留等待、限流和幂等冲突等区别
     */
    @Override public PlatformCode platformStatus() {
        return PlatformCode.execution(success, platformCode, executionStatus);
    }
    /**
     * 为统一响应提供本次规则执行的错误详情。
     *
     * @return 成功时为 null，失败或等待时返回当前错误说明
     */
    @Override public String platformDetail() { return success ? null : errorMessage; }
    /**
     * 向外层响应透传执行日志的关联标识。
     *
     * @return 本次规则请求的根追踪号
     */
    @Override public String platformTraceId() { return traceId; }
}
