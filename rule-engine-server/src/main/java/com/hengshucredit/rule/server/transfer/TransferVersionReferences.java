package com.hengshucredit.rule.server.transfer;

import com.hengshucredit.rule.server.service.ExternalApiExecutionConfig;

import com.alibaba.fastjson.JSON;
import java.util.*;

/**
 * 区分引用位置、资源主键和版本主键，扫描结构化配置与脚本调用，并保护相应属性不被普通引用重写重复处理。
 */
final class TransferVersionReferences {
    static boolean script(String key, Map<?,?> map) {
        return Set.of("script","requestScript","responseScript","conditionExpression","expression").contains(key)
                || "implScript".equals(key) && "SCRIPT".equals(map.get("implType"));
    }

    static boolean sourceType(String type) {
        return Set.of("EXTERNAL_API", "EXTERNAL_DATASOURCE","DATABASE","SFTP","LIST_LIBRARY","FIELD_VALIDATION").contains(type);
    }

    static final Set<String> VALUES = Set.of("defaultValue", "exampleValue", "testParams", "testSampleParams", "sampleParams", "description", "optionValue");
    /**
     * 限制实例化，迁移固定引用的扫描与清单校验共用静态方法。
     */
    private TransferVersionReferences() { }

    /**
     * 一处已定位的版本引用。结构化引用保留字段名和镜像路径，脚本引用记录实参起止位置，重写时保留周围语法。
     *
     * @param path 版本引用在原配置中的定位路径
     * @param refType 脚本或操作数声明的资源类别
     * @param refId 被引用的资源或子字段主键
     * @param versionId 源版本或绑定主键，跟随最新版时为零
     * @param versionSource 版本所属的记录类型或最新版标记
     * @param idField 结构化资源主键属性名
     * @param versionField 结构化版本主键属性名
     * @param aliases 需一起改写的镜像属性路径
     * @param scriptPath 引用所在脚本的配置路径，非脚本引用为空
     * @param idStart 资源实参起始偏移
     * @param idEnd 资源实参结束偏移，不含该位置
     * @param versionStart 版本实参起始偏移，可为空
     * @param versionEnd 版本实参结束偏移，不含该位置
     */
    record Reference(String path, String refType, Long refId, Long versionId, String versionSource,
                     String idField, String versionField, List<String> aliases, String scriptPath,
                     Integer idStart, Integer idEnd, Integer versionStart, Integer versionEnd) {
        /**
         * 记录结构化操作数的资源及版本身份，不附带脚本位置。
         *
         * @param path 配置字段路径
         * @param refType 资源或子字段类型
         * @param refId 被引用的资源或字段主键
         * @param versionId 版本记录主键
         * @param versionSource 版本记录所属来源
         * @param idField 保存业务主键的字段名
         * @param versionField 保存版本主键的字段名
         * @param aliases 需要随主引用同步改写的镜像路径
         */
        Reference(String path, String refType, Long refId, Long versionId, String versionSource, String idField, String versionField, List<String> aliases) {
            this(path, refType, refId, versionId, versionSource, idField, versionField, aliases, null, null, null, null, null);
        }
        /**
         * 用所在资源与路径共同定位版本选择，避免同一资源中多个引用混淆。
         *
         * @param resourceKey 包含该引用的资源键
         * @return 唯一的引用选择键
         */
        String key(String resourceKey) { return resourceKey + "|" + path; }
        /**
         * 标记应交由版本重写处理的属性和镜像，避免普通关联逻辑重复改写。
         *
         * @return 受版本重写管理的路径集合
         */
        Set<String> ownedPaths() {
            Set<String> paths = new HashSet<>(aliases);
            if (scriptPath != null) paths.add(scriptPath);
            for (String field : List.of(idField, versionField, "versionOwnerId")) paths.add(TransferJsonPath.child(path, field));
            return paths;
        }
        /**
         * 提取清单中可与实际配置逐项核对的版本信息。
         *
         * @return 引用位置、类型、资源 ID、版本 ID 和版本来源
         */
        Map<String, Object> descriptor() {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("path", path); result.put("refType", refType); result.put("refId", refId);
            result.put("versionId", versionId); result.put("versionSource", versionSource);
            return result;
        }
    }

    /**
     * 从配置根开始扫描结构化及静态脚本引用。
     *
     * @param configuration 待迁移的业务配置
     * @return 可以定位并重写的版本引用列表
     */
    static List<Reference> scan(Object configuration) {
        List<Reference> result = new ArrayList<>();
        visit(configuration, "", null, "", "", result);
        return result;
    }

    /**
     * 递归识别固定版本操作数和序列化配置，跳过业务字面量，同时登记同一主键的镜像位置。
     *
     * @param node 当前配置节点
     * @param path 节点指针
     * @param parent 上层配置对象
     * @param parentPath 上层对象指针
     * @param property 当前节点在上层的属性名
     * @param result 接收引用描述的列表
     */
    private static void visit(Object node, String path, Map<?, ?> parent, String parentPath, String property, List<Reference> result) {
        if (node instanceof Map<?, ?> map) {
            if ("LITERAL".equals(map.get("kind"))) return;
            if ("FIXED".equals(map.get("versionMode"))) {
                boolean rule = map.get("versionBindingId") != null;
                String type = rule ? "RULE" : "FUNCTION".equals(map.get("kind")) ? "FUNCTION" : String.valueOf(map.get("refType"));
                String idField = rule ? "ruleId" : "FUNCTION".equals(type) ? "functionId" : map.containsKey("refId") ? "refId" : map.containsKey("varId") ? "varId" : "_varId";
                String versionField = rule ? "versionBindingId" : "versionId";
                if (!sourceType(type) && !Set.of("RULE", "VARIABLE", "CONSTANT", "MODEL", "MODEL_OUTPUT", "DATA_OBJECT", "DATA_OBJECT_ROOT", "EXTERNAL_API", "FUNCTION").contains(type))
                    throw new IllegalArgumentException("不支持的固定版本引用类型: " + type);
                Long id = positive(map.get(idField)), version = positive(map.get(versionField));
                List<String> aliases = new ArrayList<>();
                if (parent != null) {
                    List<String> candidates = switch (property) {
                        case "leftOperand" -> List.of("leftVarId", "_varId", "varId", "_condVarId");
                        case "rightOperand" -> List.of("rightVarId", "_rightVarId");
                        case "targetOperand" -> List.of("_targetVarId", "varId");
                        case "callOperand" -> "EXTERNAL_API".equals(type) ? List.of("apiId") : List.of("functionId");
                    case "matchOperand" -> List.of("_matchVarId");
                        case "checkOperand" -> List.of("_checkVarId");
                        case "operand", "sourceOperand", "valueOperand" -> List.of("_varId", "varId");
                        default -> List.of();
                    };
                    for (String alias : candidates) if (Objects.equals(String.valueOf(id), String.valueOf(parent.get(alias))))
                        aliases.add(TransferJsonPath.child(parentPath, alias));
                }
                result.add(new Reference(path, type, id, version, rule ? "RULE_BINDING" : Objects.toString(map.get("versionSource"), "SNAPSHOT"), idField, versionField, aliases));
            }
            for (var entry : map.entrySet()) {
                String key = String.valueOf(entry.getKey());
                if (key.startsWith("_transfer") || "modelContent".equals(key)) continue;
                if (script(key,map) && entry.getValue() instanceof String script && !script.isBlank()) scanScript(script, TransferJsonPath.child(path, key), result);
                String child = TransferJsonPath.child(path, key);
                if (ExternalApiExecutionConfig.isRequestFieldDefault(key, path, map))
                    ExternalApiExecutionConfig.visitDefaultOperands(entry.getValue(), child, TransferJsonPath::child,
                            (at, operand) -> visit(operand, at, null, "", "", result));
                else if (!VALUES.contains(key)) visit(entry.getValue(), child, map, path, key, result);
            }
        } else if (node instanceof List<?> list) {
            for (int i = 0; i < list.size(); i++) visit(list.get(i), path + "/" + i, null, "", "", result);
        } else if (node instanceof String text && (text.stripLeading().startsWith("{") || text.stripLeading().startsWith("["))) {
            Object parsed;
            try { parsed = JSON.parse(text); } catch (com.alibaba.fastjson.JSONException invalid) { return; }
            visit(parsed, path + "/@json", parent, parentPath, property, result);
        }
    }

    /**
     * 沿脚本语法树识别明确的规则、函数和固定版本调用，记录待替换实参的源位置。
     *
     * @param script 脚本原文
     * @param path 脚本属性的配置指针
     * @param result 接收脚本调用引用的列表
     */
    private static void scanScript(String script, String path, List<Reference> result) {
        var tree = com.hengshucredit.rule.core.engine.QLExpressEngineFactory.getInstance().parseToSyntaxTree(script);
        tree.accept(new com.alibaba.qlexpress4.aparser.QLParserBaseVisitor<Void>() {
            /**
             * 只解析平台约定的调用名及静态身份参数，其他表达式继续向下遍历。
             *
             * @param call 变量读取或函数调用节点
             * @return 访问子表达式的结果，引用位置另存到收集列表
             */
            @Override public Void visitVarIdExpr(com.alibaba.qlexpress4.aparser.QLParser.VarIdExprContext call) {
                String name = call.varId().getText();
                if (!Set.of("executeRuleVersionById", "executeRuleVersionFieldById", "executeRuleById", "executeRuleFieldById", "resourceVersionValue", "resourceVersionStatus", "invokeFunctionVersionById").contains(name)) return super.visitVarIdExpr(call);
                if (call.argumentList() == null) throw new IllegalArgumentException("固定版本脚本调用缺少参数");
                var args = call.argumentList().expression();
                boolean rule = name.startsWith("executeRule"), function = name.startsWith("invokeFunction");
                boolean latest = Set.of("executeRuleById", "executeRuleFieldById").contains(name);
                int idIndex = rule || function ? 0 : 1, versionIndex = idIndex + 1;
                if (args.size() <= (latest ? idIndex : versionIndex)) throw new IllegalArgumentException("固定版本脚本调用参数不完整");
                String type = rule ? "RULE" : function ? "FUNCTION" : literal(args.get(0).getText());
                String token = latest ? "0" : literal(args.get(versionIndex).getText());
                String source = latest ? "LATEST" : rule ? "RULE_BINDING" : token.contains(":") ? token.substring(0, token.indexOf(':')) : "SNAPSHOT";
                Long version = latest ? 0L : positive(token.contains(":") ? token.substring(token.indexOf(':') + 1) : token);
                var id = args.get(idIndex); var ver = latest ? null : args.get(versionIndex);
                result.add(new Reference(path + "/@call:" + call.getStart().getStartIndex(), type, positive(literal(id.getText())), version, source,
                        "refId", "versionId", List.of(), path, id.getStart().getStartIndex(), id.getStop().getStopIndex() + 1,
                        ver == null ? null : ver.getStart().getStartIndex(), ver == null ? null : ver.getStop().getStopIndex() + 1));
                return super.visitVarIdExpr(call);
            }
        });
    }

    /**
     * 提取正整数或成对引号中的常量，拒绝动态计算的资源与版本标识。
     *
     * @param value 脚本实参表达式原文
     * @return 可直接核验的实参文本
     */
    static String literal(String value) {
        if (value.matches("[1-9][0-9]*")) return value;
        if (value.length() < 2 || !(value.startsWith("\"") && value.endsWith("\"") || value.startsWith("'") && value.endsWith("'")))
            throw new IllegalArgumentException("动态脚本版本引用必须先改为明确的资源和版本 ID，不能猜测跨环境映射");
        return value.substring(1, value.length() - 1);
    }

    /**
     * 校验版本引用中的主键为十进制正整数且未溢出。
     *
     * @param value 待检查的字段值
     * @return 长整型主键
     */
    static Long positive(Object value) {
        if (value == null || !String.valueOf(value).matches("[1-9][0-9]*")) throw new IllegalArgumentException("版本引用必须包含有效 ID");
        try { return Long.valueOf(String.valueOf(value)); }
        catch (NumberFormatException invalid) { throw new IllegalArgumentException("版本引用 ID 超出范围", invalid); }
    }

    /**
     * 将版本清单逐项与实际扫描结果对照，拒绝重复、伪造或多余路径，并补齐旧包缺失的描述。
     *
     * @param resource 当前迁移资源及引用描述
     * @return 带资源键和引用选择键的版本清单
     */
    static List<Map<String, Object>> descriptors(TransferBundle.Resource resource) {
        Map<String, Map<String, Object>> declared = new LinkedHashMap<>();
        for (Map<String, Object> value : resource.versionReferences()) {
            if (declared.put(String.valueOf(value.get("path")), value) != null) throw new IllegalArgumentException("版本引用路径重复");
        }
        List<Map<String, Object>> result = new ArrayList<>();
        for (Reference reference : scan(resource.configuration())) {
            Map<String, Object> descriptor = declared.remove(reference.path());
            if (descriptor == null) descriptor = reference.descriptor();
            for (var field : reference.descriptor().entrySet()) {
                if (!Objects.equals(String.valueOf(field.getValue()), String.valueOf(descriptor.get(field.getKey()))))
                    throw new IllegalArgumentException("版本清单与配置引用不一致: " + reference.path());
            }
            Map<String, Object> row = new LinkedHashMap<>(descriptor);
            row.put("referenceKey", reference.key(resource.key())); row.put("sourceResourceKey", resource.key()); result.add(row);
        }
        if (!declared.isEmpty()) throw new IllegalArgumentException("版本清单包含不存在的引用路径");
        return result;
    }
}
