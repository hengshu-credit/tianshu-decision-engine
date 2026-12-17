package com.hengshucredit.rule.core.engine;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 固定版本读取按资源身份与不可变版本身份分离，业务编码不参与关联。
 *
 * @param refType 具体资源或字段类别
 * @param refId 所属类别内的资源或字段主键
 * @param versionId 不可变快照或显式绑定的版本主键
 * @param relativePath 资源内部的可选相对路径
 * @param arguments 调用固定版本函数时的实参列表
 * @param statusDimension 需要核对的来源状态维度
 * @param expectedStatus 该维度预期的状态文本
 * @param versionSource 区分业务版本、函数历史及兼容快照的来源标识
 */
public record ResourceVersionCall(String refType, Long refId, Long versionId,
                                  String relativePath, List<Object> arguments, String statusDimension, String expectedStatus, String versionSource) {
    private static final Set<String> TYPES = Set.of("VARIABLE", "CONSTANT", "DATA_OBJECT", "DATA_OBJECT_ROOT", "MODEL", "MODEL_OUTPUT", "EXTERNAL_API", "FUNCTION");

    /**
     * 构造固定版本字段读取或函数调用。
     *
     * @param refType 资源类型
     * @param refId 资源主键
     * @param versionId 固定版本主键
     * @param relativePath 相对字段路径
     * @param arguments 函数实参，字段读取可为空
     */
    public ResourceVersionCall(String refType, Long refId, Long versionId, String relativePath, List<Object> arguments) {
        this(refType, refId, versionId, relativePath, arguments, null, null, null);
    }
    /**
     * 为指定资源版本附加来源状态判断。
     *
     * @param refType 资源类型
     * @param refId 资源主键
     * @param versionId 固定版本主键
     * @param relativePath 相对字段路径
     * @param arguments 函数实参
     * @param statusDimension 待查询的状态维度
     * @param expectedStatus 预期状态值
     */
    public ResourceVersionCall(String refType, Long refId, Long versionId, String relativePath, List<Object> arguments, String statusDimension, String expectedStatus) {
        this(refType, refId, versionId, relativePath, arguments, statusDimension, expectedStatus, null);
    }

    /**
     * 校验资源类型、主键与版本来源，将空路径和实参归一化，并复制参数列表。
     *
     * @param refType 受支持的资源类型
     * @param refId 正数资源主键
     * @param versionId 正数版本主键
     * @param relativePath 相对字段路径，null 按空串处理
     * @param arguments 函数实参，null 按空列表处理
     * @param statusDimension 可选的来源状态维度
     * @param expectedStatus 该维度的预期值
     * @param versionSource 业务版本或函数历史来源，旧调用可省略
     * @throws IllegalArgumentException 类型、主键或来源组合无效
     */
    public ResourceVersionCall {
        refType = refType == null ? "" : refType.toUpperCase(Locale.ROOT);
        if (!TYPES.contains(refType)) throw new IllegalArgumentException("不支持固定版本的引用类型：" + refType);
        if (versionSource != null && !versionSource.isBlank() && !"BUSINESS_VERSION".equals(versionSource) && !("FUNCTION".equals(refType) && "FUNCTION_HISTORY".equals(versionSource)))
            throw new IllegalArgumentException("资源版本来源不匹配");
        if (versionSource != null && versionSource.isBlank()) versionSource = null;
        if (refId == null || refId <= 0 || versionId == null || versionId <= 0)
            throw new IllegalArgumentException("固定版本引用必须包含有效的资源 ID 和版本 ID");
        relativePath = relativePath == null ? "" : relativePath;
        arguments = arguments == null ? List.of() : Collections.unmodifiableList(new ArrayList<>(arguments));
    }

    /**
     * 编译固定版本调用时区分不同版本来源。
     *
     * @return 来源与版本 ID 的组合，来源缺省时仅含 ID
     */
    public String versionToken() { return versionSource == null ? String.valueOf(versionId) : versionSource + ":" + versionId; }
    /**
     * 为请求中的固定版本资源生成稳定绑定键。
     *
     * @return 资源类型、资源 ID 和版本标识组成的键
     */
    public String bindingKey() { return refType + ":" + refId + "@" + versionToken(); }
}
