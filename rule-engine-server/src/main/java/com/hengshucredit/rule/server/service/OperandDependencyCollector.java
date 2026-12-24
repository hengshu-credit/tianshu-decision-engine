package com.hengshucredit.rule.server.service;

import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 从统一 Operand JSON 递归收集字段路径。 */
public final class OperandDependencyCollector {

    /** 仅提供静态操作，禁止外部实例化。 */
    private OperandDependencyCollector() {
    }

    /** 等级条件和赋值表达式都是读取侧依赖。仅收集当前判断方式使用的字段。 */
    static void collectThreshold(JSONObject row, Set<String> paths) {
        if (row == null) return;
        String op = row.getString("operator");
        if ("is_null".equals(op) || "not_null".equals(op)) {
            collect(row.getJSONObject("nullOperand"), paths);
        } else {
            if (!row.getBooleanValue("minInfinite")) collect(row.getJSONObject("minOperand"), paths);
            if (!row.getBooleanValue("maxInfinite")) collect(row.getJSONObject("maxOperand"), paths);
        }
        collect(row.getJSONObject("resultOperand"), paths);
    }

    /**
     * 收集操作数中的依赖字段。调用入口见 {@code collectArray}。
     *
     * @param operand 结构化表达式节点
     * @param paths 用于收集路径的集合，调用时原地追加
     */
    static void collect(JSONObject operand, Set<String> paths) {
        if (operand == null || paths == null) return;
        String kind = operand.getString("kind");
        if ("FIXED".equals(operand.getString("versionMode")) && ("PATH".equals(kind) || "REFERENCE".equals(kind))) return;
        if ("PATH".equals(kind) || "REFERENCE".equals(kind)) {
            // API 结果由运行时获取，不应投影成调用方必须提交的入参。
            if ("EXTERNAL_API".equalsIgnoreCase(operand.getString("refType"))) return;
            String path = firstText(operand.getString("code"), operand.getString("value"));
            if (path != null) paths.add(path);
            return;
        }
        if ("FUNCTION".equals(kind)) collectArray(operand.getJSONArray("args"), paths);
        else if ("OPERATION".equals(kind)) collectTerms(operand.getJSONArray("terms"), paths);
        else if ("ARRAY".equals(kind)) collectArray(operand.getJSONArray("items"), paths);
        else if ("ACCESS".equals(kind)) {
            collect(operand.getJSONObject("target"), paths);
            collect(operand.getJSONObject("accessor"), paths);
        } else if ("CAST".equals(kind)) collect(operand.getJSONObject("operand"), paths);
    }

    /**
     * 提取操作数直接或间接使用的资源身份。调用入口见 {@code collectReferenceDisplayCodes}。
     *
     * @param root 遍历的根节点
     * @return 引用列表
     */
    public static List<Reference> collectReferences(Object root) {
        List<Reference> references = new ArrayList<>();
        collectReferencesFromTree(root, "$", references);
        return references;
    }

    /**
     * 返回模型中按稳定引用类型持久化的字段编码。运行时需要用它补齐
     * 由表达式直接引用、但不会出现在对外输入字段投影中的衍生变量。
     *
     * @param root 遍历的根节点
     * @param refType 与引用主键配套的资源类型
     * @return 引用展示编码集合
     */
    public static Set<String> collectReferenceDisplayCodes(Object root, String refType) {
        Set<String> codes = new LinkedHashSet<>();
        if (refType == null || refType.trim().isEmpty()) return codes;
        for (Reference reference : collectReferences(root)) {
            // 固定取值由版本解析器执行。脚本选择器映射只是编辑元数据，实际普通读取由语法树提取。
            if (reference.getVersionId()!=null || reference.getPath().contains(".scriptVarRefs[")) continue;
            if (refType.equalsIgnoreCase(reference.getRefType())
                    && reference.getDisplayCode() != null
                    && !reference.getDisplayCode().trim().isEmpty()) {
                codes.add(reference.getDisplayCode().trim());
            }
        }
        return codes;
    }

    /**
     * 提取操作数直接或间接使用的资源身份。调用入口见 {@code collectReferenceDisplayCodes}。
     *
     * @param operand 结构化表达式节点
     * @param result 引用集合
     */
    public static void collectReferences(JSONObject operand, List<Reference> result) {
        if (operand == null || result == null) return;
        collectReferencesFromTree(operand, "$", result);
    }

    /**
     * 递归遍历模型树中的引用节点。供 {@code collectReferences} 使用。
     *
     * @param node 当前处理的节点
     * @param path 需要定位的路径
     * @param result 用于收集引用的集合，调用时原地追加
     */
    private static void collectReferencesFromTree(Object node, String path, List<Reference> result) {
        if (node instanceof JSONObject object) {
            String kind = object.getString("kind");
            if ("LITERAL".equals(kind)) return;
            if ("FIXED".equals(object.getString("versionMode")) && Set.of("REFERENCE", "PATH", "FUNCTION").contains(kind == null ? "" : kind)) {
                Long versionId = com.hengshucredit.rule.core.compiler.OperandVersion.fixedVersionId(object);
                boolean function = "FUNCTION".equals(kind);
                Reference pinned = new Reference(function ? "FUNCTION" : object.getString("refType"),
                        object.getLong(function ? "functionId" : "refId"), object.getString(function ? "functionCode" : "code"),
                        path, "FIXED", null, versionId);
                pinned.versionSource = object.getString("versionSource"); result.add(pinned);
                if (function) collectReferencesFromTree(object.get("args"), path + ".args", result);
                return;
            }
            if ("REFERENCE".equals(kind) || "PATH".equals(kind)) {
                String refType = object.getString("refType");
                Long refId = object.getLong("refId");
                if (refId != null && refType != null && !refType.isBlank()) {
                    addUnique(result, new Reference(refType, refId,
                            firstText(object.getString("code"), object.getString("value")), path));
                }
                if ("PATH".equals(kind)) return;
                if (refId == null || refType == null || refType.isBlank()) {
                    result.add(new Reference(refType, refId,
                            firstText(object.getString("code"), object.getString("value")), path));
                }
            } else if ("FUNCTION".equals(kind)) {
                result.add(new Reference("FUNCTION", object.getLong("functionId"),
                        object.getString("functionCode"), path));
            } else if ("RULE_CALL".equals(kind)) {
                result.add(new Reference("RULE", object.getLong("ruleId"),
                        firstText(object.getString("ruleCode"), object.getString("code")), path, object.getString("versionMode"), object.getLong("versionBindingId")));
            } else if (object.getLong("ruleId") != null && isRuleNode(object)) {
                result.add(new Reference("RULE", object.getLong("ruleId"),
                        firstText(object.getString("ruleCode"), object.getString("code")), path, object.getString("versionMode"), object.getLong("versionBindingId")));
            }
            collectPersistedIdReferences(object, path, result);
            if (object.get("script") instanceof String script) collectScriptCalls(script, path + ".script", result);
            for (Map.Entry<String, Object> entry : object.entrySet()) {
                collectReferencesFromTree(entry.getValue(), path + "." + entry.getKey(), result);
            }
        } else if (node instanceof JSONArray array) {
            for (int index = 0; index < array.size(); index++) {
                collectReferencesFromTree(array.get(index), path + "[" + index + "]", result);
            }
        }
    }

    /**
     * 只提取已保存资源主键的引用。供 {@code collectReferencesFromTree} 使用。
     *
     * @param object 当前处理的对象结构
     * @param path 需要定位的路径
     * @param result 引用集合
     */
    private static void collectPersistedIdReferences(JSONObject object, String path,
                                                     List<Reference> result) {
        boolean pinnedCall = object.get("callOperand") instanceof JSONObject call
                && "FIXED".equals(call.getString("versionMode"));
        if (!pinnedCall && "api-call".equals(object.getString("type"))) addFixedType(object, path, result, "apiId", "EXTERNAL_API", null);
        if ("list-write".equals(object.getString("type"))) {
            JSONArray ids = object.getJSONArray("listIds");
            if (ids != null) for (int i = 0; i < ids.size(); i++) addUnique(result, new Reference("LIST_LIBRARY", ids.getLong(i), null, path + ".listIds[" + i + "]"));
        }
        addPair(object, path, result, "_varId",
                firstText(object.getString("_refType"), object.getString("refType")),
                firstText(object.getString("varCode"), object.getString("refCode"),
                        object.getString("code"), object.getString("value")));
        addPair(object, path, result, "varId", object.getString("refType"),
                firstText(object.getString("refCode"), object.getString("varCode"),
                        object.getString("code"), object.getString("value")));
        addPair(object, path, result, "leftVarId", object.getString("leftRefType"),
                firstText(object.getString("leftVar"), object.getString("leftLabel")));
        addPair(object, path, result, "rightVarId", object.getString("rightRefType"),
                firstText(object.getString("rightVar"), object.getString("rightLabel")));
        addPair(object, path, result, "_targetVarId", object.getString("_targetRefType"),
                object.getString("target"));
        addPair(object, path, result, "_condVarId", object.getString("_condVarRefType"),
                object.getString("condVar"));
        addPair(object, path, result, "_matchVarId", object.getString("_matchVarRefType"),
                object.getString("matchVar"));
        addPair(object, path, result, "_checkVarId", object.getString("_checkVarRefType"),
                object.getString("checkVar"));
        addPair(object, path, result, "_rightVarId", object.getString("_rightRefType"),
                object.getString("value"));
        if (!pinnedCall) addFixedType(object, path, result, "functionId", "FUNCTION",
                object.getString("functionCode"));
        addFixedType(object, path, result, "modelId", "MODEL",
                firstText(object.getString("modelCode"), object.getString("code")));
    }

    /**
     * 提取QL脚本中可静态识别的函数调用。供 {@code collectReferencesFromTree} 使用。
     *
     * @param script 待处理的脚本文本
     * @param path 需要定位的路径
     * @param result 用于收集引用的集合，调用时原地追加
     */
    private static void collectScriptCalls(String script, String path, List<Reference> result) {
        try {
            var tree = com.hengshucredit.rule.core.engine.QLExpressEngineFactory.getInstance().parseToSyntaxTree(script);
            tree.accept(new com.alibaba.qlexpress4.aparser.QLParserBaseVisitor<Void>() {
                /**
                 * 访问脚本语法树中的变量和调用表达式。
                 *
                 * @param call 调用
                 * @return {@code Void} 实例
                 */
                @Override public Void visitVarIdExpr(com.alibaba.qlexpress4.aparser.QLParser.VarIdExprContext call) {
                    String name = call.varId().getText();
                    if ("invokeFunctionById".equals(name) && call.argumentList()!=null) {
                        var args=call.argumentList().expression();
                        Long id=args.isEmpty()?null:literalId(args.get(0).getText());
                        if(id!=null) result.add(new Reference("FUNCTION",id,null,path));
                    }
                    boolean fixed = "executeRuleVersionById".equals(name) || "executeRuleVersionFieldById".equals(name);
                    if ((fixed || "executeRuleById".equals(name) || "executeRuleFieldById".equals(name)) && call.argumentList() != null) {
                        var args = call.argumentList().expression();
                        Long id = args.isEmpty() ? null : literalId(args.get(0).getText());
                        Long bindingId = !fixed || args.size() < 2 ? null : literalId(args.get(1).getText());
                        if (id != null) result.add(new Reference("RULE", id, null, path, fixed ? "FIXED" : "LATEST", bindingId));
                    }
                    if (Set.of("resourceVersionValue", "resourceVersionStatus", "invokeFunctionVersionById").contains(name) && call.argumentList() != null) {
                        var args = call.argumentList().expression();
                        boolean function = "invokeFunctionVersionById".equals(name);
                        int idIndex = function ? 0 : 1, versionIndex = idIndex + 1;
                        if (args.size() > versionIndex) {
                            String type = function ? "FUNCTION" : literalString(args.get(0).getText());
                            Long id = literalId(args.get(idIndex).getText());
                            String token = literalString(args.get(versionIndex).getText());
                            String source = token != null && token.contains(":") ? token.substring(0, token.indexOf(':')) : null;
                            Long versionId = literalId(source == null ? token : token.substring(source.length() + 1));
                            if (type != null && id != null && versionId != null) {
                                Reference reference = new Reference(type, id, null, path + "@" + call.getStart().getStartIndex(), "FIXED", null, versionId);
                                reference.versionSource = source; result.add(reference);
                            }
                        }
                    }
                    return super.visitVarIdExpr(call);
                }
            });
        } catch (com.alibaba.qlexpress4.exception.QLSyntaxException ignored) {
            // Syntax diagnostics are produced by the compile phase; do not invent references on malformed text.
        }
    }
    /**
     * 读取常量操作数中的资源主键。供 {@code visitVarIdExpr} 使用。
     *
     * @param value 待处理的原值
     * @return 常量操作数中的资源主键，无可用值时返回 null
     */
    private static Long literalId(String value) {
        if (value == null || !value.matches("(?:[1-9][0-9]*|'[1-9][0-9]*'|\"[1-9][0-9]*\")")) return null;
        try { return Long.valueOf(value.replace("'", "").replace("\"", "")); }
        catch (NumberFormatException invalid) { return null; }
    }
    /**
     * 提取字面量文本。供 {@code visitVarIdExpr} 使用。
     *
     * @param value 待处理的原值
     * @return 字面量文本，无可用值时返回 null
     */
    private static String literalString(String value) {
        if (value == null || value.length() < 2) return null;
        return value.startsWith("\"") && value.endsWith("\"") || value.startsWith("'") && value.endsWith("'")
                ? value.substring(1, value.length() - 1) : null;
    }

    /**
     * 成对收集资源类型和主键。供 {@code collectPersistedIdReferences} 使用。
     *
     * @param object 当前处理的对象结构
     * @param path 需要定位的路径
     * @param result 引用集合
     * @param idField 主键字段
     * @param refType 与引用主键配套的资源类型
     * @param displayCode 展示编码
     */
    private static void addPair(JSONObject object, String path, List<Reference> result,
                                String idField, String refType, String displayCode) {
        Long refId = object.getLong(idField);
        if (refId == null) return;
        addUnique(result, new Reference(refType, refId, displayCode, path + "." + idField));
    }

    /**
     * 收集指定类型的资源引用。供 {@code collectPersistedIdReferences} 使用。
     *
     * @param object 当前处理的对象结构
     * @param path 需要定位的路径
     * @param result 引用集合
     * @param idField 主键字段
     * @param refType 与引用主键配套的资源类型
     * @param displayCode 展示编码
     */
    private static void addFixedType(JSONObject object, String path, List<Reference> result,
                                     String idField, String refType, String displayCode) {
        Long refId = object.getLong(idField);
        if (refId == null) return;
        addUnique(result, new Reference(refType, refId, displayCode, path + "." + idField));
    }

    /**
     * 按资源身份追加尚未收集的引用。供 {@code addPair} 使用。
     *
     * @param result 用于收集引用的集合，调用时原地追加
     * @param candidate 待核对的候选项
     */
    private static void addUnique(List<Reference> result, Reference candidate) {
        for (Reference existing : result) {
            if (same(existing.refType, candidate.refType)
                    && java.util.Objects.equals(existing.refId, candidate.refId)
                    && java.util.Objects.equals(existing.path, candidate.path)) {
                return;
            }
        }
        result.add(candidate);
    }

    /**
     * 比较两侧的值是否相同。供 {@code addUnique} 使用。
     *
     * @param left 左侧待比较值
     * @param right 右侧待比较值
     * @return 比较两侧的值是否相同
     */
    private static boolean same(String left, String right) {
        return left == null ? right == null : left.equalsIgnoreCase(right);
    }

    /**
     * 判断该节点是否发起规则调用。供 {@code collectReferencesFromTree} 使用。
     *
     * @param object 当前处理的对象结构
     * @return 该节点是否发起规则调用
     */
    private static boolean isRuleNode(JSONObject object) {
        String type = firstText(object.getString("type"), object.getString("actionType"));
        return type != null && type.toUpperCase(java.util.Locale.ROOT).contains("RULE");
    }

    /**
     * 遍历数组操作数中的引用。供 {@code collect} 使用。
     *
     * @param values 输入值集合
     * @param paths 路径集合
     */
    private static void collectArray(JSONArray values, Set<String> paths) {
        if (values == null) return;
        for (int i = 0; i < values.size(); i++) collect(values.getJSONObject(i), paths);
    }

    /**
     * 收集复合表达式各运算项的依赖。供 {@code collect} 使用。
     *
     * @param terms 运算项
     * @param paths 路径集合
     */
    private static void collectTerms(JSONArray terms, Set<String> paths) {
        if (terms == null) return;
        for (int i = 0; i < terms.size(); i++) {
            JSONObject term = terms.getJSONObject(i);
            collect(term == null ? null : term.getJSONObject("operand"), paths);
        }
    }

    /**
     * 按调用方传入的顺序选择首个有效文本。
     *
     * @param values 同一上下文中的值集合
     * @return 按顺序找到的首个有效文本
     */
    private static String firstText(String... values) {
        if (values == null) return null;
        for (String value : values) {
            if (value != null && !value.trim().isEmpty()) return value;
        }
        return null;
    }

    /** 操作数依赖收集器使用的资源引用。 */
    public static final class Reference {
        private final String refType;
        private final Long refId;
        private final String displayCode;
        private final String path;
        private final String versionMode;
        private final Long versionBindingId;
        private final Long versionId;
        private String versionSource;
        /**
         * 读取版本来源。
         *
         * @return 版本来源
         */
        public String getVersionSource() { return versionSource; }

        /**
         * 构造引用，供操作数依赖收集器使用。
         *
         * @param refType 与引用主键配套的资源类型
         * @param refId 被引用资源的主键
         * @param displayCode 展示编码
         * @param path 需要定位的路径
         */
        private Reference(String refType, Long refId, String displayCode, String path) {
            this(refType, refId, displayCode, path, null, null);
        }
        /**
         * 构造引用，供操作数依赖收集器使用。
         *
         * @param refType 与引用主键配套的资源类型
         * @param refId 被引用资源的主键
         * @param displayCode 展示编码
         * @param path 需要定位的路径
         * @param mode 处理模式
         * @param bindingId 版本绑定主键
         */
        private Reference(String refType, Long refId, String displayCode, String path, String mode, Long bindingId) {
            this(refType, refId, displayCode, path, mode, bindingId, null);
        }
        /**
         * 构造引用，供操作数依赖收集器使用。
         *
         * @param refType 与引用主键配套的资源类型
         * @param refId 被引用资源的主键
         * @param displayCode 展示编码
         * @param path 需要定位的路径
         * @param mode 处理模式
         * @param bindingId 版本绑定主键
         * @param versionId 版本记录主键
         */
        private Reference(String refType, Long refId, String displayCode, String path, String mode, Long bindingId, Long versionId) {
            this.refType = refType;
            this.refId = refId;
            this.displayCode = displayCode;
            this.path = path;
            this.versionMode = mode;
            this.versionBindingId = bindingId;
            this.versionId = versionId;
        }
        /**
         * 读取版本主键。
         *
         * @return 版本记录主键
         */
        public Long getVersionId() { return versionId; }
        /**
         * 读取版本模式。
         *
         * @return 版本模式
         */
        public String getVersionMode() { return versionMode; }
        /**
         * 读取业务版本绑定主键。
         *
         * @return 规则业务版本的绑定主键
         */
        public Long getVersionBindingId() { return versionBindingId; }

        /**
         * 读取引用类型。
         *
         * @return 与引用主键配套的资源类型
         */
        public String getRefType() {
            return refType;
        }

        /**
         * 读取引用主键。
         *
         * @return 被引用资源的主键
         */
        public Long getRefId() {
            return refId;
        }

        /**
         * 读取展示编码。
         *
         * @return 展示编码
         */
        public String getDisplayCode() {
            return displayCode;
        }

        /**
         * 读取路径。
         *
         * @return 需要定位的路径
         */
        public String getPath() {
            return path;
        }
    }
}
