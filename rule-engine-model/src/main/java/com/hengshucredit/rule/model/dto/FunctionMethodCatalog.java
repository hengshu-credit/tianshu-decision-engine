package com.hengshucredit.rule.model.dto;

import java.util.List;

/**
 * 原生函数的方法发现与签名核对结果。只返回类型与签名，不执行实现或读取 Bean 状态。
 *
 * @param status 方法目录的可用状态
 * @param message 本次解析或校验的说明
 * @param resolvedClassName 解析出的实现类全限定名
 * @param signature 根据当前参数选中的 Java 方法签名
 * @param legacySignature 是否按旧配置推断签名
 * @param valid 当前选中的方法能否按函数配置绑定
 * @param methods 实现类中供用户选择的候选方法
 */
public record FunctionMethodCatalog(String status, String message, String resolvedClassName,
                                    String signature, boolean legacySignature, boolean valid,
                                    List<MethodOption> methods) {
    /**
     * 一个候选 Java 方法。保存时使用精确签名，展示时可使用带参数名的说明。
     *
     * @param signature 可区分重载的完整签名
     * @param name 方法原名
     * @param displaySignature 界面展示的可读签名
     * @param parameters 按声明顺序排列的参数
     * @param returnJavaType Java 返回类型
     * @param staticMethod 是否为静态方法
     * @param available 是否允许按当前方式绑定
     * @param unavailableReason 禁止绑定的原因，可用时可为空
     */
    public record MethodOption(String signature, String name, String displaySignature,
                               List<ParameterOption> parameters, String returnJavaType,
                               boolean staticMethod, boolean available, String unavailableReason) { }
    /**
     * 候选方法的一个形参，供配置界面建议引擎参数类型。
     *
     * @param name 参数名称
     * @param javaType 方法声明的 Java 类型
     * @param suggestedType 推荐的引擎字段类型
     */
    public record ParameterOption(String name, String javaType, String suggestedType) { }
}
