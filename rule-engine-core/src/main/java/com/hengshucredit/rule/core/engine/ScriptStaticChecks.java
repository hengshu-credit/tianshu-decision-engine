package com.hengshucredit.rule.core.engine;

import com.alibaba.qlexpress4.Express4Runner;
import com.alibaba.qlexpress4.aparser.QLParser;
import com.alibaba.qlexpress4.aparser.QLParserBaseVisitor;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 脚本准备时从语法树收集赋值目标，执行时用已保存的根字段集合核验常量写入限制。
 */
final class ScriptStaticChecks {
    /**
     * 限制实例化，脚本准备和执行共用静态写入检查。
     */
    private ScriptStaticChecks() { }

    /**
     * 预解析时从语法树收集显式赋值、初始化和自增自减目标，供执行阶段核对受保护字段。
     *
     * @param runner 解析脚本的运行器
     * @param script 完整 QL 脚本
     * @return 按出现顺序去重的只读根字段集合
     */
    static Set<String> assignmentRoots(Express4Runner runner, String script) {
        Set<String> roots = new LinkedHashSet<>();
        runner.parseToSyntaxTree(script).accept(new QLParserBaseVisitor<Void>() {
            /**
             * 记录赋值左侧的根变量，排除函数调用并继续访问子节点。
             *
             * @param target 语法树中的赋值目标
             * @return 继续遍历所得的访问结果，目标写入共享集合
             */
            @Override
            public Void visitLeftHandSide(QLParser.LeftHandSideContext target) {
                if (target.LPAREN() == null) roots.add(target.varId().getText());
                return super.visitLeftHandSide(target);
            }

            /**
             * 将带初始化表达式的变量声明一并纳入写入检查。
             *
             * @param declaration 变量声明节点
             * @return 继续访问声明子节点的结果
             */
            @Override
            public Void visitVariableDeclarator(QLParser.VariableDeclaratorContext declaration) {
                if (declaration.variableInitializer() != null) {
                    roots.add(declaration.variableDeclaratorId().varId().getText());
                }
                return super.visitVariableDeclarator(declaration);
            }

            /**
             * 识别直接作用在变量上的前置或后置自增自减，登记其写入目标。
             *
             * @param expression 当前基础表达式节点
             * @return 继续访问子表达式的结果
             */
            @Override
            public Void visitPrimary(QLParser.PrimaryContext expression) {
                if (expression.primaryNoFixPathable() instanceof QLParser.VarIdExprContext variable
                        && variable.LPAREN() == null
                        && (expression.prefixExpress() != null
                            && increment(expression.prefixExpress().getText())
                        || expression.suffixExpress() != null
                            && increment(expression.suffixExpress().getText()))) {
                    roots.add(variable.varId().getText());
                }
                return super.visitPrimary(expression);
            }
        });
        return Collections.unmodifiableSet(roots);
    }

    /**
     * 判断前缀或后缀操作是否会修改变量。
     *
     * @param operator 一元运算符文本
     * @return 为自增或自减时为 true
     */
    private static boolean increment(String operator) {
        return "++".equals(operator) || "--".equals(operator);
    }

    /**
     * 将预解析写入目标与当前受保护集合比较，阻止常量及引擎字段被覆盖。
     *
     * @param writes 脚本可能写入的根字段名
     * @param constants 本次执行受保护的字段名
     * @throws IllegalStateException 检测到对受保护字段的赋值
     */
    static void assertDoesNotAssignConstants(Set<String> writes, Set<String> constants) {
        if (constants.isEmpty()) return;
        for (String root : writes) {
            if (constants.contains(root)) throw new IllegalStateException("常量字段不允许赋值: " + root);
        }
    }
}
