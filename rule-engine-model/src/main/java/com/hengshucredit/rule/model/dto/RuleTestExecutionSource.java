package com.hengshucredit.rule.model.dto;

import lombok.Data;
import java.util.Map;
import java.util.Set;

/** 控制台测试所选的执行来源。先解析请求，再用 {@link #validate} 核对画布内容和来源。VERSION 指向不可变快照。 */
@Data
public class RuleTestExecutionSource {
    /** 选择工作区、画布预览、修订、快照、最新发布或指定业务版本。 */
    private String sourceType;
    /** REVISION 传修订主键，VERSION 传发布快照主键，BUSINESS_VERSION 传业务版本绑定主键。 */
    private String sourceId;
    /** 测试可变草稿时携带的锁版本，使用规范非负整数字符串。 */
    private String lockVersion;
    /** 画布预览基于 WORKSPACE、REVISION 或 VERSION 中的一种来源。 */
    private String baseSourceType;
    /** 本次画布预览的编辑来源主键，与 baseSourceType 配对。 */
    private String baseSourceId;

    /**
     * 执行前检查来源组合和标识格式。仅画布预览接收临时模型，并且要同时提供编辑来源及其主键。
     *
     * @param modelJson 调用方临时提供的画布模型 JSON，其他来源应省略或留空
     * @throws IllegalArgumentException 来源不受支持、标识或锁版本无效，或模型内容与来源不匹配
     */
    public void validate(String modelJson) {
        if (!Set.of("WORKSPACE", "PREVIEW", "REVISION", "VERSION", "LATEST", "BUSINESS_VERSION").contains(sourceType == null ? "" : sourceType))
            throw new IllegalArgumentException("请选择有效的测试来源");
        if ("REVISION".equals(sourceType) || "VERSION".equals(sourceType) || "BUSINESS_VERSION".equals(sourceType)) {
            requireId(sourceId);
        }
        if (lockVersion != null) {
            if (!lockVersion.matches("0|[1-9][0-9]*")) throw new IllegalArgumentException("草稿锁版本必须是规范的非负整数");
            try { Integer.parseInt(lockVersion); }
            catch (NumberFormatException invalid) { throw new IllegalArgumentException("草稿锁版本超出有效范围"); }
        }
        if ("PREVIEW".equals(sourceType) && (modelJson == null || modelJson.isBlank()))
            throw new IllegalArgumentException("画布预览必须提供本次模型内容");
        if ("PREVIEW".equals(sourceType)) {
            if (!Set.of("REVISION", "VERSION", "WORKSPACE").contains(baseSourceType == null ? "" : baseSourceType))
                throw new IllegalArgumentException("画布预览必须提供可验证的编辑来源");
            requireId(baseSourceId);
        }
        if (!"PREVIEW".equals(sourceType) && modelJson != null && !modelJson.isBlank())
            throw new IllegalArgumentException("指定版本测试不能混入当前画布内容");
    }

    /**
     * 按正整数主键约定检查修订、快照或绑定标识，不接受前导零。
     *
     * @param value 待解析的十进制主键文本
     * @throws IllegalArgumentException 值为空、格式不规范或超出 long 正数范围
     */
    private void requireId(String value) {
        if (value == null || !value.matches("[1-9][0-9]*"))
            throw new IllegalArgumentException("指定版本测试必须提供有效的修订或快照 ID");
        try { Long.parseLong(value); }
        catch (NumberFormatException invalid) { throw new IllegalArgumentException("测试修订或快照 ID 超出有效范围"); }
    }

    /**
     * 从请求中的来源对象提取字段，标识和锁版本统一保留为字符串。执行前仍需调用 {@link #validate}。
     *
     * @param value 请求中的来源映射对象或 null
     * @return 解析出的来源，调用方未指定时返回 null
     * @throws IllegalArgumentException 传入值不是映射，或标识、锁版本无法转换
     */
    public static RuleTestExecutionSource from(Object value) {
        if (value == null) return null;
        if (!(value instanceof Map<?, ?> map)) throw new IllegalArgumentException("测试来源格式无效");
        RuleTestExecutionSource result = new RuleTestExecutionSource();
        result.setSourceType(map.get("sourceType") instanceof String text ? text : null);
        try {
            if (map.get("sourceId") != null) result.setSourceId(map.get("sourceId").toString());
            if (map.get("lockVersion") != null) result.setLockVersion(map.get("lockVersion").toString());
            result.setBaseSourceType(map.get("baseSourceType") instanceof String text ? text : null);
            if (map.get("baseSourceId") != null) result.setBaseSourceId(map.get("baseSourceId").toString());
        } catch (NumberFormatException invalid) { throw new IllegalArgumentException("测试修订标识或锁版本格式无效"); }
        return result;
    }
}
