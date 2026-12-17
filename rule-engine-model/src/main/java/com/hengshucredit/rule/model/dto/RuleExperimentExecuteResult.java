package com.hengshucredit.rule.model.dto;

import lombok.Data;
import com.hengshucredit.rule.model.PlatformCode;
import com.hengshucredit.rule.model.PlatformOutcome;

import java.util.ArrayList;
import java.util.List;

/** 一次分流实验的汇总。生产组决定主要执行结果，测试组单列供对照，暂停路由时可按实验追踪号查询进度。 */
@Data
public class RuleExperimentExecuteResult implements PlatformOutcome {
    /** 贯穿路由、生产组与各测试组的实验追踪号。 */
    private String experimentTraceId;
    /** 此次执行的实验编码。 */
    private String experimentCode;
    /** 此次执行的实验名称。 */
    private String experimentName;
    /** 实际采用的实验治理版本主键，未指定时可为空。 */
    private Long versionId;
    /** 选中实验版本的业务展示号。 */
    private Integer version;
    /** 路由阶段最终使用的分流键。 */
    private String requestKey;
    /** 实验是否成功，正常完成时取生产组的执行状态。 */
    private boolean success;
    /** 路由或生产组执行未完成的具体原因。 */
    private String errorMessage;
    /** 显式记录的内部平台码，供区分等待、未知和执行失败。 */
    private String platformCode;
    /** 因路由异常暂停的内部标记，不进入普通序列化字段。 */
    @lombok.Getter(lombok.AccessLevel.NONE)
    @lombok.Setter(lombok.AccessLevel.NONE)
    private transient boolean routingPaused;
    /**
     * 检查路由异常是否导致本次实验暂停。
     *
     * @return 已标记暂停时为 true，调用方据此区分路由等待与分组失败
     */
    public boolean routingPaused() { return routingPaused; }
    /** 路由异常需要保留请求等待恢复时设置内部暂停标记。平台码和错误说明由调用方另行写入。 */
    public void pauseRouting() { routingPaused = true; }
    /** 实验整体耗时，单位为毫秒。 */
    private long executeTimeMs;
    /** 实际承担业务决策的生产组结果，路由暂停时可能为空。 */
    private RuleExperimentGroupResult productionGroup;
    /** 用于对照分析的测试组结果，包括跳过的分组。 */
    private List<RuleExperimentGroupResult> testGroups = new ArrayList<>();
    /** 路由过程中附带的分组标签。 */
    private List<String> tags = new ArrayList<>();

    /** 此次响应采用的展示码表，不改变分流结论。 */
    @lombok.Getter(lombok.AccessLevel.NONE)
    @lombok.Setter(lombok.AccessLevel.NONE)
    private transient com.hengshucredit.rule.model.ExternalCodeMapping externalMapping = com.hengshucredit.rule.model.ExternalCodeMapping.DEFAULT;
    /**
     * 给当前实验结果设置对外码表，保留内部状态和各组业务输出。
     *
     * @param mapping 对外响应使用的非空码表快照
     * @return 更新后的当前实验结果
     */
    public RuleExperimentExecuteResult mapExternal(com.hengshucredit.rule.model.ExternalCodeMapping mapping) { externalMapping = java.util.Objects.requireNonNull(mapping); return this; }
    /**
     * 将实验内部状态映射为调用方可见的结果码。
     *
     * @return 已配置的对外码，未覆盖时返回标准码
     */
    public String getCode() { return externalMapping.code(platformStatus()); }
    /**
     * 读取实验结果对应的对外提示。
     *
     * @return 覆盖后的说明或平台默认提示
     */
    public String getMessage() { return externalMapping.message(platformStatus()); }
    /**
     * 读取本次实验的请求级说明。
     *
     * @return 执行不成功时的具体错误，成功时为 null
     */
    public String getDetail() { return platformDetail(); }
    /**
     * 将实验执行情况转换为平台状态。成功标记优先，失败时保留有效的非成功标准码。
     *
     * @return 执行状态，无法细分的失败归为 EXPERIMENT_EXECUTION_ERROR
     */
    @Override public PlatformCode platformStatus() {
        if (success) return PlatformCode.SUCCESS;
        PlatformCode code = PlatformCode.find(platformCode);
        return code == null || code == PlatformCode.SUCCESS ? PlatformCode.EXPERIMENT_EXECUTION_ERROR : code;
    }
    /**
     * 为统一响应提供路由或生产组的失败详情。
     *
     * @return 成功时为 null，否则返回当前错误说明
     */
    @Override public String platformDetail() { return success ? null : errorMessage; }
    /**
     * 关联统一响应与本次分流追踪。
     *
     * @return 实验级追踪号，各组的规则追踪号另见分组结果
     */
    @Override public String platformTraceId() { return experimentTraceId; }
}
