package com.hengshucredit.rule.server.service;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.regex.Pattern;

/** 判断编码是否占用平台保留标识，仅在比较时折叠字符，保留用户输入的原始拼写。 */
public final class ReservedContentCode {
    /**
     * 封装保留内容编码使用的目录。
     *
     * @param keywords 关键字集合
     * @param engineCodes 引擎编码
     * @param managedFunctions 受管函数
     * @param resourceFields 资源字段
     * @param engineCodePatterns 引擎编码模式
     */
    private record Catalog(Set<String> keywords, Set<String> engineCodes, Set<String> managedFunctions,
                           Map<String, String> resourceFields, Set<String> engineCodePatterns) { }
    private static final Catalog CATALOG = load();

    private static final Pattern GENERATED = Pattern.compile(String.join("|", CATALOG.engineCodePatterns()));

    /** 仅提供静态操作，禁止外部实例化。 */
    private ReservedContentCode() { }

    /**
     * 读取平台保留的资源编码目录。
     *
     * @return 目录
     */
    private static Catalog load() {
        try (InputStream input = ReservedContentCode.class.getResourceAsStream("/reserved-codes.json")) {
            Catalog source = new ObjectMapper().readValue(input, Catalog.class);
            return new Catalog(fold(source.keywords()), fold(source.engineCodes()), fold(source.managedFunctions()), Map.copyOf(source.resourceFields()), source.engineCodePatterns());
        } catch (IOException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    /**
     * 为保留编码冲突比较统一文本表示。供 {@code load} 使用。
     *
     * @param codes 编码
     * @return 折叠集合
     */
    private static Set<String> fold(Set<String> codes) {
        return codes.stream().map(code -> code.toLowerCase(Locale.ROOT)).collect(Collectors.toUnmodifiableSet());
    }

    /**
     * 定位当前资源保存业务编码的字段。
     *
     * @param type 用于选择处理分支的类型
     * @return 当前资源保存业务编码的字段
     */
    public static String resourceField(String type) {
        return CATALOG.resourceFields().get(type);
    }

    /**
     * 为占用保留编码的配置生成错误说明。调用入口见 {@code requireAllowed}。
     *
     * @param value 待处理的原值
     * @return 错误，无可用值时返回 null
     */
    public static String error(String value) {
        if (value == null) return null;
        String code = value.strip();
        String key = code.toLowerCase(Locale.ROOT);
        if (CATALOG.keywords().contains(key)) return "“" + code + "”是语言关键字，请更换编码";
        if (CATALOG.engineCodes().contains(key) || CATALOG.managedFunctions().contains(key) || GENERATED.matcher(key).matches()) return "“" + code + "”是引擎内置编码，请更换编码";
        return null;
    }

    /**
     * 判断是否沿用原编码或已修正历史冲突。
     * A previously immutable code may be corrected once if the stored value now collides.
     *
     * @param stored 已保存的值
     * @param proposed 拟写入的新值
     * @return 是否沿用原编码或已修正历史冲突
     */
    public static boolean sameOrRepaired(String stored, String proposed) {
        return java.util.Objects.equals(stored, proposed)
                || error(stored) != null && proposed != null && !proposed.isBlank() && error(proposed) == null;
    }

    /**
     * 拒绝占用平台保留编码的配置。调用入口见 {@code ExternalApiTrialService.create}。
     *
     * @param value 待处理的原值
     */
    public static void requireAllowed(String value) {
        String error = error(value);
        if (error != null) throw new IllegalArgumentException(error);
    }
}
