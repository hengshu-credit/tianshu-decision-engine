package com.hengshucredit.rule.core.script;

import com.alibaba.qlexpress4.Express4Runner;
import com.alibaba.qlexpress4.aparser.RuleContext;
import com.alibaba.qlexpress4.aparser.ParseTree;
import com.alibaba.qlexpress4.aparser.QLParser;
import com.alibaba.qlexpress4.aparser.QLParserBaseVisitor;
import com.alibaba.qlexpress4.exception.QLSyntaxException;
import com.hengshucredit.rule.core.engine.QLExpressEngineFactory;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 通过 QL 语法树和引擎识别的外部变量分析脚本输入、局部符号及输出，无需实际执行规则。
 */
public class QLScriptAnalyzer {

    private final Express4Runner runner = QLExpressEngineFactory.getInstance();

    /**
     * 检查语法并遍历语法树，静态提取输入、局部符号和输出。解析错误转换为诊断。
     *
     * @param script 待分析的 QL 源码
     * @return 包含字段依赖及诊断的分析结果
     */
    public QLScriptAnalysis analyze(String script) {
        if (script == null || script.isBlank()) {
            return QLScriptAnalysis.parseError("QL_PARSE_ERROR", "$", "QL 脚本不能为空");
        }
        try {
            runner.check(script);
            QLParser.ProgramContext tree = runner.parseToSyntaxTree(script);
            AnalysisVisitor visitor = new AnalysisVisitor(tree);
            tree.accept(visitor);
            return visitor.toAnalysis(runner.getOutVarNames(script), runner.getOutVarAttrs(script));
        } catch (QLSyntaxException | IllegalArgumentException error) {
            return QLScriptAnalysis.parseError("QL_PARSE_ERROR", "$", safeMessage(error));
        }
    }

    /**
     * 在解析异常没有有效消息时提供统一提示。
     *
     * @param error 解析器抛出的异常
     * @return 异常消息或缺省解析失败提示
     */
    private static String safeMessage(Throwable error) {
        String message = error == null ? null : error.getMessage();
        return message == null || message.isBlank() ? "QL 脚本解析失败" : message;
    }

    /**
     * 单次分析使用的语法访问器，按词法作用域记录读取、声明和赋值历史，跟踪显式结果来源。
     */
    private static final class AnalysisVisitor extends QLParserBaseVisitor<Void> {

        private final Deque<Set<String>> visibleScopes = new ArrayDeque<>();
        private final Map<String, Integer> localSymbolPositions = new LinkedHashMap<>();
        private final Map<String, String> localAssignments = new LinkedHashMap<>();
        private final Map<String, List<AssignmentExpression>> assignmentHistory =
                new LinkedHashMap<>();
        private final Set<String> topLevelAssignments = new LinkedHashSet<>();
        private final List<ReadCandidate> reads = new ArrayList<>();
        private final List<QLScriptAnalysis.Diagnostic> diagnostics = new ArrayList<>();
        private final Set<String> diagnosticKeys = new HashSet<>();
        private QLParser.ExpressionContext resultExpression;
        private int resultAssignmentPosition;
        private boolean explicitResult;

        private final Set<QLParser.ExpressionContext> topLevelExpressions =
                Collections.newSetFromMap(new java.util.IdentityHashMap<>());

        /**
         * 创建根词法作用域并登记顶层表达式，以区分可公开的赋值和嵌套赋值。
         *
         * @param tree 完整脚本语法树
         */
        private AnalysisVisitor(QLParser.ProgramContext tree) {
            visibleScopes.push(new LinkedHashSet<>());
            if (tree.blockStatements() != null) {
                for (QLParser.BlockStatementContext statement : tree.blockStatements().blockStatement()) {
                    if (statement instanceof QLParser.ExpressionStatementContext expression) {
                        topLevelExpressions.add(expression.expression());
                    }
                }
            }
        }

        /**
         * 按求值顺序处理赋值。复合赋值先登记左值读取，顶层赋值另存历史位置供结果回溯。
         *
         * @param ctx 当前表达式节点
         * @return 已处理赋值时返回 null，其他表达式交给默认访问器
         */
        @Override
        public Void visitExpression(QLParser.ExpressionContext ctx) {
            if (ctx.leftHandSide() == null || ctx.assignOperator() == null
                    || ctx.expression() == null) {
                return super.visitExpression(ctx);
            }

            QLParser.LeftHandSideContext left = ctx.leftHandSide();
            QLParser.ExpressionContext right = ctx.expression();
            String operator = ctx.assignOperator().getText();
            boolean plainAssignment = "=".equals(operator);
            if (!plainAssignment) {
                visitLeftHandSideRead(left);
            }
            right.accept(this);

            if (left.pathPart().isEmpty() && left.LPAREN() == null) {
                String name = left.varId().getText();
                int position = left.getStart().getStartIndex();
                addLocal(name, position);
                visibleScopes.peek().add(name);

                if (isTopLevelAssignment(ctx)) {
                    topLevelAssignments.add(name);
                    localAssignments.put(name, plainAssignment
                            ? normalize(right)
                            : effectiveCompoundExpression(left, operator, right));
                    assignmentHistory.computeIfAbsent(name, ignored -> new ArrayList<>())
                            .add(new AssignmentExpression(
                                    plainAssignment ? right : null, position));
                    if ("_result".equals(name)) {
                        explicitResult = true;
                        resultExpression = plainAssignment ? right : null;
                        resultAssignmentPosition = position;
                    }
                }
            } else if (plainAssignment) {
                visitPathExpressions(left.pathPart());
            }
            return null;
        }

        /**
         * 对普通变量记录读取路径，函数调用只检查实参和后续路径中的表达式。
         *
         * @param ctx 当前基础表达式
         * @return 变量和函数节点处理后返回 null，其余沿用默认遍历结果
         */
        @Override
        public Void visitPrimary(QLParser.PrimaryContext ctx) {
            if (!(ctx.primaryNoFixPathable() instanceof QLParser.VarIdExprContext)) {
                return super.visitPrimary(ctx);
            }

            QLParser.VarIdExprContext var = (QLParser.VarIdExprContext) ctx.primaryNoFixPathable();
            if (var.LPAREN() != null) {
                if (var.argumentList() != null) {
                    var.argumentList().accept(this);
                }
                visitPathExpressions(ctx.pathPart());
                return null;
            }

            recordRead(var.varId().getText(), ctx.pathPart());
            return null;
        }

        /**
         * 分析复合赋值左侧隐含的读取，函数式左值仅遍历实参和路径。
         *
         * @param left 赋值左侧语法节点
         */
        private void visitLeftHandSideRead(QLParser.LeftHandSideContext left) {
            if (left.LPAREN() != null) {
                if (left.argumentList() != null) {
                    left.argumentList().accept(this);
                }
                visitPathExpressions(left.pathPart());
                return;
            }
            recordRead(left.varId().getText(), left.pathPart());
        }

        /**
         * 拼接可静态确定的字段路径。遇到动态索引时保留已知前缀，记录诊断并继续分析索引依赖。
         *
         * @param root 起始标识符
         * @param pathParts 依次访问的属性、下标或方法路径
         */
        private void recordRead(String root, List<QLParser.PathPartContext> pathParts) {
            StringBuilder path = new StringBuilder(root);
            int unresolvedPathIndex = -1;
            for (int i = 0; i < pathParts.size(); i++) {
                QLParser.PathPartContext part = pathParts.get(i);
                if (part instanceof QLParser.FieldAccessContext) {
                    path.append('.').append(fieldName(
                            ((QLParser.FieldAccessContext) part).fieldId()));
                } else if (part instanceof QLParser.OptionalFieldAccessContext) {
                    path.append('.').append(fieldName(
                            ((QLParser.OptionalFieldAccessContext) part).fieldId()));
                } else if (part instanceof QLParser.SpreadFieldAccessContext) {
                    path.append('.').append(fieldName(
                            ((QLParser.SpreadFieldAccessContext) part).fieldId()));
                } else if (part instanceof QLParser.IndexExprContext) {
                    QLParser.IndexExprContext index = (QLParser.IndexExprContext) part;
                    String normalizedIndex = staticIndex(index.indexValueExpr());
                    if (normalizedIndex == null) {
                        unresolvedPathIndex = i;
                        addOpenShapeDiagnostic(path.toString(),
                                "动态索引无法静态确定完整属性路径");
                        break;
                    }
                    path.append('[').append(normalizedIndex).append(']');
                } else {
                    unresolvedPathIndex = i;
                    break;
                }
            }

            if (!isVisible(root)) {
                reads.add(new ReadCandidate(root, path.toString()));
            }
            if (unresolvedPathIndex >= 0) {
                visitPathExpressions(pathParts.subList(unresolvedPathIndex, pathParts.size()));
            }
        }

        /**
         * 先分析初始化表达式再登记局部变量，保留声明前对外部字段的读取。
         *
         * @param ctx 局部变量声明节点
         * @return 完成符号登记后返回 null
         */
        @Override
        public Void visitLocalVariableDeclaration(QLParser.LocalVariableDeclarationContext ctx) {
            for (QLParser.VariableDeclaratorContext item
                    : ctx.variableDeclaratorList().variableDeclarator()) {
                if (item.variableInitializer() != null) {
                    item.variableInitializer().accept(this);
                }
                String name = item.variableDeclaratorId().varId().getText();
                addLocal(name, item.variableDeclaratorId().getStart().getStartIndex());
                visibleScopes.peek().add(name);
            }
            return null;
        }

        /**
         * 在外层读取集合表达式，仅在循环体作用域登记迭代变量。
         *
         * @param ctx 遍历语句节点
         * @return 退出循环作用域后返回 null
         */
        @Override
        public Void visitForEachStatement(QLParser.ForEachStatementContext ctx) {
            ctx.expression().accept(this);
            visibleScopes.push(new LinkedHashSet<>());
            try {
                String name = ctx.varId().getText();
                addLocal(name, ctx.varId().getStart().getStartIndex());
                visibleScopes.peek().add(name);
                if (ctx.blockStatements() != null) {
                    ctx.blockStatements().accept(this);
                }
            } finally {
                visibleScopes.pop();
            }
            return null;
        }

        /**
         * 为函数参数和函数体分配独立作用域，退出时恢复外部可见符号。
         *
         * @param ctx 函数声明节点
         * @return 访问完函数体后返回 null
         */
        @Override
        public Void visitFunctionStatement(QLParser.FunctionStatementContext ctx) {
            visibleScopes.push(new LinkedHashSet<>());
            try {
                if (ctx.formalOrInferredParameterList() != null) {
                    ctx.formalOrInferredParameterList().accept(this);
                }
                if (ctx.blockStatements() != null) {
                    ctx.blockStatements().accept(this);
                }
            } finally {
                visibleScopes.pop();
            }
            return null;
        }

        /**
         * 把函数形参登记为当前作用域可见的局部符号。
         *
         * @param ctx 形参声明节点
         * @return 登记完成后返回 null
         */
        @Override
        public Void visitFormalOrInferredParameter(
                QLParser.FormalOrInferredParameterContext ctx) {
            String name = ctx.varId().getText();
            addLocal(name, ctx.varId().getStart().getStartIndex());
            visibleScopes.peek().add(name);
            return null;
        }

        /**
         * 合并引擎识别的外部变量与遍历得到的读取路径，并按是否显式声明结果选择输出推断方式。
         *
         * @param outVarNames 引擎发现的外部变量名
         * @param outVarAttrs 引擎发现的外部属性路径分段
         * @return 本次脚本的完整静态分析结果
         */
        private QLScriptAnalysis toAnalysis(Set<String> outVarNames,
                                            Set<List<String>> outVarAttrs) {
            Set<String> externalRoots = new HashSet<>(outVarNames);
            for (List<String> attrs : outVarAttrs) {
                if (!attrs.isEmpty()) {
                    externalRoots.add(attrs.get(0));
                }
            }

            Set<String> directInputs = new LinkedHashSet<>();
            for (ReadCandidate read : reads) {
                if (externalRoots.contains(read.root)
                        || localSymbolPositions.containsKey(read.root)) {
                    directInputs.add(read.path);
                }
            }

            List<String> localSymbols = new ArrayList<>(localSymbolPositions.keySet());
            localSymbols.sort(Comparator.comparingInt(localSymbolPositions::get));

            List<QLScriptAnalysis.OutputField> outputs = explicitResult
                    ? explicitOutputs()
                    : effectiveAssignmentOutputs();
            return new QLScriptAnalysis(
                    new ArrayList<>(directInputs),
                    localSymbols,
                    localAssignments,
                    outputs,
                    diagnostics,
                    explicitResult);
        }

        /**
         * 从显式 _result 对象中提取字段，并按对象构造时的赋值历史回溯来源。
         *
         * @return 按对象声明顺序排列的输出，结构无法确定时记录警告并返回空列表
         */
        private List<QLScriptAnalysis.OutputField> explicitOutputs() {
            ResolvedMap resolvedMap = resolveMap(
                    resultExpression, resultAssignmentPosition, new HashSet<>());
            if (resolvedMap == null) {
                addOpenShapeDiagnostic("_result", "_result 无法静态解析为固定对象");
                return List.of();
            }
            QLParser.MapExprContext map = resolvedMap.map;
            if (map.mapEntries() == null) {
                return List.of();
            }

            List<QLScriptAnalysis.OutputField> outputs = new ArrayList<>();
            for (QLParser.MapEntryContext entry : map.mapEntries().mapEntry()) {
                outputs.add(new QLScriptAnalysis.OutputField(
                        mapKey(entry.mapKey()),
                        resolveExpressionAt(
                                entry.mapValue(),
                                resolvedMap.beforePosition,
                                new HashSet<>()),
                        null));
            }
            return outputs;
        }

        /**
         * 未显式设置 _result 时从顶层赋值推导公开输出。
         *
         * @return 按首次赋值顺序排列且保留最后表达式的字段
         */
        private List<QLScriptAnalysis.OutputField> effectiveAssignmentOutputs() {
            List<QLScriptAnalysis.OutputField> outputs = new ArrayList<>();
            for (String name : topLevelAssignments) {
                outputs.add(new QLScriptAnalysis.OutputField(
                        name, localAssignments.get(name), null));
            }
            return outputs;
        }

        /**
         * 沿此前的变量赋值追溯对象字面量，避免把之后的改写当作结果来源。
         *
         * @param expression 待解析的结果表达式
         * @param beforePosition 只查找此源码位置之前的赋值
         * @param visited 已访问的变量和赋值位置，用于防止循环
         * @return 对象节点及其形成位置，无法确定时为 null
         */
        private ResolvedMap resolveMap(QLParser.ExpressionContext expression,
                                       int beforePosition,
                                       Set<String> visited) {
            if (expression == null) {
                return null;
            }
            QLParser.MapExprContext directMap = soleDescendant(
                    expression, QLParser.MapExprContext.class);
            if (directMap != null) {
                return new ResolvedMap(directMap, beforePosition);
            }

            QLParser.VarIdExprContext directVar = soleDescendant(
                    expression, QLParser.VarIdExprContext.class);
            if (directVar == null || directVar.LPAREN() != null) {
                return null;
            }
            String name = directVar.varId().getText();
            AssignmentExpression assignment = latestAssignmentBefore(name, beforePosition);
            if (assignment == null || assignment.expression == null
                    || !visited.add(name + "@" + assignment.position)) {
                return null;
            }
            return resolveMap(assignment.expression, assignment.position, visited);
        }

        /**
         * 展开指定位置前的简单变量引用，复杂表达式保留原文本。
         *
         * @param expression 字段值表达式
         * @param beforePosition 允许引用的赋值位置上限，不含本位置
         * @param visited 已追溯的变量和位置集合
         * @return 展开后的表达式文本
         */
        private String resolveExpressionAt(RuleContext expression,
                                           int beforePosition,
                                           Set<String> visited) {
            String normalized = normalize(expression);
            if (normalized == null
                    || !normalized.matches("[A-Za-z_][A-Za-z0-9_]*")) {
                return normalized;
            }
            AssignmentExpression assignment =
                    latestAssignmentBefore(normalized, beforePosition);
            if (assignment == null || assignment.expression == null) {
                return normalized;
            }
            String key = normalized + "@" + assignment.position;
            if (!visited.add(key)) {
                return normalized;
            }
            return resolveExpressionAt(
                    assignment.expression, assignment.position, visited);
        }

        /**
         * 从后向前寻找变量在当前读取点之前的最近一次顶层赋值。
         *
         * @param name 局部变量名
         * @param beforePosition 读取点的源码偏移
         * @return 最近的历史记录，未找到时为 null
         */
        private AssignmentExpression latestAssignmentBefore(String name, int beforePosition) {
            List<AssignmentExpression> assignments = assignmentHistory.get(name);
            if (assignments == null) {
                return null;
            }
            for (int i = assignments.size() - 1; i >= 0; i--) {
                AssignmentExpression assignment = assignments.get(i);
                if (assignment.position < beforePosition) {
                    return assignment;
                }
            }
            return null;
        }

        /**
         * 沿只有一个语法子节点的路径查找指定节点，存在分支时停止推断。
         *
         * @param <T> 希望匹配的语法节点类型
         * @param context 开始查找的语法节点
         * @param type 类型判断使用的 Class
         * @return 匹配的语法节点，无法唯一确定时为 null
         */
        private <T extends RuleContext> T soleDescendant(
                RuleContext context, Class<T> type) {
            if (type.isInstance(context)) {
                return type.cast(context);
            }
            List<RuleContext> ruleChildren = new ArrayList<>();
            for (int i = 0; i < context.getChildCount(); i++) {
                ParseTree child = context.getChild(i);
                if (child instanceof RuleContext) {
                    ruleChildren.add((RuleContext) child);
                }
            }
            if (ruleChildren.size() != 1) {
                return null;
            }
            return soleDescendant(ruleChildren.get(0), type);
        }

        /**
         * 只保留局部符号第一次出现的位置，供最终排序。
         *
         * @param name 符号名
         * @param position 声明或赋值的源码偏移
         */
        private void addLocal(String name, int position) {
            localSymbolPositions.putIfAbsent(name, position);
        }

        /**
         * 从当前作用域向外检查变量是否已声明。
         *
         * @param name 变量标识符
         * @return 任一有效作用域已包含该符号时为 true
         */
        private boolean isVisible(String name) {
            for (Set<String> scope : visibleScopes) {
                if (scope.contains(name)) {
                    return true;
                }
            }
            return false;
        }

        /**
         * 根据表达式节点身份判断赋值是否直接位于脚本顶层。
         *
         * @param context 待检查的表达式
         * @return 属于根级表达式语句时为 true
         */
        private boolean isTopLevelAssignment(QLParser.ExpressionContext context) {
            return topLevelExpressions.contains(context);
        }

        /**
         * 逐段访问路径内部可能引用其他输入的表达式。
         *
         * @param parts 尚需检查的路径片段
         */
        private void visitPathExpressions(List<QLParser.PathPartContext> parts) {
            for (QLParser.PathPartContext part : parts) {
                visitPathExpression(part);
            }
        }

        /**
         * 继续遍历下标表达式和普通、可选或展开方法调用中的实参。
         *
         * @param part 单个路径片段
         */
        private void visitPathExpression(QLParser.PathPartContext part) {
            if (part instanceof QLParser.IndexExprContext) {
                ((QLParser.IndexExprContext) part).indexValueExpr().accept(this);
            } else if (part instanceof QLParser.MethodInvokeContext) {
                QLParser.ArgumentListContext args =
                        ((QLParser.MethodInvokeContext) part).argumentList();
                if (args != null) {
                    args.accept(this);
                }
            } else if (part instanceof QLParser.OptionalMethodInvokeContext) {
                QLParser.ArgumentListContext args =
                        ((QLParser.OptionalMethodInvokeContext) part).argumentList();
                if (args != null) {
                    args.accept(this);
                }
            } else if (part instanceof QLParser.SpreadMethodInvokeContext) {
                QLParser.ArgumentListContext args =
                        ((QLParser.SpreadMethodInvokeContext) part).argumentList();
                if (args != null) {
                    args.accept(this);
                }
            }
        }

        /**
         * 为不能静态确定完整结构的路径追加一次警告。
         *
         * @param path 不确定的属性路径或输出名
         * @param message 无法继续推断的原因
         */
        private void addOpenShapeDiagnostic(String path, String message) {
            String key = "OBJECT_SHAPE_INCOMPLETE|" + path;
            if (diagnosticKeys.add(key)) {
                diagnostics.add(new QLScriptAnalysis.Diagnostic(
                        "OBJECT_SHAPE_INCOMPLETE", "WARNING", path, message));
            }
        }

        /**
         * 识别固定整数或带引号的单个索引，动态索引交给后续依赖分析。
         *
         * @param index 下标表达式
         * @return 可原样附在路径中的下标文本，动态或复合索引返回 null
         */
        private static String staticIndex(QLParser.IndexValueExprContext index) {
            if (!(index instanceof QLParser.SingleIndexContext)) {
                return null;
            }
            String text = ((QLParser.SingleIndexContext) index).expression().getText();
            if (text.matches("-?\\d+")
                    || (text.length() >= 2
                    && ((text.startsWith("\"") && text.endsWith("\""))
                    || (text.startsWith("'") && text.endsWith("'"))))) {
                return text;
            }
            return null;
        }

        /**
         * 从属性访问节点还原字段名。
         *
         * @param field 属性名语法节点
         * @return 移除成对引号后的名称
         */
        private static String fieldName(QLParser.FieldIdContext field) {
            return unquote(field.getText());
        }

        /**
         * 从显式结果对象中提取公开字段名。
         *
         * @param key 映射键语法节点
         * @return 还原转义后的键名
         */
        private static String mapKey(QLParser.MapKeyContext key) {
            return unquote(key.getText());
        }

        /**
         * 去除匹配的单引号或双引号并还原引号、反斜杠转义。
         *
         * @param text 语法节点文本
         * @return 去掉引号的原始名称，未匹配时保留原文
         */
        private static String unquote(String text) {
            if (text != null && text.length() >= 2) {
                char first = text.charAt(0);
                char last = text.charAt(text.length() - 1);
                if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
                    return text.substring(1, text.length() - 1)
                            .replace("\\\"", "\"")
                            .replace("\\'", "'")
                            .replace("\\\\", "\\");
                }
            }
            return text;
        }

        /**
         * 获取分析器比较和展示使用的语法节点文本。
         *
         * @param context 表达式节点
         * @return 节点拼接文本，节点缺失时为 null
         */
        private static String normalize(RuleContext context) {
            return context == null ? null : context.getText();
        }

        /**
         * 将复合赋值展开为对应二元表达式，显式保留对旧值的依赖。
         *
         * @param left 赋值目标
         * @param operator 以等号结尾的复合运算符
         * @param right 右侧表达式
         * @return 用于输出分析的等效运算文本
         */
        private static String effectiveCompoundExpression(
                QLParser.LeftHandSideContext left,
                String operator,
                QLParser.ExpressionContext right) {
            String binaryOperator = operator.substring(0, operator.length() - 1);
            return normalize(left) + binaryOperator + normalize(right);
        }
    }

    /**
     * 记录已经定位的对象字面量和构造时的源码位置，防止后续赋值改变静态推断出的来源。
     */
    private static final class ResolvedMap {

        private final QLParser.MapExprContext map;
        private final int beforePosition;

        /**
         * 保存已定位的结果映射以及继续追溯各字段时的位置边界。
         *
         * @param map 对象字面量节点
         * @param beforePosition 映射形成时的源码位置
         */
        private ResolvedMap(QLParser.MapExprContext map, int beforePosition) {
            this.map = map;
            this.beforePosition = beforePosition;
        }
    }

    /**
     * 保存变量的一次顶层赋值及源码位置。仅普通赋值保留可以递归追溯的右侧表达式。
     */
    private static final class AssignmentExpression {

        private final QLParser.ExpressionContext expression;
        private final int position;

        /**
         * 记录一次赋值，支持按脚本位置回溯变量当时的来源。
         *
         * @param expression 普通赋值右侧，复合赋值时为 null
         * @param position 赋值目标的源码偏移
         */
        private AssignmentExpression(QLParser.ExpressionContext expression, int position) {
            this.expression = expression;
            this.position = position;
        }
    }

    /**
     * 保存尚待确认的根变量与可静态定位的读取路径，汇总时与引擎外部变量清单交叉核对。
     */
    private static final class ReadCandidate {

        private final String root;
        private final String path;

        /**
         * 保存尚待结合引擎外部变量清单确认的读取。
         *
         * @param root 读取的根标识符
         * @param path 静态可确定的完整路径或前缀
         */
        private ReadCandidate(String root, String path) {
            this.root = root;
            this.path = path;
        }
    }
}
