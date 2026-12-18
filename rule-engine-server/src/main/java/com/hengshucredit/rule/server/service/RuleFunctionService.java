package com.hengshucredit.rule.server.service;

import com.alibaba.fastjson.JSON;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.hengshucredit.rule.core.engine.QLExpressEngine;
import com.hengshucredit.rule.core.function.AggregateBuiltinFunctionRegistry;
import com.hengshucredit.rule.core.function.FunctionParameterContract;
import com.hengshucredit.rule.core.function.FunctionScriptContract;
import com.hengshucredit.rule.core.function.ManagedFunctionInvoker;
import com.hengshucredit.rule.model.dto.RuleResult;
import com.hengshucredit.rule.model.entity.RuleFunction;
import com.hengshucredit.rule.model.entity.RuleFunctionVersion;
import com.hengshucredit.rule.server.mapper.RuleFunctionMapper;
import com.hengshucredit.rule.server.mapper.RuleFunctionVersionMapper;
import com.hengshucredit.rule.server.mapper.RuleProjectMapper;
import org.springframework.stereotype.Service;

import jakarta.annotation.Resource;
import java.time.LocalDateTime;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import com.hengshucredit.rule.core.compiler.VarContext;
import java.util.stream.Collectors;

/** 维护函数签名、实现和历史版本。编译阶段提供按主键索引的元数据，调用阶段按当前或冻结实现执行。 */
@Service
public class RuleFunctionService {
    @Resource private FunctionMethodCatalogService nativeFunctions;
    @Resource private RuleLineageService lineageService;

    /** 作用域：全局 */
    public static final String SCOPE_GLOBAL = "GLOBAL";
    /** 作用域：项目级 */
    public static final String SCOPE_PROJECT = "PROJECT";

    @Resource
    private RuleFunctionMapper functionMapper;

    @Resource
    private RuleFunctionVersionMapper functionVersionMapper;

    @Resource
    private RuleProjectMapper projectMapper;

    @Resource
    private ProjectFilterService projectFilterService;

    @Resource
    private QLExpressEngine qlExpressEngine;

    @Resource
    private FunctionRegistrar functionRegistrar;

    /**
     * 根据项目主键批量补齐函数展示名与同步使用的项目编码。
     *
     * @param list 待回填展示信息的函数列表
     */
    private void fillProjectName(List<RuleFunction> list) {
        ProjectDisplaySupport.fill(list, RuleFunction::getProjectId, projectMapper, (row, project) -> {
            if (project != null) {
                row.setProjectName(project.getProjectName());
                row.setProjectCode(project.getProjectCode());
            }
        });
    }

    /**
     * 同步项目可用函数时合并已启用的全局和项目定义。
     *
     * @param projectId 当前业务所属项目主键
     * @return 客户端可注册的脚本和原生函数
     */
    public List<RuleFunction> listByProject(Long projectId) {
        LambdaQueryWrapper<RuleFunction> wrapper = new LambdaQueryWrapper<>();
        if (projectId != null && projectId > 0) {
            // 同时查询全局函数和指定项目的函数
            wrapper.and(w -> w
                    .eq(RuleFunction::getScope, SCOPE_GLOBAL)
                    .or()
                    .eq(RuleFunction::getScope, SCOPE_PROJECT)
                    .eq(RuleFunction::getProjectId, projectId)
            );
        } else {
            // 只查询全局函数
            wrapper.eq(RuleFunction::getScope, SCOPE_GLOBAL);
        }
        wrapper.eq(RuleFunction::getStatus, 1)
               .orderByAsc(RuleFunction::getFuncCode);
        return functionMapper.selectList(wrapper);
    }

    /**
     * 只查询指定项目维护的函数，排除全局记录。
     *
     * @param projectId 当前业务所属项目主键
     * @return 项目自有函数列表
     */
    public List<RuleFunction> listByProjectOnly(Long projectId) {
        LambdaQueryWrapper<RuleFunction> wrapper = new LambdaQueryWrapper<>();
        wrapper.eq(RuleFunction::getProjectId, projectId)
               .eq(RuleFunction::getScope, SCOPE_PROJECT)
               .eq(RuleFunction::getStatus, 1)
               .orderByAsc(RuleFunction::getFuncCode);
        return functionMapper.selectList(wrapper);
    }

    /**
     * 读取全局范围内的函数定义。
     *
     * @return 可见的全局函数清单
     */
    public List<RuleFunction> listGlobalOnly() {
        LambdaQueryWrapper<RuleFunction> wrapper = new LambdaQueryWrapper<>();
        wrapper.eq(RuleFunction::getScope, SCOPE_GLOBAL)
               .eq(RuleFunction::getStatus, 1)
               .orderByAsc(RuleFunction::getFuncCode);
        return functionMapper.selectList(wrapper);
    }

    /**
     * 为全局签名客户端跨项目加载全部已启用的函数。
     *
     * @return 按作用域及项目整理的启用函数定义
     */
    public List<RuleFunction> listAllEnabled() {
        var functions = functionMapper.selectList(new LambdaQueryWrapper<RuleFunction>()
                .eq(RuleFunction::getStatus, 1)
                .orderByAsc(RuleFunction::getScope)
                .orderByAsc(RuleFunction::getProjectId)
                .orderByAsc(RuleFunction::getFuncCode));
        // 全局客户端没有单个项目上下文，须按项目 ID 批量补齐当前路由编码。
        fillProjectName(functions);
        return functions;
    }

    /**
     * 加载项目目录并构建用于脚本编译的函数编码索引。
     *
     * @param projectId 当前业务所属项目主键
     * @return 函数主键到脚本调用名的映射
     */
    public Map<Long, String> buildFunctionCodeMap(Long projectId) {
        return functionCodeMap(listByProject(projectId));
    }

    /**
     * 从已有目录中筛选有主键及有效编码的函数。
     *
     * @param functions 同一次目录查询得到的可用函数
     * @return 按函数主键索引的原始调用编码
     */
    private Map<Long, String> functionCodeMap(List<RuleFunction> functions) {
        return functions.stream()
                .filter(function -> function.getId() != null && function.getFuncCode() != null
                        && !function.getFuncCode().trim().isEmpty())
                .collect(Collectors.toMap(RuleFunction::getId, RuleFunction::getFuncCode, (left, right) -> left));
    }

    /**
     * 为项目函数调用准备参数个数校验。
     *
     * @param projectId 当前业务所属项目主键
     * @return 按主键索引的声明参数数量
     */
    public Map<Long, Integer> buildFunctionArityMap(Long projectId) {
        return functionArityMap(listByProject(projectId));
    }

    /**
     * 按保存的参数定义计算各函数的形参数量。
     *
     * @param functions 同一次目录查询得到的可用函数
     * @return 函数主键与形参个数的对应关系
     */
    private Map<Long, Integer> functionArityMap(List<RuleFunction> functions) {
        return functions.stream()
                .filter(function -> function.getId() != null)
                .collect(Collectors.toMap(RuleFunction::getId,
                        function -> parseParamNames(function.getParamsJson()).size(), (left, right) -> left));
    }

    /**
     * 查找当前目录中需通过原生注册方式调用的函数。
     *
     * @param projectId 当前业务所属项目主键
     * @return Java 类及 Spring Bean 实现的函数主键集合
     */
    public java.util.Set<Long> buildNativeFunctionIds(Long projectId) {
        return nativeFunctionIds(listByProject(projectId));
    }

    /**
     * 从已加载目录中区分原生实现与脚本函数。
     *
     * @param functions 同一次目录查询得到的可用函数
     * @return 实现方式为 JAVA 或 BEAN 的函数主键
     */
    private java.util.Set<Long> nativeFunctionIds(List<RuleFunction> functions) {
        return functions.stream().filter(function -> function.getId() != null
                        && ("JAVA".equals(function.getImplType()) || "BEAN".equals(function.getImplType())))
                .map(RuleFunction::getId).collect(Collectors.toSet());
    }

    private static final List<String> LEGACY_PDO_PARAMETERS = List.of("bad_rate", "base_score", "base_odds", "pdo", "direction");

    /**
     * 只对目录中实际绑定平台七参实现的全局函数开放旧版 PDO 参数兼容。
     *
     * @param function 待处理的函数定义及实现配置
     * @return 符合兼容实现的精确绑定条件时为 true
     */
    public static boolean supportsLegacyPdo(RuleFunction function) {
        return AggregateBuiltinFunctionRegistry.isCurrentBadRatePdo(function.getFuncCode(), function.getScope(),
                function.getProjectId(), function.getImplType(), function.getImplClass(), function.getImplMethod(),
                function.getImplBeanName(), function.getParamsJson());
    }

    /**
     * 在一次授权目录查询中同时准备函数编码、参数个数和原生身份。
     *
     * @param projectId 当前业务所属项目主键
     * @return 可直接用于本项目编译的函数元数据
     */
    public CompileMetadata buildCompileMetadata(Long projectId) {
        List<RuleFunction> functions = listByProject(projectId);
        return compileMetadata(functions);
    }

    /**
     * 基于同一批函数定义计算签名与兼容参数个数，防止多次查询造成版本错位。
     *
     * @param functions 同一次目录查询得到的可用函数
     * @return 按主键组织的函数编译索引
     */
    CompileMetadata compileMetadata(List<RuleFunction> functions) {
        Map<Long, Integer> legacyArities = functions.stream()
                .filter(function -> function.getId() != null && supportsLegacyPdo(function))
                .collect(Collectors.toMap(RuleFunction::getId, function -> LEGACY_PDO_PARAMETERS.size()));
        return new CompileMetadata(functionCodeMap(functions), functionArityMap(functions), nativeFunctionIds(functions), legacyArities);
    }

    /**
     * 编译阶段的函数目录，允许按主键验证调用名、形参个数和特定旧版签名。
     *
     * @param codes 函数主键到调用编码
     * @param arities 函数主键到参数个数
     * @param nativeIds 已确认的原生函数主键
     * @param legacyArities 符合旧版 PDO 契约的附加参数个数
     */
    public record CompileMetadata(Map<Long, String> codes, Map<Long, Integer> arities, Set<Long> nativeIds,
                                  Map<Long, Integer> legacyArities) {
        /**
         * 将字段路径与常量表达式并入当前函数目录。
         *
         * @param paths 字段引用到脚本路径的索引
         * @param constants 常量引用到可执行表达式的索引
         * @return 供编译器按主键解析引用的变量上下文
         */
        VarContext context(Map<String, String> paths, Map<Long, String> constants) {
            return new VarContext(Map.of(), Map.of(), paths, constants, codes, arities, nativeIds, legacyArities);
        }
    }

    /**
     * 按项目及可选作用域筛选管理页面的函数，补充项目展示信息。
     *
     * @param projectId 当前业务所属项目主键
     * @param pageNum 页码，从 1 开始
     * @param pageSize 每页记录条数
     * @param scope 全局或项目作用域
     * @param projectCode 项目编码
     * @param projectName 项目名称筛选值
     * @param funcCode 函数原始编码
     * @param funcLabel 函数名称筛选值
     * @param implType 脚本、Java 类或 Spring Bean 等实现方式
     * @return 函数列表页和总条数
     */
    public IPage<RuleFunction> pageByProject(Long projectId, int pageNum, int pageSize, String scope,
                                              String projectCode, String projectName, String funcCode, String funcLabel,
                                              String implType) {
        ProjectFilterService.ProjectMatches projectMatches = null;
        if ((projectCode != null && !projectCode.isEmpty())
                || (projectName != null && !projectName.isEmpty())) {
            projectMatches = projectFilterService.resolve(projectCode, projectName);
            if (projectMatches.isEmpty()) {
                return new Page<>(pageNum, pageSize);
            }
        }
        LambdaQueryWrapper<RuleFunction> wrapper = new LambdaQueryWrapper<>();
        wrapper.ne(RuleFunction::getStatus, -1);
        if (scope != null && !scope.isEmpty()) {
            wrapper.eq(RuleFunction::getScope, scope);
        }
        if (projectId != null && projectId > 0) {
            if (scope == null || scope.isEmpty()) {
                // 无 scope 限制时，同时查询全局和项目级
                wrapper.and(w -> w
                        .eq(RuleFunction::getScope, SCOPE_GLOBAL)
                        .or()
                        .eq(RuleFunction::getScope, SCOPE_PROJECT)
                        .eq(RuleFunction::getProjectId, projectId)
                );
            } else if (SCOPE_PROJECT.equals(scope)) {
                wrapper.eq(RuleFunction::getProjectId, projectId);
            }
            // GLOBAL 情况下 projectId 不作为过滤条件
        }
        // 精确匹配函数编码
        if (funcCode != null && !funcCode.isEmpty()) {
            wrapper.like(RuleFunction::getFuncCode, funcCode);
        }
        // 精确匹配函数名称
        if (funcLabel != null && !funcLabel.isEmpty()) {
            wrapper.like(RuleFunction::getFuncName, funcLabel);
        }
        if (implType != null && !implType.isEmpty()) {
            wrapper.eq(RuleFunction::getImplType, implType);
        }
        if (projectMatches != null) {
            wrapper.eq(RuleFunction::getScope, SCOPE_PROJECT)
                    .in(RuleFunction::getProjectId, projectMatches.getProjectIds());
        }
        wrapper.orderByDesc(RuleFunction::getUpdateTime)
                .orderByDesc(RuleFunction::getId);
        IPage<RuleFunction> result = functionMapper.selectPage(new Page<>(pageNum, pageSize), wrapper);
        fillProjectName(result.getRecords());
        return result;
    }

    /**
     * 未固定项目时按作用域、项目信息及函数属性筛选。
     *
     * @param pageNum 页码，从 1 开始
     * @param pageSize 每页记录条数
     * @param scope 全局或项目作用域
     * @param projectId 当前业务所属项目主键
     * @param projectCode 项目编码
     * @param projectName 项目名称筛选值
     * @param funcCode 函数原始编码
     * @param funcLabel 函数名称筛选值
     * @param implType 脚本、Java 类或 Spring Bean 等实现方式
     * @return 当前可见的函数配置页
     */
    public IPage<RuleFunction> pageAll(int pageNum, int pageSize, String scope, Long projectId,
                                        String projectCode, String projectName, String funcCode, String funcLabel,
                                        String implType) {
        ProjectFilterService.ProjectMatches projectMatches = null;
        if ((projectCode != null && !projectCode.isEmpty())
                || (projectName != null && !projectName.isEmpty())) {
            projectMatches = projectFilterService.resolve(projectCode, projectName);
            if (projectMatches.isEmpty()) {
                return new Page<>(pageNum, pageSize);
            }
        }
        LambdaQueryWrapper<RuleFunction> wrapper = new LambdaQueryWrapper<>();
        wrapper.ne(RuleFunction::getStatus, -1);
        if (scope != null && !scope.isEmpty()) {
            wrapper.eq(RuleFunction::getScope, scope);
        }
        // 精确匹配函数编码
        if (funcCode != null && !funcCode.isEmpty()) {
            wrapper.like(RuleFunction::getFuncCode, funcCode);
        }
        // 精确匹配函数名称
        if (funcLabel != null && !funcLabel.isEmpty()) {
            wrapper.like(RuleFunction::getFuncName, funcLabel);
        }
        if (implType != null && !implType.isEmpty()) {
            wrapper.eq(RuleFunction::getImplType, implType);
        }
        // projectId 精确匹配（优先于 projectCode/projectName）
        if (projectId != null && projectId > 0) {
            if (scope == null || scope.isEmpty()) {
                wrapper.and(w -> w
                        .eq(RuleFunction::getScope, SCOPE_GLOBAL)
                        .or()
                        .eq(RuleFunction::getScope, SCOPE_PROJECT)
                        .eq(RuleFunction::getProjectId, projectId)
                );
            } else if (SCOPE_PROJECT.equals(scope)) {
                wrapper.eq(RuleFunction::getProjectId, projectId);
            }
        }
        if (projectMatches != null) {
            wrapper.eq(RuleFunction::getScope, SCOPE_PROJECT)
                    .in(RuleFunction::getProjectId, projectMatches.getProjectIds());
        }
        wrapper.orderByDesc(RuleFunction::getUpdateTime)
                .orderByDesc(RuleFunction::getId);
        IPage<RuleFunction> result = functionMapper.selectPage(new Page<>(pageNum, pageSize), wrapper);
        fillProjectName(result.getRecords());
        return result;
    }

    /**
     * 按稳定主键查询函数配置。
     *
     * @param id 函数主键
     * @return 函数实体，未找到时为空
     */
    public RuleFunction getById(Long id) {
        return functionMapper.selectById(id);
    }

    /**
     * 只分析声明的签名和按稳定主键引用的消费者，不执行或修改函数实现。
     *
     * @param proposed 编辑中的函数签名及参数契约
     * @return 变更前后签名、差异与受影响的引用方
     */
    public com.hengshucredit.rule.model.dto.FunctionSignatureImpact signatureImpact(RuleFunction proposed) {
        RuleFunction current = proposed.getId() == null ? null : getById(proposed.getId());
        if (proposed.getId() != null && (current == null || Integer.valueOf(-1).equals(current.getStatus())))
            throw new IllegalArgumentException("函数不存在或不可访问");
        var parameters = FunctionParameterContract.parse(proposed.getParamsJson());
        List<String> changes = new java.util.ArrayList<>();
        if (current == null) changes.add("新建函数");
        else {
            if (!FunctionParameterContract.parse(current.getParamsJson()).equals(parameters)) changes.add("参数名称、顺序或类型");
            if (!java.util.Objects.equals(current.getReturnType(), proposed.getReturnType())) changes.add("返回类型");
            if (!java.util.Objects.equals(current.getFuncCode(), proposed.getFuncCode())) changes.add("调用编码");
            if (!java.util.Objects.equals(current.getImplType(), proposed.getImplType())
                    || !java.util.Objects.equals(current.getImplClass(), proposed.getImplClass())
                    || !java.util.Objects.equals(current.getImplBeanName(), proposed.getImplBeanName())
                    || !java.util.Objects.equals(current.getImplMethod(), proposed.getImplMethod())
                    || !java.util.Objects.equals(current.getImplScript(), proposed.getImplScript())) changes.add("实现内容");
        }
        List<Map<String, Object>> consumers = current == null ? List.of() : lineageService.directReferenceConsumers("FUNCTION", current.getId());
        return new com.hengshucredit.rule.model.dto.FunctionSignatureImpact(current == null ? "尚未生效" : functionSignature(current),
                functionSignature(proposed), changes, consumers,
                "仅列出当前有权查看、可按稳定 ID 静态识别的消费者；动态脚本调用可能未列出。固定版本继续使用原快照；跟随最新版本的调用需重新检查参数并回归。修改说明或显示名称不改变签名。");
    }

    /**
     * 组合调用名、参数类型和返回类型生成对照文本。
     *
     * @param function 待处理的函数定义及实现配置
     * @return 用于变更比较的函数签名
     */
    private String functionSignature(RuleFunction function) {
        String parameters = FunctionParameterContract.parse(function.getParamsJson()).stream()
                .map(parameter -> parameter.name() + ": " + (parameter.type() == null ? "OBJECT" : parameter.type())
                        + (parameter.javaType() == null ? "" : " [" + parameter.javaType() + "]"))
                .collect(Collectors.joining(", "));
        return function.getFuncCode() + "(" + parameters + ") → " + function.getReturnType();
    }

    /**
     * 获取已保存且可用的函数后执行试算。
     *
     * @param functionId 函数定义主键
     * @param params 按原始字段名提供的执行参数
     * @return 包含成功标记、结果和错误提示的测试详情
     */
    public Map<String, Object> testFunction(Long functionId, Map<String, Object> params) {
        RuleFunction function = getById(functionId);
        if (function == null) {
            throw new IllegalArgumentException("Function not found");
        }
        if (!Integer.valueOf(1).equals(function.getStatus()) && nativeFunctions != null) nativeFunctions.requireNativePermission(function);
        return executeFunctionTest(function, params);
    }

    /**
     * 验证候选实现仅为脚本后直接试算，不写入函数目录。
     *
     * @param function 待处理的函数定义及实现配置
     * @param params 按原始字段名提供的执行参数
     * @return 当前脚本定义的测试结论
     */
    public Map<String, Object> testScript(RuleFunction function, Map<String, Object> params) {
        if (!"SCRIPT".equals(function.getImplType())) throw new IllegalArgumentException("当前配置必须为脚本函数");
        String reserved = ReservedContentCode.error(function.getFuncCode());
        if (reserved != null) throw new IllegalArgumentException(reserved);
        return executeFunctionTest(function, params);
    }

    /**
     * 根据函数类型、参数名和兼容签名准备试算环境，记录耗时与轨迹。
     *
     * @param function 待处理的函数定义及实现配置
     * @param params 按原始字段名提供的执行参数
     * @return 业务结果或失败诊断的结构化映射
     */
    private Map<String, Object> executeFunctionTest(RuleFunction function, Map<String, Object> params) {
        Map<String, Object> context = params == null ? new LinkedHashMap<>() : new LinkedHashMap<>(params);
        String implType = function.getImplType() == null ? "SCRIPT" : function.getImplType().trim().toUpperCase();
        List<String> paramNames = parseParamNames(function.getParamsJson());
        if (context.size() == LEGACY_PDO_PARAMETERS.size() && context.keySet().containsAll(LEGACY_PDO_PARAMETERS)
                && supportsLegacyPdo(function)) {
            paramNames = LEGACY_PDO_PARAMETERS;
        }
        RuleResult ruleResult;
        try (var ignored = com.hengshucredit.rule.core.engine.RuntimeContextBridge.currentContext().bindFunctions(
                functionRegistrar.prepareFunctions(Collections.singletonList(function), qlExpressEngine.getRunner()))) {
            ruleResult = qlExpressEngine.execute(buildFunctionTestScript(function, implType, paramNames), context, true);
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("success", ruleResult.isSuccess());
        result.put("result", ruleResult.getResult());
        result.put("errorMessage", ruleResult.getErrorMessage());
        result.put("executeTimeMs", ruleResult.getExecuteTimeMs());
        result.put("params", context);
        result.put("functionCode", function.getFuncCode());
        if (ruleResult.getTraces() != null) {
            result.put("traces", ruleResult.getTraces());
        }
        return result;
    }

    /**
     * 按稳定主键检查转换函数已启用，再按参数顺序调用。
     *
     * @param functionId 函数定义主键
     * @param args 按签名顺序提供的实际参数
     * @return 转换函数返回的业务值
     */
    public Object invoke(Long functionId, List<Object> args) {
        RuleFunction function = getById(functionId);
        if (function == null) {
            throw new IllegalArgumentException("转换函数不存在: " + functionId);
        }
        if (!Integer.valueOf(1).equals(function.getStatus())) {
            throw new IllegalArgumentException("转换函数已停用: " + function.getFuncCode());
        }
        return invokeSnapshot(function, args);
    }

    /**
     * 直接按传入的冻结定义准备函数并执行，避免改用当前目录中已变更的实现。
     *
     * @param function 待处理的函数定义及实现配置
     * @param args 按签名顺序提供的实际参数
     * @return 指定快照的函数返回值
     */
    public Object invokeSnapshot(RuleFunction function, List<Object> args) {
        if (function == null) {
            throw new IllegalArgumentException("冻结转换函数不存在");
        }
        List<String> paramNames = parseParamNames(function.getParamsJson());
        List<Object> values = args == null ? Collections.emptyList() : args;
        if (values.size() == LEGACY_PDO_PARAMETERS.size() && supportsLegacyPdo(function)) {
            paramNames = LEGACY_PDO_PARAMETERS;
        }
        if (paramNames.size() != values.size()) {
            throw new IllegalArgumentException("转换函数 " + function.getFuncCode() + " 参数数量应为 "
                    + paramNames.size() + "，实际为 " + values.size());
        }
        Map<String, Object> context = new LinkedHashMap<>();
        for (int i = 0; i < paramNames.size(); i++) {
            context.put(paramNames.get(i), values.get(i));
        }
        String implType = function.getImplType() == null ? "SCRIPT" : function.getImplType().trim().toUpperCase();
        RuleResult result;
        try (var ignored = com.hengshucredit.rule.core.engine.RuntimeContextBridge.currentContext().bindFunctions(
                functionRegistrar.prepareFunctions(Collections.singletonList(function), qlExpressEngine.getRunner()))) {
            result = qlExpressEngine.execute(buildFunctionTestScript(function, implType, paramNames), context, false);
        }
        if (!result.isSuccess()) {
            throw new IllegalArgumentException("转换函数 " + function.getFuncCode() + " 执行失败: " + result.getErrorMessage());
        }
        return result.getResult();
    }

    /**
     * 保存新函数，明确普通资源来源，并为其建立初始历史快照。
     *
     * @param func 本次提交的完整函数配置
     */
    public void create(RuleFunction func) {
        func.setBuiltIn(false);
        // 确保 scope 有默认值
        if (func.getScope() == null || func.getScope().isEmpty()) {
            func.setScope(SCOPE_PROJECT);
        }
        functionMapper.insert(func);
        saveVersionSnapshot(func.getId(), "create");
    }

    /**
     * 按实现类型清理不再适用的实现列，更新配置并保留新快照。
     *
     * @param func 本次提交的完整函数配置
     */
    public void update(RuleFunction func) {
        functionMapper.updateImplementation(func);
        saveVersionSnapshot(func.getId(), "update");
    }

    /**
     * 按函数主键删除当前定义。
     *
     * @param id 函数主键
     */
    public void delete(Long id) {
        functionMapper.deleteById(id);
    }

    /**
     * 读取指定函数各次保存形成的不可变记录。
     *
     * @param functionId 函数定义主键
     * @return 供对比和恢复的版本列表
     */
    public List<RuleFunctionVersion> listVersions(Long functionId) {
        return functionVersionMapper.selectList(new LambdaQueryWrapper<RuleFunctionVersion>()
                .eq(RuleFunctionVersion::getFunctionId, functionId)
                .orderByDesc(RuleFunctionVersion::getVersion));
    }

    /**
     * 核对函数主键和历史序号后读取快照。
     *
     * @param functionId 函数定义主键
     * @param version 要查看或恢复的历史版本号
     * @return 对应历史定义，无匹配时为空
     */
    public RuleFunctionVersion getVersion(Long functionId, Integer version) {
        return functionVersionMapper.selectOne(new LambdaQueryWrapper<RuleFunctionVersion>()
                .eq(RuleFunctionVersion::getFunctionId, functionId)
                .eq(RuleFunctionVersion::getVersion, version));
    }

    /**
     * 比较同一函数两次快照中的完整定义。
     *
     * @param functionId 函数定义主键
     * @param leftVersion 比较基准版本号
     * @param rightVersion 待比较的版本号
     * @return 双方版本及定义是否变化的信息
     */
    public Map<String, Object> compareVersions(Long functionId, Integer leftVersion, Integer rightVersion) {
        RuleFunctionVersion left = getVersion(functionId, leftVersion);
        RuleFunctionVersion right = getVersion(functionId, rightVersion);
        if (left == null || right == null) {
            throw new IllegalArgumentException("Version not found");
        }
        Map<String, Object> result = new HashMap<>();
        result.put("left", left);
        result.put("right", right);
        result.put("functionChanged", !sameText(left.getFunctionJson(), right.getFunctionJson()));
        return result;
    }

    /**
     * 将历史实现恢复到现有函数并新增版本记录。
     *
     * @param functionId 函数定义主键
     * @param version 要查看或恢复的历史版本号
     * @return 恢复后重新读取的函数定义
     */
    public RuleFunction rollbackToVersion(Long functionId, Integer version) {
        RuleFunctionVersion snapshot = getVersion(functionId, version);
        if (snapshot == null) {
            throw new IllegalArgumentException("Version not found");
        }
        RuleFunction restored = JSON.parseObject(snapshot.getFunctionJson(), RuleFunction.class);
        restored.setId(functionId);
        functionMapper.updateImplementation(restored);
        saveVersionSnapshot(functionId, "rollback to v" + version);
        return functionMapper.selectById(functionId);
    }

    /**
     * 用新的业务版本号保存当前函数快照与变更说明。
     *
     * @param functionId 函数定义主键
     * @param changeLog 操作人提供的版本变更说明
     */
    private void saveVersionSnapshot(Long functionId, String changeLog) {
        recordAppliedVersion(functionId, null, changeLog, null);
    }

    /**
     * 保存本次生效的函数定义，业务号可复用但历史序号独立递增。
     *
     * @param functionId 函数定义主键
     * @param reusedVersion 需要复用的业务版本号
     * @param changeLog 操作人提供的版本变更说明
     * @param actor 已确认的控制台操作人标识
     * @return 此次生效使用的业务版本号
     */
    public int recordAppliedVersion(Long functionId, Integer reusedVersion, String changeLog, String actor) {
        if (functionId == null) throw new IllegalArgumentException("函数 ID 不能为空");
        RuleFunction function = functionMapper.selectById(functionId);
        if (function == null) throw new IllegalArgumentException("函数不存在");
        int businessVersion = reusedVersion == null ? listVersions(functionId).stream()
                .mapToInt(RuleFunctionVersion::getDisplayVersion).max().orElse(0) + 1 : reusedVersion;
        RuleFunctionVersion version = new RuleFunctionVersion();
        version.setFunctionId(functionId);
        version.setVersion(nextVersion(functionId));
        version.setBusinessVersion(businessVersion);
        version.setFunctionJson(JSON.toJSONString(function));
        version.setChangeLog(changeLog);
        version.setPublishTime(LocalDateTime.now());
        version.setPublishBy(actor);
        if (functionVersionMapper.insert(version) != 1) throw new IllegalStateException("函数版本写入失败");
        return businessVersion;
    }

    /**
     * 根据函数现有历史计算下一次保存序号。
     *
     * @param functionId 函数定义主键
     * @return 新的不可变序号，首条从 1 开始
     */
    private int nextVersion(Long functionId) {
        List<RuleFunctionVersion> versions = listVersions(functionId);
        if (versions == null || versions.isEmpty()) return 1;
        Integer current = versions.get(0).getVersion();
        return (current == null ? 0 : current) + 1;
    }

    /**
     * 按完整字符串比较两个可空版本。
     *
     * @param left 原始函数配置
     * @param right 对比目标配置
     * @return 两侧均为空或内容一致时为 true
     */
    private boolean sameText(String left, String right) {
        if (left == null) return right == null;
        return left.equals(right);
    }

    /**
     * 核对函数及形参标识，再按实现类型构建试运行脚本。
     *
     * @param function 待处理的函数定义及实现配置
     * @param implType 脚本、Java 类或 Spring Bean 等实现方式
     * @param paramNames 按声明顺序排列的参数名
     * @return 可交给执行器测试的调用表达式
     */
    private String buildFunctionTestScript(RuleFunction function, String implType, List<String> paramNames) {
        String functionCode = FunctionScriptContract.requireIdentifier(function.getFuncCode());
        StringBuilder script = new StringBuilder();
        if ("SCRIPT".equals(implType)) {
            script.append(functionRegistrar.buildScriptFunctionPrefix(Collections.singletonList(function)));
        }
        boolean managedNative = function.getId() != null && ("JAVA".equals(implType) || "BEAN".equals(implType));
        script.append("__function_test_result = ")
                .append(managedNative ? ManagedFunctionInvoker.NAME : functionCode)
                .append("(");
        if (managedNative) {
            script.append('"').append(function.getId()).append('"');
            if (!paramNames.isEmpty()) script.append(", ");
        }
        script.append(String.join(", ", paramNames))
                .append(");\n");
        script.append("__function_test_result");
        return script.toString();
    }

    /**
     * 根据统一参数契约解析函数形参名称。
     *
     * @param paramsJson 保存的函数参数定义
     * @return 与函数调用顺序一致的形参列表
     */
    private List<String> parseParamNames(String paramsJson) {
        return FunctionParameterContract.names(paramsJson);
    }

}
