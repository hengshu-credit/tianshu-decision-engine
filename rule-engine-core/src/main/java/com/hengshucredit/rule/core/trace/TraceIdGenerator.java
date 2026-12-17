package com.hengshucredit.rule.core.trace;

import java.math.BigInteger;
import java.security.SecureRandom;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 为规则及外部模块调用生成统一追踪号，编码模型类别、项目范围、时间和随机后缀。
 */
public final class TraceIdGenerator {

    public static final int TRACE_ID_LENGTH = 36;
    public static final String GLOBAL_SCOPE_CODE = "0000";
    private static final long MAX_PROJECT_ID = 1679615L;
    private static final ZoneId TRACE_ZONE = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter TIME_FORMATTER = DateTimeFormatter.ofPattern("yyyyMMddHHmmssSSS");
    private static final Pattern TYPE_PATTERN = Pattern.compile("[A-Z]{2}");
    private static final Pattern SCOPE_CODE_PATTERN = Pattern.compile("[0-9A-Z]{4}");
    private static final Pattern TRACE_ID_PATTERN = Pattern.compile("[A-Z]{2}[GP][0-9A-Z]{4}\\d{17}[0-9A-Z]{12}");
    private static final SecureRandom RANDOM = new SecureRandom();

    /**
     * 限制实例化，规则和各调用模块共用追踪号格式。
     */
    private TraceIdGenerator() {
    }

    /**
     * 拼接类型、作用域、上海时区的毫秒时间与随机后缀，生成一次调用的追踪号。
     *
     * @param typeCode 两位规则或模块类型码
     * @param scopeType 全局 G 或项目 P
     * @param scopeCode 四位作用域编码，全局使用 0000
     * @return 长度为 36 的追踪号
     */
    public static String generate(String typeCode, String scopeType, String scopeCode) {
        String normalizedType = normalizeType(typeCode);
        String normalizedScope = normalizeScope(scopeType);
        String normalizedCode = normalizeScopeCode(scopeCode);
        String time = TIME_FORMATTER.format(ZonedDateTime.now(TRACE_ZONE));
        String suffix = randomBase36Suffix();
        return normalizedType + normalizedScope + normalizedCode + time + suffix;
    }

    /**
     * 仅校验追踪号的分段长度和字符格式。
     *
     * @param traceId 候选追踪号
     * @return 符合追踪号格式时为 true
     */
    public static boolean isValid(String traceId) {
        return traceId != null && TRACE_ID_PATTERN.matcher(traceId).matches();
    }

    /**
     * 将设计器模型类型及其兼容名称映射为追踪号前缀。
     *
     * @param modelType 规则模型类型
     * @return 两位英文类型码
     * @throws IllegalArgumentException 类型缺失或不支持
     */
    public static String ruleTypeCode(String modelType) {
        if (modelType == null) {
            throw new IllegalArgumentException("规则类型不能为空");
        }
        switch (modelType.trim().toUpperCase(Locale.ROOT)) {
            case "TABLE":
                return "TB";
            case "TREE":
                return "TR";
            case "FLOW":
                return "DF";
            case "RULE_SET":
                return "RS";
            case "CROSS":
            case "CROSS_TABLE":
                return "CT";
            case "SCORE":
            case "SCORE_CARD":
                return "SC";
            case "CROSS_ADV":
            case "CROSS_TABLE_ADV":
                return "AC";
            case "SCORE_ADV":
            case "SCORE_CARD_ADV":
                return "AS";
            case "SCRIPT":
                return "QL";
            default:
                throw new IllegalArgumentException("未知规则类型: " + modelType);
        }
    }

    /**
     * 将外数、数据库、SFTP、名单、模型或实验调用映射为追踪号前缀。
     *
     * @param moduleType 调用模块类型
     * @return 两位英文类型码
     * @throws IllegalArgumentException 模块类型缺失或不支持
     */
    public static String moduleTypeCode(String moduleType) {
        if (moduleType == null) {
            throw new IllegalArgumentException("模块类型不能为空");
        }
        switch (moduleType.trim().toUpperCase(Locale.ROOT)) {
            case "DATASOURCE":
            case "API":
                return "AP";
            case "DATABASE":
            case "DB":
                return "DB";
            case "SFTP":
                return "SF";
            case "LIST":
                return "LS";
            case "MODEL":
                return "MD";
            case "EXPERIMENT":
                return "EX";
            default:
                throw new IllegalArgumentException("未知模块类型: " + moduleType);
        }
    }

    /**
     * 将实际项目主键编码为固定宽度的追踪作用域。
     *
     * @param projectId 可用四位 Base36 表示的正数项目 ID
     * @return 左侧补零的四位大写 Base36 编码
     */
    public static String projectScopeCode(Long projectId) {
        if (projectId == null || projectId <= 0 || projectId > MAX_PROJECT_ID) {
            throw new IllegalArgumentException("项目ID超出四位Base36作用域容量: " + projectId);
        }
        return leftPadBase36(Long.toString(projectId, 36).toUpperCase(Locale.ROOT), 4);
    }

    /**
     * 校验并统一追踪号中的业务类型段。
     *
     * @param typeCode 原始类型码
     * @return 两位大写英文字母
     */
    private static String normalizeType(String typeCode) {
        String value = typeCode == null ? null : typeCode.trim().toUpperCase(Locale.ROOT);
        if (value == null || !TYPE_PATTERN.matcher(value).matches()) {
            throw new IllegalArgumentException("Trace类型必须是两位大写英文: " + typeCode);
        }
        return value;
    }

    /**
     * 校验追踪号的作用域类别。
     *
     * @param scopeType 原始作用域标识
     * @return 全局 G 或项目 P
     */
    private static String normalizeScope(String scopeType) {
        String value = scopeType == null ? null : scopeType.trim().toUpperCase(Locale.ROOT);
        if (!"G".equals(value) && !"P".equals(value)) {
            throw new IllegalArgumentException("Trace作用域必须是G或P: " + scopeType);
        }
        return value;
    }

    /**
     * 校验追踪号的作用域编码段。
     *
     * @param scopeCode 待使用的四位编码
     * @return 只含数字或大写字母的四位文本
     */
    private static String normalizeScopeCode(String scopeCode) {
        String value = scopeCode == null ? null : scopeCode.trim().toUpperCase(Locale.ROOT);
        if (value == null || !SCOPE_CODE_PATTERN.matcher(value).matches()) {
            throw new IllegalArgumentException("Trace作用域编码必须是四位数字或大写英文: " + scopeCode);
        }
        return value;
    }

    /**
     * 为同一毫秒内的不同调用生成随机区分部分。
     *
     * @return 62 位随机数对应的十二位大写 Base36 文本
     */
    private static String randomBase36Suffix() {
        String value = new BigInteger(62, RANDOM).toString(36).toUpperCase(Locale.ROOT);
        return leftPadBase36(value, 12);
    }

    /**
     * 对作用域和随机后缀统一左侧补零，超长时拒绝截断。
     *
     * @param value 已编码的 Base36 文本
     * @param length 目标宽度
     * @return 补足到目标长度的文本
     */
    private static String leftPadBase36(String value, int length) {
        if (value.length() > length) {
            throw new IllegalArgumentException("Base36值超过固定位数: " + value);
        }
        StringBuilder result = new StringBuilder(length);
        for (int i = value.length(); i < length; i++) {
            result.append('0');
        }
        return result.append(value).toString();
    }
}
