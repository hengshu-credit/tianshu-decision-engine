package com.hengshucredit.rule.model.dto;

import lombok.Data;

import java.util.List;
import java.util.Map;

/** 实验中一个分组的路由和执行结果。先区分是否命中或跳过，再查看对应规则的业务输出和轨迹。 */
@Data
public class RuleExperimentGroupResult {
    /** 本次实际采用的分组身份，仅在服务端汇总，保持对外响应协议。 */
    @lombok.Getter(lombok.AccessLevel.NONE)
    private transient Long groupId;
    public Long groupId() { return groupId; }
    /** 本组本次生效的分流百分比，未配置时为空。 */
    @lombok.Getter(lombok.AccessLevel.NONE)
    private transient java.math.BigDecimal ratio;
    public java.math.BigDecimal ratio() { return ratio; }
    /** 本组规则执行追踪号，供回查子调用。 */
    private String traceId;
    /** PRODUCTION 表示生产阶段，TEST 表示对照测试阶段。 */
    private String stage;
    /** 路由结果中的分组编码。 */
    private String groupCode;
    /** 分组的展示名称。 */
    private String groupName;
    /** 冠军组、挑战组或测试组。 */
    private String groupType;
    /** 本组执行的规则编码。 */
    private String ruleCode;
    /** 分组绑定的规则定义主键。 */
    private Long ruleId;
    /** 本次实际命中的规则业务版本号。 */
    private Integer ruleVersion;
    /** 该版本执行时采用的修订主键。 */
    private Long revisionId;
    /** 路由命中、兜底或跳过的原因。 */
    private String routeReason;
    /** 分流条件或比例是否命中本组。 */
    private boolean matched;
    /** 是否未进入本组的实际规则执行。 */
    private boolean skipped;
    /** 本组规则执行是否成功。 */
    private boolean success;
    /** 本组规则的业务返回值。 */
    private Object result;
    /** 本组执行异常时的说明。 */
    private String errorMessage;
    /** 本组运行耗时，单位为毫秒。 */
    private long executeTimeMs;
    /** 该组路由及规则运行时采集的轨迹。 */
    private List<Object> traces;
    /** 解析字段来源后交给本组规则的实际参数。 */
    private Map<String, Object> resolvedParams;
    /** 内部标记，表示本组等待外部数据后才能继续。 */
    @lombok.Getter(lombok.AccessLevel.NONE)
    @lombok.Setter(lombok.AccessLevel.NONE)
    private transient boolean waitingForSource;
    /**
     * 在分组执行暂停或恢复时更新内部等待标记。
     *
     * @param waiting true 表示仍需等待依赖数据，false 表示已解除等待
     */
    public void markWaitingForSource(boolean waiting) { waitingForSource = waiting; }
    /**
     * 供实验汇总阶段判断是否应返回结果待就绪状态。
     *
     * @return 当前分组仍在等待外部数据时为 true
     */
    public boolean waitsForSource() { return waitingForSource; }
}
