package com.hengshucredit.rule.server.transfer;

import com.alibaba.fastjson.JSON;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.hengshucredit.rule.core.function.AggregateBuiltinFunctionRegistry;
import com.hengshucredit.rule.core.function.FunctionParameterContract;
import com.hengshucredit.rule.model.entity.RuleFunction;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.mapper.RuleFunctionMapper;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import com.hengshucredit.rule.server.service.FunctionMethodCatalogService;
import com.hengshucredit.rule.server.service.RuleFunctionService;
import org.springframework.stereotype.Component;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** 预检及导入共用目标环境的真实函数绑定；源环境 ID 不能决定更新目标。 */
@Component
final class TransferFunctionTargets {
    private final RuleFunctionMapper functions;
    private final ConsoleProjectAccess projects;
    private final FunctionMethodCatalogService catalog;

    /**
     * 接入目标函数查询、项目授权与原生实现核验。
     *
     * @param functions 函数表读写接口
     * @param projects 控制台项目访问服务
     * @param catalog 已部署的原生方法目录
     */
    TransferFunctionTargets(RuleFunctionMapper functions, ConsoleProjectAccess projects, FunctionMethodCatalogService catalog) {
        this.functions = functions;
        this.projects = projects;
        this.catalog = catalog;
    }

    /**
     * 根据内置方法目录识别平台保留函数编码。
     *
     * @param definition 源函数定义
     * @return 匹配平台登记时为 true
     */
    static boolean reserved(Map<String,Object> definition) {
        return AggregateBuiltinFunctionRegistry.managementMethod((String)definition.get("funcCode")) != null;
    }

    /**
     * 函数迁移的兼容性判断，区分原样复用、需要启用更新、审批覆盖及禁止迁移。
     *
     * @param id 匹配到的目标函数主键
     * @param type 冲突或更新类别
     * @param action 建议采用的处理动作
     * @param message 判断依据和操作提示
     * @param current 允许覆盖时记录的目标配置
     */
    record Match(Long id, String type, String action, String message, Map<String,Object> current) {
        /**
         * 创建不附带目标配置的函数匹配结论。
         *
         * @param id 已匹配的目标函数主键
         * @param type 冲突分类
         * @param action 建议的迁移动作
         * @param message 匹配原因
         */
        Match(Long id, String type, String action, String message) { this(id, type, action, message, Map.of()); }
        /**
         * 判断现有目标函数能否直接绑定。
         *
         * @return 选择 REUSE 时为 true
         */
        boolean reused() { return "REUSE".equals(action); }
        /**
         * 判断是否需要通过审批更新目标函数。
         *
         * @return 选择 OVERWRITE 时为 true
         */
        boolean update() { return "OVERWRITE".equals(action); }
    }

    /**
     * 核对函数范围、启用状态、原生签名及权限，兼容旧版 PDO 调用并防止平台方法降级。
     *
     * @param original 保留源作用域的原始函数定义
     * @param incoming 按目标身份改写后的导入配置
     * @param projectId 所属项目主键
     * @param updateFunctions 是否允许更新目标函数
     * @param preserveSourceScope 是否保留来源项目和共享全局资源的范围
     * @param lock 是否为后续写入锁定目标记录
     * @return 复用、更新或阻断结论，不需特殊处理时为空
     */
    Match resolve(Map<String,Object> original, Map<String,Object> incoming, Long projectId,
                  boolean updateFunctions, boolean preserveSourceScope, boolean lock) {
        boolean platform = reserved(original);
        if (!platform && !updateFunctions && !(preserveSourceScope && "GLOBAL".equals(original.get("scope")))) return null;
        String code = (String)original.get("funcCode");
        if (platform && (!"GLOBAL".equals(original.get("scope")) || !"0".equals(String.valueOf(original.get("projectId")))))
            return incompatible(null, code, "平台内置函数必须来自全局范围");
        if (code == null || projectId == null || projectId < 0) return null;
        var source = JSON.parseObject(CanonicalJson.write(incoming), RuleFunction.class);
        var query = new LambdaQueryWrapper<RuleFunction>()
                .eq(RuleFunction::getProjectId, projectId).eq(RuleFunction::getScope, projectId == 0 ? "GLOBAL" : "PROJECT")
                .eq(RuleFunction::getFuncCode, code).ne(RuleFunction::getStatus, -1);
        // 导入事务在比较及审批期间持有目标行，避免并发更新使签名判断过期。
        if (lock) query.last("FOR UPDATE");
        RuleFunction target = functions.selectOne(query);
        if (target == null) return platform ? incompatible(null, code, "目标环境缺少已注册的平台内置函数") : null;
        Long id = target.getId();
        var modules = com.hengshucredit.rule.server.security.BuiltinPermissionCatalog.functionModules(target);
        for (var module : modules) projects.requirePermission(module + ":view", projectId);
        if (!Objects.equals(code, target.getFuncCode()) || !Objects.equals(code, source.getFuncCode())
                || !Integer.valueOf(1).equals(target.getStatus()) || source.getStatus() != null && source.getStatus() != 1)
            return incompatible(id, code, "目标编码或函数启用状态不匹配");
        if (platform) {
            Method current = AggregateBuiltinFunctionRegistry.managementMethod(code);
            Method from = platformMethod(source, current);
            Method to = platformMethod(target, current);
            if (from == null || to == null || !Objects.equals(source.getReturnType(), target.getReturnType()))
                return incompatible(id, code, "平台实现、方法签名或返回类型不匹配");
            // 只有注册器的七参 PDO 入口支持旧五参调用；绝不将七参目标降级。
            if (from.getParameterCount() == 5 && RuleFunctionService.supportsLegacyPdo(target))
                return reused(id, "目标七参平台方法兼容包内五参调用，保留现有函数");
            if (!from.equals(to) && !(RuleFunctionService.supportsLegacyPdo(source) && to.getParameterCount() == 5))
                return incompatible(id, code, "目标运行时不支持该方法变更");
            if (from.equals(to) && sameParameters(source, target) && !updateFunctions)
                return reused(id, "已绑定目标环境兼容的内置函数");
        }
        var targetConfig = CanonicalJson.readMap(JSON.toJSONString(target));
        if (TransferResourceComparison.reusable(TransferResourceType.FUNCTION, incoming, targetConfig, "ACTIVE"))
            return reused(id, "已绑定目标环境相同的函数");
        if (!updateFunctions)
            return new Match(id, "FUNCTION_UPDATE_REQUIRED", "ENABLE_FUNCTION_UPDATE",
                    code + " 的目标函数定义与包内不同，请勾选更新函数后重新预检");
        for (String permission : List.of("transfer:import", "approval:submit"))
            projects.requirePermission(permission, projectId);
        for (var module : modules) {
            for (var action : List.of("upload", "edit", "submit")) projects.requirePermission(module + ":" + action, projectId);
        }
        catalog.requireNativePermission(source);
        catalog.requireNativePermission(target);
        return new Match(id, "FUNCTION_UPDATE_SELECTED", "OVERWRITE",
                code + " 将通过审批更新既有函数，使用包内参数和样例，保留目标函数 ID", targetConfig);
    }

    /**
     * 按精确参数解析平台 Java 方法，并核对管理端登记。
     *
     * @param function 待检查的函数定义
     * @param current 目录中当前登记的反射方法
     * @return 匹配的实现方法，不支持时为 null
     */
    private static Method platformMethod(RuleFunction function, Method current) {
        if (!"JAVA".equals(function.getImplType()) || function.getImplBeanName() != null
                || !current.getDeclaringClass().getName().equals(function.getImplClass())) return null;
        try {
            var actual = FunctionParameterContract.resolveMethod(current.getDeclaringClass(), function.getImplMethod(),
                    function.getFuncCode(), function.getParamsJson());
            return AggregateBuiltinFunctionRegistry.isManagementMethod(function.getFuncCode(), actual) ? actual : null;
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    /**
     * JVM 方法校验后再按顺序核对业务参数名与类型。
     *
     * @param source 源资源配置
     * @param target 目标资源配置
     * @return 参数个数、顺序、名称和业务类型一致时为 true
     */
    private static boolean sameParameters(RuleFunction source, RuleFunction target) {
        // 已经核过 JVM 方法。旧包可省略 javaType，调用方仍依赖参数名、顺序和业务类型。
        var left = FunctionParameterContract.parse(source.getParamsJson());
        var right = FunctionParameterContract.parse(target.getParamsJson());
        if (left.size() != right.size()) return false;
        for (int index = 0; index < left.size(); index++) {
            if (!left.get(index).name().equals(right.get(index).name()) ||
                    !Objects.equals(left.get(index).type(), right.get(index).type())) return false;
        }
        return true;
    }

    /**
     * 对不兼容的函数给出阻断结论。
     *
     * @param id 目标函数主键
     * @param code 函数编码
     * @param reason 无法迁移的原因
     * @return 附原因的 BLOCK 结果
     */
    private static Match incompatible(Long id, String code, String reason) {
        return new Match(id, "FUNCTION_INCOMPATIBLE", "BLOCK", code + "：" + reason);
    }

    /**
     * 标记目标函数可复用，保留目标 ID。
     *
     * @param id 目标函数主键
     * @param reason 允许复用的原因
     * @return 无需写入的匹配结果
     */
    private static Match reused(Long id, String reason) { return new Match(id, null, "REUSE", reason); }
}
