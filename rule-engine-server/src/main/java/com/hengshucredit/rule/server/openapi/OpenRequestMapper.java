package com.hengshucredit.rule.server.openapi;

import com.alibaba.fastjson.JSON;

import java.math.BigDecimal;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.stereotype.Component;

/** 将对外请求按稳定变量 ID 映射为当前规则脚本输入。 */
@Component
public class OpenRequestMapper {

    /**
     * 按稳定引用查出目标脚本名，再读取来源、补默认值、校验必填并转换类型。
     *
     * @param contract 已发布契约
     * @param body 请求正文
     * @param headers 原始请求头
     * @param targetNamesByReference 稳定引用键到脚本名的映射
     * @return 可交给规则执行的输入映射
     * @throws OpenApiException 必填来源未取得有效值
     */
    public Map<String, Object> map(OpenApiContract contract, Object body, Map<String, String> headers,
                                   Map<String, String> targetNamesByReference) {
        if (contract == null) throw new IllegalArgumentException("开放接口配置不能为空");
        Map<String, String> targetNames = targetNamesByReference == null
                ? Collections.<String, String>emptyMap() : targetNamesByReference;
        Map<String, String> normalizedHeaders = normalizeHeaders(headers);
        Map<String, Object> result = new LinkedHashMap<>();
        List<OpenApiContract.RequestMapping> mappings = contract.getRequestMappings();
        for (OpenApiContract.RequestMapping mapping : mappings) {
            Long varId = mapping == null ? null : mapping.getTargetVarId();
            String refType = mapping == null ? null : mapping.getTargetRefType();
            String referenceKey = referenceKey(refType, varId);
            String targetName = referenceKey == null ? null : targetNames.get(referenceKey);
            if (targetName == null || targetName.trim().isEmpty()) {
                throw new IllegalArgumentException("请求映射引用的字段 ID 不存在或已停用: "
                        + refType + ":" + varId);
            }
            Object value = sourceValue(mapping, body, normalizedHeaders);
            if (missing(value) && mapping.getDefaultValue() != null) value = mapping.getDefaultValue();
            if (missing(value) && mapping.isRequired()) {
                throw new OpenApiException(OpenApiStatuses.requiredField(
                        "请求必填字段缺失: " + mapping.getSourcePath()));
            }
            result.put(targetName, convert(value, mapping.getTargetType(), mapping.getSourcePath()));
        }
        return result;
    }

    /**
     * 组合类型和字段主键，避免同号资源互相覆盖。
     *
     * @param refType 资源引用类型
     * @param varId 对应类型中的字段主键
     * @return 统一引用键，身份不完整时为 null
     */
    public static String referenceKey(String refType, Long varId) {
        if (refType == null || refType.trim().isEmpty() || varId == null) return null;
        return refType.trim().toUpperCase(Locale.ROOT) + ":" + varId;
    }

    /**
     * 按映射声明从正文或忽略大小写的请求头中读取原值。
     *
     * @param mapping 单项请求绑定
     * @param body 原始请求正文
     * @param normalizedHeaders 名称已转小写的请求头
     * @return 尚未应用默认值和类型转换的字段值
     */
    private Object sourceValue(OpenApiContract.RequestMapping mapping, Object body,
                               Map<String, String> normalizedHeaders) {
        String sourceType = text(mapping.getSourceType()).toUpperCase(Locale.ROOT);
        String sourcePath = text(mapping.getSourcePath());
        if ("BODY".equals(sourceType)) return RestrictedJsonPath.read(body, sourcePath);
        if ("HEADER".equals(sourceType)) return normalizedHeaders.get(sourcePath.toLowerCase(Locale.ROOT));
        throw new IllegalArgumentException("不支持的请求映射来源: " + mapping.getSourceType());
    }

    /**
     * 将请求头名称转为小写以支持忽略大小写的匹配。
     *
     * @param headers 请求提供的原始头字段
     * @return 标准化请求头映射，缺失时为空
     */
    private Map<String, String> normalizeHeaders(Map<String, String> headers) {
        Map<String, String> normalized = new LinkedHashMap<>();
        if (headers == null) return normalized;
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if (entry.getKey() != null) normalized.put(entry.getKey().toLowerCase(Locale.ROOT), entry.getValue());
        }
        return normalized;
    }

    /**
     * 按请求契约转换字段，整数要求精确转换，日期保留文本，容器可解析 JSON。
     *
     * @param value 来源值或其默认值
     * @param targetType 目标类型
     * @param sourcePath 错误提示中的来源路径
     * @return 符合目标类型的输入值，null 保留
     */
    private Object convert(Object value, String targetType, String sourcePath) {
        if (value == null) return null;
        String type = targetType == null ? "" : targetType.trim().toUpperCase(Locale.ROOT);
        if (type.isEmpty() || "OBJECT".equals(type)) return value;
        try {
            if ("STRING".equals(type) || "DATE".equals(type) || "DATETIME".equals(type)) {
                return value instanceof String ? value : String.valueOf(value);
            }
            if ("NUMBER".equals(type) || "DECIMAL".equals(type)) return decimal(value);
            if ("INTEGER".equals(type) || "INT".equals(type)) return decimal(value).intValueExact();
            if ("LONG".equals(type)) return decimal(value).longValueExact();
            if ("DOUBLE".equals(type)) return decimal(value).doubleValue();
            if ("BOOLEAN".equals(type) || "BOOL".equals(type)) return bool(value);
            if ("LIST".equals(type) || "ARRAY".equals(type)) {
                if (value instanceof List) return value;
                return JSON.parseArray(String.valueOf(value));
            }
            if ("MAP".equals(type)) {
                if (value instanceof Map) return value;
                return JSON.parseObject(String.valueOf(value));
            }
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("请求字段类型转换失败: " + sourcePath + " -> " + targetType, e);
        }
        throw new IllegalArgumentException("不支持的请求字段目标类型: " + targetType);
    }

    /**
     * 将请求字段按十进制原文解析，供后续整数或浮点转换。
     *
     * @param value 数字或数值文本
     * @return 十进制数值
     */
    private BigDecimal decimal(Object value) {
        if (value instanceof BigDecimal) return (BigDecimal) value;
        return new BigDecimal(String.valueOf(value));
    }

    /**
     * 解析布尔输入，接受真假文本和数字零、一，其他值报错。
     *
     * @param value 请求字段原值
     * @return 转换后的布尔值
     */
    private Boolean bool(Object value) {
        if (value instanceof Boolean) return (Boolean) value;
        String text = String.valueOf(value).trim();
        if ("true".equalsIgnoreCase(text) || "1".equals(text)) return Boolean.TRUE;
        if ("false".equalsIgnoreCase(text) || "0".equals(text)) return Boolean.FALSE;
        throw new IllegalArgumentException("布尔值必须为 true/false/1/0");
    }

    /**
     * 判断是否需要取默认值或执行必填检查。
     *
     * @param value 请求字段值
     * @return 值为 null 或空白字符串时为 true
     */
    private boolean missing(Object value) {
        return value == null || (value instanceof String && ((String) value).trim().isEmpty());
    }

    /**
     * 校验请求来源类型和位置不能为空。
     *
     * @param value 来源类型或路径
     * @return 去除首尾空白的来源配置
     */
    private String text(String value) {
        if (value == null || value.trim().isEmpty()) throw new IllegalArgumentException("请求映射来源不能为空");
        return value.trim();
    }
}
