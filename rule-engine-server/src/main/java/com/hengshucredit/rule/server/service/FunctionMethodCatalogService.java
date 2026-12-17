package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.core.function.AggregateBuiltinFunctionRegistry;
import com.hengshucredit.rule.core.function.FunctionParameterContract;
import com.hengshucredit.rule.model.dto.FunctionMethodCatalog;
import com.hengshucredit.rule.model.entity.RuleFunction;
import jakarta.annotation.Resource;
import org.springframework.context.ApplicationContext;
import org.springframework.stereotype.Service;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

/** 提供可用的原生函数方法及其签名，供控制台按部署环境选择。 */
@Service
public class FunctionMethodCatalogService {
    @Resource private com.hengshucredit.rule.server.security.ConsoleProjectAccess consoleProjects;
    @Resource private ApplicationContext applicationContext;

    /**
     * 检查可供原生函数绑定的候选方法。
     *
     * @param function 函数
     * @return 函数方法目录
     */
    public FunctionMethodCatalog inspect(RuleFunction function) {
        if (function == null || !"JAVA".equals(function.getImplType()) && !"BEAN".equals(function.getImplType()))
            return unavailable("INVALID", "请选择 Java 类或 Spring Bean 实现", null);
        requireNativePermission(function);
        Class<?> implementation;
        boolean javaClass = "JAVA".equals(function.getImplType());
        String target = javaClass ? function.getImplClass() : function.getImplBeanName();
        if (target == null || target.isBlank()) return unavailable("INVALID", javaClass ? "请填写 Java 类名" : "请填写 Bean 名称", null);
        var platformMethod = com.hengshucredit.rule.core.function.AggregateBuiltinFunctionRegistry.managementMethod(function.getFuncCode());
        if (com.hengshucredit.rule.core.function.ManagedFunctionInvoker.NAME.equals(function.getFuncCode())
                || platformMethod != null && (!javaClass || !platformMethod.getDeclaringClass().getName().equals(target)))
            return unavailable("INVALID", "该函数编码由平台内置实现使用，请更换函数编码", target);
        try {
            // Class.forName(..., false, ...) 和 getType(..., false) 均不为探测创建实现实例。
            implementation = javaClass ? FunctionRegistrar.loadFunctionClass(target)
                    : applicationContext == null ? null : applicationContext.getType(target, false);
            if (implementation == null) return unavailable("UNAVAILABLE", "当前管理服务无法读取该 Bean 的类型，请在目标运行端部署并验证精确签名", target);
        } catch (ClassNotFoundException | org.springframework.beans.factory.NoSuchBeanDefinitionException error) {
            return unavailable("UNAVAILABLE", "当前管理服务未安装该实现，尚未验证目标运行端的方法签名", target);
        } catch (LinkageError error) {
            return unavailable("UNAVAILABLE", "当前管理服务无法加载该实现的依赖: " + error.getClass().getSimpleName(), target);
        }

        Map<String, FunctionMethodCatalog.MethodOption> choices = new TreeMap<>();
        try {
            for (Method method : implementation.getMethods()) {
                if (method.getDeclaringClass() == Object.class || method.isBridge() || method.isSynthetic()) continue;
                String unavailableReason = availability(implementation, method, javaClass, function.getFuncCode());
                List<FunctionMethodCatalog.ParameterOption> parameters = Arrays.stream(method.getParameters())
                        .map(parameter -> new FunctionMethodCatalog.ParameterOption(parameter.isNamePresent() ? parameter.getName() : null,
                                parameter.getType().getName(), suggestedType(parameter.getType())))
                        .toList();
                choices.put(signature(method), new FunctionMethodCatalog.MethodOption(signature(method), method.getName(),
                        displaySignature(method), parameters, method.getReturnType().getName(), Modifier.isStatic(method.getModifiers()),
                        unavailableReason == null, unavailableReason));
            }
        } catch (LinkageError error) {
            return unavailable("UNAVAILABLE", "该实现的方法依赖不完整: " + error.getClass().getSimpleName(), implementation.getName());
        }
        List<FunctionMethodCatalog.MethodOption> methods = List.copyOf(choices.values());
        boolean legacy = false;
        try {
            var parameters = FunctionParameterContract.parse(function.getParamsJson());
            legacy = !parameters.isEmpty() && parameters.get(0).javaType() == null;
            Method selected = FunctionParameterContract.resolveMethod(implementation, function.getImplMethod(), function.getFuncCode(), function.getParamsJson());
            var platform = com.hengshucredit.rule.core.function.AggregateBuiltinFunctionRegistry.managementMethod(function.getFuncCode());
            if (platform != null && (!javaClass || !AggregateBuiltinFunctionRegistry.isManagementMethod(function.getFuncCode(), selected)))
                return new FunctionMethodCatalog("AVAILABLE", "该函数编码属于平台内置函数，请保留其原方法或使用其他函数编码", implementation.getName(), signature(selected), legacy, false, methods);
            if (com.hengshucredit.rule.core.function.ManagedFunctionInvoker.NAME.equals(function.getFuncCode()))
                return new FunctionMethodCatalog("AVAILABLE", "该函数编码由引擎内部使用，请更换函数编码", implementation.getName(), signature(selected), legacy, false, methods);
            // 候选默认隐藏 Object 的通用方法，但已有显式绑定仍按真实公开方法核对。
            String unavailableReason = availability(implementation, selected, javaClass, function.getFuncCode());
            return new FunctionMethodCatalog("AVAILABLE", unavailableReason == null ? (legacy ? "已找到与当前参数匹配的方法。选择该方法并保存，即可记录每个参数的 Java 类型。" : "方法签名已在当前管理服务核对") : unavailableReason,
                    implementation.getName(), signature(selected), legacy, unavailableReason == null, methods);
        } catch (IllegalArgumentException error) {
            return new FunctionMethodCatalog("AVAILABLE", error.getMessage(), implementation.getName(), null, legacy, false, methods);
        }
    }

    /**
     * 为无法访问的候选方法记录原因。供 {@code inspect} 使用。
     *
     * @param status 状态值
     * @param message 返回或记录的提示信息
     * @param implementation 实现
     * @return 函数方法目录
     */
    private FunctionMethodCatalog unavailable(String status, String message, String implementation) {
        return new FunctionMethodCatalog(status, message, implementation, null, false, false, List.of());
    }

    /**
     * 校验调用方具有管理原生实现所需的全局权限。调用入口见 {@code inspect}。
     *
     * @param function 函数
     */
    public void requireNativePermission(RuleFunction function) {
        if (function == null || !("JAVA".equalsIgnoreCase(function.getImplType()) || "BEAN".equalsIgnoreCase(function.getImplType()))) return;
        var scope = consoleProjects == null ? null : consoleProjects.current();
        if (scope == null || isPlatformBinding(function)) return;
        if (!scope.can("function:native")) throw new com.hengshucredit.rule.server.security.ConsoleAccessDeniedException(
                "Java/Spring Bean 实现需要原生函数、账户管理和角色管理权限，且不能受项目范围或全局只读限制");
    }

    /**
     * 核对是否使用平台预置的方法绑定。调用入口见 {@code requireNativePermission}。
     *
     * @param function 函数
     * @return 是否使用平台预置的方法绑定
     */
    public static boolean isPlatformBinding(RuleFunction function) {
        Method platform = com.hengshucredit.rule.core.function.AggregateBuiltinFunctionRegistry.managementMethod(function.getFuncCode());
        if (platform == null || !"JAVA".equals(function.getImplType()) || !platform.getDeclaringClass().getName().equals(function.getImplClass())) return false;
        try { return AggregateBuiltinFunctionRegistry.isManagementMethod(function.getFuncCode(), FunctionParameterContract.resolveMethod(platform.getDeclaringClass(), function.getImplMethod(), function.getFuncCode(), function.getParamsJson())); }
        catch (IllegalArgumentException error) { return false; }
    }

    /**
     * 核对目标方法能否供脚本安全调用。供 {@code inspect} 使用。
     *
     * @param implementation 实现
     * @param method 调用方法
     * @param javaClass 是否使用Java类实现
     * @param functionCode 函数编码
     * @return 目标方法能否供脚本安全调用，无可用值时返回 null
     */
    private String availability(Class<?> implementation, Method method, boolean javaClass, String functionCode) {
        if (!com.hengshucredit.rule.core.function.NativeFunctionSecurity.isAllowed(method, functionCode))
            return "该方法未授权脚本调用，部署代码需使用 @ScriptCallable 显式声明";
        if (!Modifier.isPublic(implementation.getModifiers()) || !Modifier.isPublic(method.getDeclaringClass().getModifiers()))
            return "实现类和方法声明类必须公开";
        if (!javaClass || Modifier.isStatic(method.getModifiers())) return null;
        try {
            if (Modifier.isAbstract(implementation.getModifiers()) || !Modifier.isPublic(implementation.getDeclaredConstructor().getModifiers()))
                return "实例方法需要公开无参构造方法，或通过 Spring Bean 提供实例";
        } catch (NoSuchMethodException error) { return "实例方法需要公开无参构造方法，或通过 Spring Bean 提供实例"; }
        return null;
    }

    /**
     * 计算用于精确匹配的原生方法签名。供 {@code inspect} 使用。
     *
     * @param method 调用方法
     * @return 签名
     */
    private String signature(Method method) {
        return method.getName() + "(" + Arrays.stream(method.getParameterTypes()).map(Class::getName).collect(Collectors.joining(",")) + ")";
    }

    /**
     * 生成控制台可读的方法及形参列表。供 {@code inspect} 使用。
     *
     * @param method 调用方法
     * @return 控制台可读的方法及形参列表
     */
    private String displaySignature(Method method) {
        return method.getName() + "(" + Arrays.stream(method.getParameterTypes()).map(Class::getTypeName).collect(Collectors.joining(", ")) + ") → " + method.getReturnType().getTypeName();
    }

    /**
     * 根据Java参数类型推断适合的字段类型。供 {@code inspect} 使用。
     *
     * @param type 用于选择处理分支的类型
     * @return 建议的类型
     */
    private String suggestedType(Class<?> type) {
        if (type == boolean.class || type == Boolean.class) return "BOOLEAN";
        if (type == String.class || type == char.class || type == Character.class) return "STRING";
        if (type.isPrimitive() && type != void.class || Number.class.isAssignableFrom(type)) return "NUMBER";
        if (java.util.Map.class.isAssignableFrom(type)) return "MAP";
        if (type.isArray() || java.util.Collection.class.isAssignableFrom(type)) return "LIST";
        if (java.util.Date.class.isAssignableFrom(type) || java.time.temporal.TemporalAccessor.class.isAssignableFrom(type)) return "DATE";
        return "OBJECT";
    }

    /**
     * 选择适合当前Java类型的业务字段类型。
     *
     * @param javaType Java类型
     * @return 与该Java声明匹配的业务字段类型
     */
    public String suggestedBusinessType(String javaType) {
        if (javaType == null || javaType.isBlank()) return "OBJECT";
        try {
            Class<?> type = switch (javaType) {
                case "boolean" -> boolean.class;
                case "byte" -> byte.class;
                case "short" -> short.class;
                case "char" -> char.class;
                case "int" -> int.class;
                case "long" -> long.class;
                case "float" -> float.class;
                case "double" -> double.class;
                case "void" -> void.class;
                default -> Class.forName(javaType, false, getClass().getClassLoader());
            };
            return suggestedType(type);
        } catch (ClassNotFoundException error) {
            return "OBJECT";
        }
    }
}
