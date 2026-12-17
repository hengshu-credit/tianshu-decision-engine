package com.hengshucredit.rule.server.dashboard;

import java.util.Set;

import static com.hengshucredit.rule.server.dashboard.DashboardMapping.JsonSource.INPUT;
import static com.hengshucredit.rule.server.dashboard.DashboardMapping.JsonSource.OUTPUT;

/** 定义看板允许选择的指标、数据来源和兼容的字段类型。 */
public enum DashboardMetricField {
    REQUEST_ID("请求编号", INPUT, false),
    DEVICE_ID("设备编号", INPUT, false),
    LONGITUDE("经度", INPUT, true),
    LATITUDE("纬度", INPUT, true),
    PERIOD("期数", INPUT, true),
    AMOUNT("金额", INPUT, true),
    DECISION_RESULT("决策结果", OUTPUT, false);

    private static final Set<String> NON_SCALAR_TYPES =
            Set.of("OBJECT", "LIST", "MAP");

    private final String displayName;
    private final DashboardMapping.JsonSource defaultJsonSource;
    private final boolean numeric;

    /**
     * 初始化看板指标字段的运行参数。
     *
     * @param displayName 显示名称
     * @param defaultJsonSource 默认JSON取值来源
     * @param numeric 该指标是否要求数值类型
     */
    DashboardMetricField(String displayName,
                         DashboardMapping.JsonSource defaultJsonSource,
                         boolean numeric) {
        this.displayName = displayName;
        this.defaultJsonSource = defaultJsonSource;
        this.numeric = numeric;
    }

    /**
     * 取得指标在看板上的显示名称。
     *
     * @return 指标在看板上的显示名称
     */
    public String displayName() {
        return displayName;
    }

    /**
     * 确定默认从输入还是输出中读取该指标。
     *
     * @return JSON取值来源
     */
    public DashboardMapping.JsonSource defaultJsonSource() {
        return defaultJsonSource;
    }

    /**
     * 检查选择的字段类型能否用于该指标。调用入口见 {@code DashboardMappingService.resolveOne}。
     *
     * @param type 用于选择处理分支的类型
     * @return 满足条件时返回 true，否则返回 false
     */
    public boolean acceptsType(String type) {
        if (type == null || type.isBlank()) return false;
        String normalized = type.trim().toUpperCase();
        return numeric ? "NUMBER".equals(normalized)
                : !NON_SCALAR_TYPES.contains(normalized);
    }
}
