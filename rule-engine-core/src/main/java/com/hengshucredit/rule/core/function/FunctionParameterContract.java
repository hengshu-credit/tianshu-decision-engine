package com.hengshucredit.rule.core.function;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** 函数参数的共同协议：业务类型不等同于精确 JVM 方法签名。 */
public final class FunctionParameterContract {
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

    /**
     * 限制实例化，脚本与原生函数共用参数协议。
     */
    private FunctionParameterContract() { }

    /**
     * 函数参数的有序声明，分离变量选择器所用的业务类型与 JVM 精确方法签名。
     *
     * @param name 脚本内使用的参数标识符
     * @param type 业务类型
     * @param javaType 可选的精确 Java 参数类型，指定时同一签名的所有参数都须提供
     */
    public record Parameter(String name, String type, String javaType) { }

    /**
     * 按声明顺序校验参数名及类型。显式 Java 签名必须逐项提供，不可与旧版推断混用。
     *
     * @param json 参数声明 JSON 数组，空引用或空白表示历史零参数配置
     * @return 只读的有序参数列表
     * @throws IllegalArgumentException 结构错误、名称重复或签名不完整
     */
    public static List<Parameter> parse(String json) {
        // 历史数据库空值是零参；JSON文本null或损坏的数组绝不能变成零参。
        if (json == null || json.isBlank()) return List.of();
        if (!JSON.isValidArray(json)) throw new IllegalArgumentException("函数参数配置必须是有效的 JSON 数组");
        JSONArray array = JSON.parseArray(json);
        List<Parameter> parameters = new ArrayList<>();
        Set<String> names = new HashSet<>();
        Boolean explicitSignature = null;
        for (int i = 0; i < array.size(); i++) {
            if (!(array.get(i) instanceof JSONObject item))
                throw new IllegalArgumentException("第 " + (i + 1) + " 个函数参数必须是对象");
            if (!(item.get("name") instanceof String name) || !IDENTIFIER.matcher(name.trim()).matches())
                throw new IllegalArgumentException("第 " + (i + 1) + " 个函数参数名不是合法标识符");
            name = name.trim();
            if (!names.add(name)) throw new IllegalArgumentException("函数参数名重复: " + name);
            Object typeValue = item.get("type");
            if (typeValue != null && !(typeValue instanceof String))
                throw new IllegalArgumentException("函数参数 " + name + " 的业务类型必须是文本");
            boolean explicit = item.containsKey("javaType");
            String javaType = null;
            if (explicit) {
                if (!(item.get("javaType") instanceof String value) || value.isBlank() || !value.equals(value.trim()))
                    throw new IllegalArgumentException("函数参数 " + name + " 缺少有效的方法参数类型");
                javaType = (String) item.get("javaType");
            }
            if (explicitSignature != null && explicitSignature != explicit)
                throw new IllegalArgumentException("方法签名必须完整指定每个参数的 javaType，不能与旧类型推断混用");
            explicitSignature = explicit;
            parameters.add(new Parameter(name, (String) typeValue, javaType));
        }
        return List.copyOf(parameters);
    }

    /**
     * 为脚本形参绑定提取通过校验的有序名称。
     *
     * @param json 参数声明 JSON
     * @return 与实参位置一一对应的名称列表
     */
    public static List<String> names(String json) {
        return parse(json).stream().map(Parameter::name).toList();
    }

    /**
     * 将参数声明解析为反射查找所需的准确类型，缺少显式签名时沿用旧版映射。
     *
     * @param json 参数声明 JSON
     * @param loader 解析引用类型的类加载器
     * @return 与方法参数顺序对应的类型数组
     */
    public static Class<?>[] resolveTypes(String json, ClassLoader loader) {
        List<Parameter> parameters = parse(json);
        Class<?>[] result = new Class<?>[parameters.size()];
        for (int i = 0; i < result.length; i++) {
            Parameter parameter = parameters.get(i);
            String name = parameter.javaType() == null ? legacyJavaType(parameter.type()) : parameter.javaType();
            result[i] = resolveType(name, loader);
        }
        return result;
    }

    /**
     * 按方法名和完整参数类型定位公开重载。
     *
     * @param implementation 实现类或 Bean 实际类型
     * @param method 配置的方法名，空白时使用函数编码
     * @param functionCode 缺省方法名使用的函数编码
     * @param json 参数声明 JSON
     * @return 精确匹配的公开方法
     * @throws IllegalArgumentException 名称或签名无效，或目标方法不存在
     */
    public static Method resolveMethod(Class<?> implementation, String method, String functionCode, String json) {
        String name = method == null || method.isBlank() ? functionCode : method.trim();
        if (name == null || name.isBlank()) throw new IllegalArgumentException("请填写实际方法名");
        Class<?>[] parameters = resolveTypes(json, implementation.getClassLoader());
        try { return implementation.getMethod(name, parameters); }
        catch (NoSuchMethodException e) {
            throw new IllegalArgumentException("实现中不存在公开方法 " + name + "(" +
                    java.util.Arrays.stream(parameters).map(Class::getName).collect(java.util.stream.Collectors.joining(", ")) + ")", e);
        }
    }

    /**
     * 旧制品的实际映射必须保持，不能把 DOUBLE/Object 静默改绑到 double。
     *
     * @param type 旧版业务类型
     * @return NUMBER 对应 double，STRING 对应 String，BOOLEAN 对应 boolean，其余对应 Object
     */
    public static String legacyJavaType(String type) {
        if (type == null) return Object.class.getName();
        return switch (type.toUpperCase(Locale.ROOT)) {
            case "NUMBER" -> "double";
            case "STRING" -> String.class.getName();
            case "BOOLEAN" -> "boolean";
            default -> Object.class.getName();
        };
    }

    /**
     * 识别 Java 基本类型，其他类型用指定加载器查找且不触发类初始化。
     *
     * @param name 基本类型名或类全名
     * @param loader 实现类的类加载器
     * @return 实际参数类型
     * @throws IllegalArgumentException 指定类型不存在
     */
    private static Class<?> resolveType(String name, ClassLoader loader) {
        return switch (name) {
            case "boolean" -> boolean.class;
            case "byte" -> byte.class;
            case "short" -> short.class;
            case "char" -> char.class;
            case "int" -> int.class;
            case "long" -> long.class;
            case "float" -> float.class;
            case "double" -> double.class;
            default -> {
                try { yield Class.forName(name, false, loader); }
                catch (ClassNotFoundException e) { throw new IllegalArgumentException("方法参数类型不存在: " + name, e); }
            }
        };
    }
}
