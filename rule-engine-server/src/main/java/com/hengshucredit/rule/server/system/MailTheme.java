package com.hengshucredit.rule.server.system;

import com.alibaba.fastjson.JSON;
import com.hengshucredit.rule.model.dto.ConsoleThemePreference;
import org.springframework.core.io.ClassPathResource;

import java.awt.Color;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/**
 * 在发送时统一解析邮件和工作簿所用的颜色，预设与控制台共用同一份目录。
 *
 * @param accent 主色
 * @param scrollbarEnd 滚动条渐变终点
 * @param onAccent 主色上的文字
 * @param link 链接颜色
 * @param page 页面背景
 * @param surface 内容底色
 * @param text 正文色
 * @param muted 辅助文字色
 * @param border 边框色
 * @param band 条纹底色
 * @param month 月份分组色
 * @param total 汇总行底色
 * @param track 滚动轨道色
 */
public record MailTheme(String accent, String scrollbarEnd, String onAccent, String link, String page,
                        String surface, String text, String muted, String border, String band,
                        String month, String total, String track) {
    /**
     * 保存控制台主题预设中邮件需要的色值。
     *
     * @param primary 起始主色
     * @param secondary 渐变末色
     * @param gradient 是否采用渐变
     */
    private record Preset(String primary, String secondary, boolean gradient) {}
    private static final Map<String, Preset> PRESETS = loadPresets();
    public static final MailTheme DEFAULT = from(null);

    /**
     * 读取内置主题清单，按预设标识提取颜色和样式。
     *
     * @return 可供多次解析复用的只读预设目录
     */
    private static Map<String, Preset> loadPresets() {
        try {
            var rows = JSON.parseArray(new ClassPathResource("theme-presets.json").getContentAsString(StandardCharsets.UTF_8));
            Map<String, Preset> presets = new HashMap<>();
            for (int i = 0; i < rows.size(); i++) {
                var row = rows.getJSONObject(i);
                presets.put(row.getString("id"), new Preset(row.getString("primary"), row.getString("secondary"),
                        "gradient".equals(row.getString("kind"))));
            }
            return Map.copyOf(presets);
        } catch (IOException e) {
            throw new IllegalStateException("无法读取主题色预设", e);
        }
    }

    /**
     * 根据保存的主题偏好选择亮暗底色和主色，对色弱模式作变换并调整文字对比度。
     *
     * @param saved 当前账户的主题偏好，可为空
     * @return 本次渲染使用的主题颜色集合
     */
    public static MailTheme from(ConsoleThemePreference saved) {
        boolean dark = saved != null && "DARK".equals(saved.getColorScheme());
        Preset preset = PRESETS.getOrDefault(saved == null ? "" : saved.getAccentPreset(), PRESETS.get("PEACH_PINK_GRADIENT"));
        String primary = preset.primary();
        String end = preset.gradient() ? preset.secondary() : primary;
        if (saved != null && "CUSTOM_SOLID".equals(saved.getAccentMode())) {
            primary = saved.getCustomSolidColor();
            end = primary;
        } else if (saved != null && "CUSTOM_GRADIENT".equals(saved.getAccentMode())) {
            var stops = saved.getCustomGradientColors();
            primary = stops.get(0);
            end = stops.get(stops.size() - 1);
        }
        String surface = dark ? "#151D31" : "#FFFFFF";
        String page = dark ? "#0F1629" : "#F6F8FC";
        String text = dark ? "#EDF2FF" : "#172033";
        String muted = dark ? "#C2CCE0" : "#475569";
        String border = dark ? "#34415D" : "#CBD5E1";
        if (saved != null && Boolean.TRUE.equals(saved.getColorWeak())) {
            primary = invert80(primary); end = invert80(end); surface = invert80(surface);
            page = invert80(page); text = invert80(text); muted = invert80(muted); border = invert80(border);
        }
        String link = primary;
        for (int i = 0; i < 10 && contrast(surface, link) < 4.5; i++) link = mix(link, text, .22);
        String onAccent = contrast(primary, "#FFFFFF") >= contrast(primary, "#101525") ? "#FFFFFF" : "#101525";
        return new MailTheme(primary, end, onAccent, link, page, surface, text, muted, border,
                mix(surface, primary, .045), mix(surface, primary, dark ? .18 : .09),
                mix(surface, primary, dark ? .30 : .19), mix(surface, primary, dark ? .12 : .08));
    }

    /**
     * 将原色与反色按八成反色比例混合，模拟色弱模式。
     *
     * @param rgb 初始RGB颜色
     * @return 变换后的十六进制颜色
     */
    private static String invert80(String rgb) {
        Color c = Color.decode(rgb);
        return mix(rgb, hex(255-c.getRed(), 255-c.getGreen(), 255-c.getBlue()), .8);
    }

    /**
     * 逐通道按给定权重混合两种颜色。
     *
     * @param base 底色
     * @param tint 叠加色
     * @param weight 叠加色所占比例
     * @return 四舍五入后的十六进制 RGB 色值
     */
    private static String mix(String base, String tint, double weight) {
        Color a = Color.decode(base), b = Color.decode(tint);
        return hex((int)Math.round(a.getRed()*(1-weight)+b.getRed()*weight),
                (int)Math.round(a.getGreen()*(1-weight)+b.getGreen()*weight),
                (int)Math.round(a.getBlue()*(1-weight)+b.getBlue()*weight));
    }

    /**
     * 统一主题色的文本表示。
     *
     * @param r 红色通道值
     * @param g 绿色通道值
     * @param b 蓝色通道值
     * @return 带井号的六位大写十六进制颜色
     */
    private static String hex(int r, int g, int b) { return String.format("#%02X%02X%02X", r, g, b); }

    /**
     * 为链接和主色文字比较前景与背景的可读性。
     *
     * @param a 待比较色
     * @param b 参考色
     * @return 两个颜色的相对亮度对比度
     */
    private static double contrast(String a, String b) {
        double x = luminance(Color.decode(a)) + .05, y = luminance(Color.decode(b)) + .05;
        return Math.max(x,y) / Math.min(x,y);
    }

    /**
     * 按线性 RGB 的通道权重计算颜色亮度。
     *
     * @param c 待计算的颜色
     * @return 用于比较对比度的相对亮度
     */
    private static double luminance(Color c) {
        return .2126*linear(c.getRed()) + .7152*linear(c.getGreen()) + .0722*linear(c.getBlue());
    }

    /**
     * 将八位 sRGB 通道值转换到线性空间。
     *
     * @param channel 0到255的通道值
     * @return 线性化后的通道强度
     */
    private static double linear(int channel) {
        double s = channel / 255.0;
        return s <= .04045 ? s / 12.92 : Math.pow((s + .055) / 1.055, 2.4);
    }

    /**
     * 以邮件模板约定的变量名提供主题取色。
     *
     * @return 模板字段名与颜色值的映射
     */
    public Map<String, String> templateColors() {
        return Map.of("accent", accent, "onaccent", onAccent, "link", link, "page", page, "surface", surface,
                "textcolor", text, "muted", muted, "border", border, "thumbend", scrollbarEnd, "track", track);
    }
}
