package com.hengshucredit.rule.model.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/** 当前账户的控制台外观偏好。按配置版本解析配色、布局和无障碍选项，切换主题时保留自定义色值。 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ConsoleThemePreference {
    /** 主题配置的结构版本，供兼容旧偏好。 */
    private Integer schemaVersion;
    /** 控制台使用的明暗配色方案。 */
    private String colorScheme;
    /** 主色来源，区分预设、纯色和自定义渐变。 */
    private String accentMode;
    /** 所选预设主色的标识。 */
    private String accentPreset;
    /** 自定义纯色模式使用的颜色值。 */
    private String customSolidColor;
    /** 按渐变顺序保存的色标列表。 */
    private List<String> customGradientColors;
    /** 渐变的绘制方式。 */
    private String customGradientType;
    /** 线性渐变的方向角，单位为度。 */
    private Integer customGradientAngle;
    /** 工作台导航菜单的布局位置。 */
    private String navigationLayout;
    /** 侧栏使用的配色方案。 */
    private String sidebarTheme;
    /** 主内容区域的宽度模式。 */
    private String contentWidth;
    /** 表格区域的滚动方式。 */
    private String tableScrollMode;
    /** 页面滚动时是否固定侧栏。 */
    private Boolean fixedSidebar;
    /** 是否启用色弱辅助显示。 */
    private Boolean colorWeak;
}
