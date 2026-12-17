package com.hengshucredit.rule.core.engine;

import com.alibaba.qlexpress4.security.QLSecurityStrategy;
import com.alibaba.qlexpress4.security.StrategyWhiteList;

import java.lang.reflect.Member;
import java.math.BigDecimal;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashSet;
import java.util.Set;

/**
 * 以公开方法和构造器的完整签名建立默认成员白名单，限定脚本可访问的 Java 能力。
 */
public final class QLExpressScriptSecurity {

    /**
     * 限制实例化，脚本标准成员白名单由静态入口创建。
     */
    private QLExpressScriptSecurity() {
    }

    /**
     * 组装默认引擎允许访问的文本、数值及日期成员。
     *
     * @return 按具体方法和构造器限定的安全策略
     */
    public static QLSecurityStrategy standardFunctionWhitelist() {
        return standardFunctionWhitelist(true);
    }

    /** 回溯环境禁用直接构造系统当前时间，规则可通过带订单时钟的内置函数读取时间。 */
    public static QLSecurityStrategy standardFunctionWhitelist(boolean allowSystemClock) {
        Set<Member> members = new HashSet<>();
        addStringMembers(members);
        addNumberMembers(members);
        addDateMembers(members);
        if (allowSystemClock) addConstructor(members, Date.class);
        return new StrategyWhiteList(members);
    }

    /**
     * 登记字符串裁剪、长度、截取和匹配使用的精确方法。
     *
     * @param members 正在构造的允许成员集合
     */
    private static void addStringMembers(Set<Member> members) {
        addMethod(members, String.class, "trim");
        addMethod(members, String.class, "length");
        addMethod(members, String.class, "substring", int.class);
        addMethod(members, String.class, "substring", int.class, int.class);
        addMethod(members, String.class, "matches", String.class);
        addMethod(members, String.class, "equals", Object.class);
    }

    /**
     * 登记数字转整数及整数文本解析所需的具体方法。
     *
     * @param members 正在构造的允许成员集合
     */
    private static void addNumberMembers(Set<Member> members) {
        addMethod(members, Number.class, "intValue");
        addMethod(members, Integer.class, "intValue");
        addMethod(members, Long.class, "intValue");
        addMethod(members, Double.class, "intValue");
        addMethod(members, Float.class, "intValue");
        addMethod(members, BigDecimal.class, "intValue");
        addMethod(members, Integer.class, "parseInt", String.class);
    }

    /**
     * 登记日期构造、年月日读取及格式解析允许使用的成员。
     *
     * @param members 正在构造的允许成员集合
     */
    private static void addDateMembers(Set<Member> members) {
        addConstructor(members, Date.class, int.class, int.class, int.class);
        addMethod(members, Date.class, "getYear");
        addMethod(members, Date.class, "getMonth");
        addMethod(members, Date.class, "getDate");
        addConstructor(members, SimpleDateFormat.class, String.class);
        addMethod(members, SimpleDateFormat.class, "setLenient", boolean.class);
        addMethod(members, SimpleDateFormat.class, "parse", String.class);
    }

    /**
     * 按精确签名登记单个公开方法，避免同名重载一并放行。
     *
     * @param members 允许成员集合
     * @param type 查找方法的类型
     * @param name 方法名
     * @param parameterTypes 按声明顺序排列的参数类型
     * @throws IllegalStateException 运行环境缺少指定方法
     */
    private static void addMethod(Set<Member> members, Class<?> type, String name, Class<?>... parameterTypes) {
        try {
            members.add(type.getMethod(name, parameterTypes));
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException("Missing QLExpress whitelist method: " + type.getName() + "#" + name, e);
        }
    }

    /**
     * 按精确参数类型登记公开构造器。
     *
     * @param members 允许成员集合
     * @param type 构造目标类型
     * @param parameterTypes 按声明顺序排列的参数类型
     * @throws IllegalStateException 运行环境缺少指定构造器
     */
    private static void addConstructor(Set<Member> members, Class<?> type, Class<?>... parameterTypes) {
        try {
            members.add(type.getConstructor(parameterTypes));
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException("Missing QLExpress whitelist constructor: " + type.getName(), e);
        }
    }
}
