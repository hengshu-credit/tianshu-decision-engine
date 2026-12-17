package com.hengshucredit.rule.core.compiler;

/**
 * 各类设计器与脚本执行器之间的转换契约。实现只负责从模型生成脚本和诊断，
 * 字段分析、依赖冻结和制品发布由服务端组织。新增模型时还需在 RuleCompileService 注册类型。
 */
public interface RuleCompiler {

    /**
     * 将设计器快照转换为脚本。使用受管字段的实现须覆盖本方法并把同一上下文传给子表达式，
     * 默认实现只为不需要元数据的旧编译器转发请求。
     *
     * @param modelJson 设计器序列化的模型原文，具体结构由模型类型决定
     * @param varContext 所属项目的引用、常量和函数映射，用 refType 与 ID 共同定位
     * @return 成功时含脚本及其语言，失败时尽量提供指向模型节点的路径
     */
    default CompileResult compile(String modelJson, VarContext varContext) {
        // 兼容旧调用：有 varContext 但编译器未升级时，回退到无上下文编译
        return compile(modelJson);
    }

    /**
     * 在没有项目元数据时编译。适用于独立脚本或不依赖受管引用的模型测试。
     *
     * @param modelJson 与带上下文重载相同的设计内容
     * @return 编译结果，不代表已验证项目资源
     */
    CompileResult compile(String modelJson);
}
