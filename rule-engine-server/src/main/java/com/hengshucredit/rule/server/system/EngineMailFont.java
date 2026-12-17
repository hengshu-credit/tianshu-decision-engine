package com.hengshucredit.rule.server.system;

import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;

import java.util.Map;
import java.util.stream.Collectors;

/**
 * 邮件使用与控制台一致的字体、可变轴和中文后备字体。
 *
 * @param family 字体族名称
 * @param variation CSS可变轴设置
 * @param file 随邮件内嵌的字体资源
 * @param mimeType 资源的媒体类型
 */
public record EngineMailFont(String family, String variation, Resource file, String mimeType) {
    private static final String DEFAULT_FAMILY = "阿里妈妈方圆体 VF";

    /**
     * 缺少品牌字体配置时使用随平台发布的可变字体。
     *
     * @return 含默认字重与轴设置的内置字体
     */
    public static EngineMailFont engineDefault() {
        return new EngineMailFont(DEFAULT_FAMILY, "'wght' 600, 'BEVL' 80",
                new ClassPathResource("brand/fonts/font.woff2"), "font/woff2");
    }

    /**
     * 把样式坐标转换成邮件行内可用的轴声明。
     *
     * @param coordinates 可变轴标签及其坐标
     * @return 逗号分隔的轴值列表，无轴时为 normal
     */
    static String axes(Map<?, ?> coordinates) {
        if (coordinates.isEmpty()) return "normal";
        return coordinates.entrySet().stream()
                .map(axis -> quote(axis.getKey().toString()) + " " + axis.getValue())
                .collect(Collectors.joining(", "));
    }

    /**
     * 构造引用邮件内嵌资源的字体声明。
     *
     * @return 供邮件样式表使用的字体定义
     */
    public String faceCss() {
        return "/* 阿里妈妈方圆体 VF 版权所有 © 淘宝（中国）软件有限公司（阿里妈妈） */"
                + "@font-face{font-family:'TianshuMailFace';src:url('cid:tianshu-font');font-style:normal;font-weight:100 900}";
    }

    /**
     * 根据上传或本机字体来源决定优先级，并追加系统中文字体回退。
     *
     * @return 含字体族与可变轴的行内 CSS
     */
    public String inlineCss() {
        String stack = mimeType.equals("font/woff2") && !DEFAULT_FAMILY.equals(family)
                ? quote(family) + ",'TianshuMailFace'" : "'TianshuMailFace'," + quote(family);
        return "font-family:" + stack + ",'PingFang SC','Microsoft YaHei',sans-serif;font-variation-settings:" + variation;
    }

    /**
     * 生成安全的 CSS 单引号字符串，对特殊字符做十六进制转义。
     *
     * @param value 字体名称或轴标签原文
     * @return 可嵌入字体或轴声明的字符串
     */
    private static String quote(String value) {
        var css = new StringBuilder("'");
        value.codePoints().forEach(c -> {
            if (Character.isLetterOrDigit(c) || c == ' ' || c == '-' || c == '_') css.appendCodePoint(c);
            else css.append('\\').append(Integer.toHexString(c)).append(' ');
        });
        return css.append('\'').toString();
    }
}
