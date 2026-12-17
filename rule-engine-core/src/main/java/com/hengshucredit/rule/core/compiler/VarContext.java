package com.hengshucredit.rule.core.compiler;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import com.hengshucredit.rule.core.function.ManagedFunctionInvoker;

/**
 * 变量上下文：通过 refType:id 提供稳定引用到 scriptName 的可靠映射。
 * 解决 varCode 与 scriptName 大小写不一致导致的脚本变量名错误问题。
 *
 * 编译时传入此上下文，所有受管字段只能通过 refType:id 获取脚本引用名。
 *
 * 设计原则：
 * - 只通过 refType + varId 精确查 scriptName，避免不同资源表 ID 冲突
 * - varCode 仅作为错误信息中的展示值，禁止参与关联或回退
 */
public class VarContext {

    /** refType:id → scriptName 映射，用于跨变量/常量/数据对象/模型的精确引用 */
    private final Map<String, String> refIdToScriptName;

    /** 常量 ID → 可信 QLExpress 表达式映射 */
    private final Map<Long, String> constantIdToExpression;

    /** 函数 ID → 当前函数编码映射 */
    private final Map<Long, String> functionIdToCode;

    /** 函数 ID → 固定参数数量映射 */
    private final Map<Long, Integer> functionIdToArity;
    private final Set<Long> nativeFunctionIds;
    private final Map<Long, Integer> legacyFunctionArities;

    /**
     * 兼容旧调用签名；裸 ID 映射不参与受管字段解析。
     *
     * @param varIdToScriptName 仅保留旧参数位置，受管引用请使用带类型与主键映射的重载
     */
    public VarContext(Map<Long, String> varIdToScriptName) {
        this(varIdToScriptName, Collections.emptyMap(), Collections.emptyMap(), Collections.emptyMap());
    }

    /**
     * 兼容旧调用签名；第二个映射被明确忽略，禁止按 varCode 解析引用。
     *
     * @param varIdToScriptName   varId → scriptName
     * @param ignoredVarCodeToScriptName 已废弃的 varCode 映射，不参与解析
     */
    public VarContext(Map<Long, String> varIdToScriptName, Map<String, String> ignoredVarCodeToScriptName) {
        this(varIdToScriptName, ignoredVarCodeToScriptName, Collections.emptyMap(), Collections.emptyMap());
    }

    /**
     * 兼容旧调用签名，仅 refType:id 映射参与受管字段解析。
     *
     * @param varIdToScriptName   旧版变量 ID → scriptName
     * @param ignoredVarCodeToScriptName 已废弃的 varCode 映射，不参与解析
     * @param refIdToScriptName   refType:id → scriptName
     */
    public VarContext(Map<Long, String> varIdToScriptName,
                      Map<String, String> ignoredVarCodeToScriptName,
                      Map<String, String> refIdToScriptName) {
        this(varIdToScriptName, ignoredVarCodeToScriptName, refIdToScriptName, Collections.emptyMap());
    }

    /**
     * 创建仅使用受管字段与常量的编译上下文。
     *
     * @param varIdToScriptName 兼容旧签名，不按裸 ID 查找
     * @param ignoredVarCodeToScriptName 兼容旧签名，不按编码查找
     * @param refIdToScriptName 以类型和主键定位的脚本名表
     * @param constantIdToExpression 常量主键对应的可信表达式
     */
    public VarContext(Map<Long, String> varIdToScriptName,
                      Map<String, String> ignoredVarCodeToScriptName,
                      Map<String, String> refIdToScriptName,
                      Map<Long, String> constantIdToExpression) {
        this(varIdToScriptName, ignoredVarCodeToScriptName, refIdToScriptName, constantIdToExpression,
                Collections.emptyMap(), Collections.emptyMap());
    }

    /**
     * 在字段和常量之外支持受管函数与定长签名校验。
     *
     * @param varIdToScriptName 兼容旧签名，不按裸 ID 查找
     * @param ignoredVarCodeToScriptName 兼容旧签名，不按编码查找
     * @param refIdToScriptName 以类型和主键定位的脚本名表
     * @param constantIdToExpression 常量主键对应的可信表达式
     * @param functionIdToCode 函数主键到调用名的映射
     * @param functionIdToArity 函数主键到固定参数个数的映射
     */
    public VarContext(Map<Long, String> varIdToScriptName,
                      Map<String, String> ignoredVarCodeToScriptName,
                      Map<String, String> refIdToScriptName,
                      Map<Long, String> constantIdToExpression,
                      Map<Long, String> functionIdToCode,
                      Map<Long, Integer> functionIdToArity) {
        this(varIdToScriptName, ignoredVarCodeToScriptName, refIdToScriptName, constantIdToExpression,
                functionIdToCode, functionIdToArity, Collections.emptySet());
    }

    /**
     * 为使用原生函数的项目保留函数主键调用信息。
     *
     * @param varIdToScriptName 兼容旧签名，不按裸 ID 查找
     * @param ignoredVarCodeToScriptName 兼容旧签名，不按编码查找
     * @param refIdToScriptName 以类型和主键定位的脚本名表
     * @param constantIdToExpression 常量主键对应的可信表达式
     * @param functionIdToCode 函数主键到调用名的映射
     * @param functionIdToArity 函数主键到固定参数个数的映射
     * @param nativeFunctionIds 生成原生调用时须携带主键的函数集合
     */
    public VarContext(Map<Long, String> varIdToScriptName,
                      Map<String, String> ignoredVarCodeToScriptName,
                      Map<String, String> refIdToScriptName,
                      Map<Long, String> constantIdToExpression,
                      Map<Long, String> functionIdToCode,
                      Map<Long, Integer> functionIdToArity, Set<Long> nativeFunctionIds) {
        this(varIdToScriptName, ignoredVarCodeToScriptName, refIdToScriptName, constantIdToExpression,
                functionIdToCode, functionIdToArity, nativeFunctionIds, Map.of());
    }

    /**
     * 组装一次编译的引用表。字段、常量和函数映射在编译期间应保持稳定。
     *
     * @param varIdToScriptName 兼容旧签名，裸 ID 不参与受管引用解析
     * @param ignoredVarCodeToScriptName 兼容旧签名，不按编码反查
     * @param refIdToScriptName 类型与主键拼成的键到脚本名，如 {@code VARIABLE:17} 对应 {@code age}
     * @param constantIdToExpression 常量主键到已编码的可信 QL 表达式
     * @param functionIdToCode 已启用函数的主键到当前调用名
     * @param functionIdToArity 固定签名的参数个数，缺少该项时不做定长检查
     * @param nativeFunctionIds 需要按 ID 生成原生函数调用的集合
     * @param legacyFunctionArities 兼容历史签名的参数个数，无旧签名时传空映射
     */
    public VarContext(Map<Long, String> varIdToScriptName,
                      Map<String, String> ignoredVarCodeToScriptName,
                      Map<String, String> refIdToScriptName,
                      Map<Long, String> constantIdToExpression,
                      Map<Long, String> functionIdToCode,
                      Map<Long, Integer> functionIdToArity, Set<Long> nativeFunctionIds,
                      Map<Long, Integer> legacyFunctionArities) {
        this.legacyFunctionArities = Map.copyOf(legacyFunctionArities);
        this.refIdToScriptName = refIdToScriptName != null ? refIdToScriptName : Collections.emptyMap();
        this.constantIdToExpression = constantIdToExpression != null ? constantIdToExpression : Collections.emptyMap();
        this.functionIdToCode = functionIdToCode != null ? functionIdToCode : Collections.emptyMap();
        this.functionIdToArity = functionIdToArity != null ? functionIdToArity : Collections.emptyMap();
        this.nativeFunctionIds = nativeFunctionIds == null ? Collections.emptySet() : Set.copyOf(nativeFunctionIds);
    }

    /**
     * 探查已登记的脚本名，缺少类型、ID 或映射时返回 null。生成脚本时使用
     * {@link #resolveVar(Long, String, String)}，使失效引用产生明确的错误。
     *
     * @param refType 资源类型，例如 VARIABLE
     * @param refId 该类型对应的主键
     * @return 登记的脚本名，找不到时返回 null
     */
    public String getScriptName(String refType, Long refId) {
        if (refId == null || refType == null || refType.trim().isEmpty()) return null;
        return refIdToScriptName.get(refKey(refType, refId));
    }

    /**
     * 读取已编码的常量表达式，可直接嵌入生成脚本，调用方无需再次加引号。
     *
     * @param refId 常量资源主键
     * @return 编译上下文中的可信表达式
     * @throws IllegalArgumentException ID 缺失、未登记或表达式为空
     */
    public String resolveConstant(Long refId) {
        if (refId == null) {
            throw new IllegalArgumentException("常量引用缺少 ID");
        }
        String expression = constantIdToExpression.get(refId);
        if (expression == null || expression.trim().isEmpty()) {
            throw new IllegalArgumentException("常量引用不存在、已停用或值不合法，ID=" + refId);
        }
        return expression;
    }

    /**
     * 按 ID 查找当前函数名，同时校验调用点的实参数量。
     *
     * @param functionId 选择器保存的函数主键
     * @param actualArity 当前调用的实参数量，无参传 0
     * @return 现行函数编码。原生函数还需按 usesNativeFunctionId 决定调用形式
     * @throws IllegalArgumentException 函数失效或实参数量与当前及兼容签名均不符
     */
    public String resolveFunction(Long functionId, int actualArity) {
        if (functionId == null) {
            throw new IllegalArgumentException("受管方法引用缺少 ID");
        }
        String code = functionIdToCode.get(functionId);
        if (code == null || code.trim().isEmpty()) {
            throw new IllegalArgumentException("方法引用不存在或已停用，ID=" + functionId);
        }
        Integer expectedArity = functionIdToArity.get(functionId);
        if (expectedArity != null && expectedArity != actualArity
                && !Integer.valueOf(actualArity).equals(legacyFunctionArities.get(functionId))) {
            throw new IllegalArgumentException("方法 " + code + " 需要 " + expectedArity
                    + " 个参数，实际为 " + actualArity);
        }
        return code;
    }

    /**
     * 判断调用点是否应按原生函数主键生成调用。
     *
     * @param functionId 已校验的非空函数主键
     * @return 该主键是否标记为原生函数
     */
    public boolean usesNativeFunctionId(Long functionId) { return nativeFunctionIds.contains(functionId); }

    /**
     * 是否为空（无任何映射）
     *
     * @return 字段、常量、函数名和固定参数数量四份映射是否均为空
     */
    public boolean isEmpty() {
        return refIdToScriptName.isEmpty() && constantIdToExpression.isEmpty()
                && functionIdToCode.isEmpty() && functionIdToArity.isEmpty();
    }

    /**
     * 返回编译后脚本可能直接引用的名称或表达式，供代码生成器避让内部变量名。
     *
     * @return 去重后的字段名、常量表达式、函数编码和内部调用名
     */
    Collection<String> getReservedScriptExpressions() {
        LinkedHashSet<String> reserved = new LinkedHashSet<>();
        reserved.addAll(refIdToScriptName.values());
        reserved.addAll(constantIdToExpression.values());
        reserved.addAll(functionIdToCode.values());
        reserved.add(ManagedFunctionInvoker.NAME);
        reserved.add(com.hengshucredit.rule.core.function.ResourceVersionFunctions.VALUE);
        reserved.add(com.hengshucredit.rule.core.function.ResourceVersionFunctions.FUNCTION);
        reserved.add(com.hengshucredit.rule.core.function.ResourceVersionFunctions.STATUS);
        return reserved;
    }

    /**
     * 根据变量 ID 和编码解析脚本引用名。
     * 兼容旧调用签名。缺少 ref_type 的受管引用会被拒绝；仅 ID 不参与类型猜测。
     *
     * @param varId   变量数据库 ID（可为 null）
     * @param varCode 变量编码（来自设计器 modelJson，可为 null）
     * @return 脚本中实际使用的引用名，永不为 null
     */
    public String resolveVar(Long varId, String varCode) {
        return resolveVar(varId, null, varCode);
    }

    /**
     * 根据引用类型、ID 和编码解析脚本引用名。
     * 解析规则：只允许 refType:id 精确匹配；varCode 仅用于非受管局部标识符。
     *
     * @param varId   引用字段 ID（可为 null）
     * @param refType 引用类型：VARIABLE/CONSTANT/DATA_OBJECT/MODEL（可为 null）
     * @param varCode 变量编码或字段脚本名（来自设计器 modelJson，可为 null）
     * @return 脚本中实际使用的引用名，永不为 null
     */
    public String resolveVar(Long varId, String refType, String varCode) {
        if ("CONSTANT".equalsIgnoreCase(refType)) {
            return resolveConstant(varId);
        }
        boolean missingId = varId == null;
        boolean missingType = refType == null || refType.trim().isEmpty();
        if (missingId && missingType) {
            // 局部变量、循环项等非受管标识符不参与资源关联，保持原样。
            return varCode == null ? "" : varCode;
        }
        if (missingId || missingType) {
            throw new IllegalArgumentException("受管字段引用缺少 ID 或引用类型");
        }
        String key = refKey(refType, varId);
        String name = refIdToScriptName.get(key);
        if (name == null || name.trim().isEmpty()) {
            throw new IllegalArgumentException("字段引用不存在或已停用，" + key);
        }
        return name;
    }

    /**
     * 为字段引用建立跨资源类型的唯一查找键。
     *
     * @param refType 资源类型
     * @param refId 该类型中的主键
     * @return 大写类型与主键用冒号连接的文本
     */
    private String refKey(String refType, Long refId) {
        return refType.trim().toUpperCase() + ":" + refId;
    }

}
