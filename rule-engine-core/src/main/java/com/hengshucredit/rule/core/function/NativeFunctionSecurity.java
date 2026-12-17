package com.hengshucredit.rule.core.function;

import java.lang.reflect.Method;

/** 原生方法绕过 QLExpress 成员白名单，必须在绑定前单独授权。 */
public final class NativeFunctionSecurity {
    /**
     * 限制实例化，原生函数加载和绑定共用脚本调用授权检查。
     */
    private NativeFunctionSecurity() { }

    /**
     * 核对方法是否显式标注 ScriptCallable，或精确匹配已登记的内置函数。
     *
     * @param method 实际候选方法
     * @param functionCode 用于查找内置登记的函数编码
     * @return 满足任一授权条件时为 true
     */
    public static boolean isAllowed(Method method, String functionCode) {
        return method.isAnnotationPresent(ScriptCallable.class)
                || AggregateBuiltinFunctionRegistry.isManagementMethod(functionCode, method);
    }

    /**
     * 在创建原生实现实例或绑定方法前强制检查脚本调用权限。
     *
     * @param method 已按签名定位的方法
     * @param functionCode 管理端函数编码
     * @throws IllegalArgumentException 方法未获脚本调用授权
     */
    public static void requireAllowed(Method method, String functionCode) {
        if (!isAllowed(method, functionCode)) throw new IllegalArgumentException(
                "原生函数方法未授权脚本调用，请由部署代码使用 @ScriptCallable 显式声明");
    }
}
