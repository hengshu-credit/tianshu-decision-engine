package com.hengshucredit.rule.model;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * 平台结果码的对外展示配置。多个标准码可共用一个对外码，判断执行状态始终使用 {@link PlatformCode}。
 *
 * @param version 随响应头和客户端同步下发的配置版本
 * @param enabled 是否启用对外覆盖
 * @param mappings 以六位标准码为键的展示配置
 */
public record ExternalCodeMapping(long version, boolean enabled, Map<String, Entry> mappings) {
    /** 传递映射前标准码的响应头，客户端据此恢复平台语义。 */
    public static final String STANDARD_CODE_HEADER = "X-Rule-Standard-Code";
    /** 标识本次响应使用的映射版本的响应头。 */
    public static final String VERSION_HEADER = "X-Rule-Code-Mapping-Version";
    /** 未配置映射时使用的零版本，沿用平台标准码和提示。 */
    public static final ExternalCodeMapping DEFAULT = new ExternalCodeMapping(0, false, Map.of());

    /**
     * 校验标准码并复制为只读映射，避免配置更新影响已生成的响应。
     *
     * @param version 非负配置版本号
     * @param enabled 是否对调用方应用映射
     * @param mappings 标准码与非空展示项的对应关系，传 null 视为空表
     * @throws IllegalArgumentException 版本为负数或标准码未登记
     * @throws NullPointerException 某个映射项为空
     */
    public ExternalCodeMapping {
        if (version < 0) throw new IllegalArgumentException("映射版本不能为负数");
        Map<String, Entry> values = new LinkedHashMap<>();
        if (mappings != null) mappings.forEach((key, entry) -> {
            if (PlatformCode.find(key) == null) throw new IllegalArgumentException("不支持的系统结果码: " + key);
            Objects.requireNonNull(entry, "映射配置不能为空");
            values.put(key, entry);
        });
        mappings = Map.copyOf(values);
    }

    /**
     * 按当前配置生成响应体中的结果码。
     *
     * @param status 执行或异常产生的内部状态
     * @return 已启用且非空的覆盖值，其他情况返回平台标准码
     */
    public String code(PlatformCode status) {
        Entry entry = enabled ? mappings.get(status.code()) : null;
        return entry == null || entry.code().isEmpty() ? status.code() : entry.code();
    }

    /**
     * 独立解析对外提示，允许只覆盖描述或只覆盖结果码。
     *
     * @param status 用于查找映射的内部状态
     * @return 已启用且非空的对外描述，未配置时使用平台固定提示
     */
    public String message(PlatformCode status) {
        Entry entry = enabled ? mappings.get(status.code()) : null;
        return entry == null || entry.message().isEmpty() ? status.message() : entry.message();
    }

    /**
     * 单个标准码的展示项。码和描述可分别留空，表示沿用该项的默认值。
     *
     * @param code 对外展示码
     * @param message 该码对应的对外提示
     */
    public record Entry(String code, String message) {
        /**
         * 将 null 转为空串并验证非空覆盖值，保留合法文本的原始格式。
         *
         * @param code 字母或数字开头，最长 64 个字符
         * @param message 最长 120 个字符，非空时须含可见内容
         * @throws IllegalArgumentException 对外码格式错误或提示长度、空白内容不符合约束
         */
        public Entry {
            code = code == null ? "" : code;
            message = message == null ? "" : message;
            if (!code.isEmpty() && !code.matches("[A-Za-z0-9][A-Za-z0-9_.:-]{0,63}")) {
                throw new IllegalArgumentException("对外 code 仅支持 1–64 位字母、数字、下划线、点、冒号和短横线");
            }
            if (message.length() > 120 || !message.isEmpty() && message.isBlank()) {
                throw new IllegalArgumentException("对外描述不能仅为空白且不能超过 120 字符");
            }
        }
    }

    /**
     * 从配置对象还原映射快照。只接受明确的配置结构，不通过对外码反查标准码。
     *
     * @param version 配置来源提供的版本号
     * @param config 含布尔开关 enabled 和按标准码索引的 mappings，单项仅可含 code、message
     * @return 已校验的映射，配置为空时返回 {@link #DEFAULT}
     * @throws IllegalArgumentException 配置结构、字段类型、版本或展示内容不合法
     */
    public static ExternalCodeMapping from(long version, Map<String, Object> config) {
        if (config == null) return DEFAULT;
        if (!(config.get("enabled") instanceof Boolean enabled)) throw new IllegalArgumentException("结果码映射启用状态无效");
        if (!(config.get("mappings") instanceof Map<?, ?> entries)) throw new IllegalArgumentException("结果码映射表无效");
        Map<String, Entry> values = new LinkedHashMap<>();
        entries.forEach((key, raw) -> {
            if (!(key instanceof String code) || !(raw instanceof Map<?, ?> value)
                    || value.keySet().stream().anyMatch(field -> !"code".equals(field) && !"message".equals(field))) {
                throw new IllegalArgumentException("结果码映射项无效");
            }
            values.put(code, new Entry(text(value.get("code")), text(value.get("message"))));
        });
        return new ExternalCodeMapping(version, enabled, values);
    }

    /**
     * 读取可选的对外码或描述，避免将数值隐式转换为字符串。
     *
     * @param value 配置项的原始值
     * @return 传入文本，null 转为空串
     * @throws IllegalArgumentException 值既非字符串也非 null
     */
    private static String text(Object value) {
        if (value == null) return "";
        if (!(value instanceof String text)) throw new IllegalArgumentException("code 和描述必须是字符串");
        return text;
    }
}
