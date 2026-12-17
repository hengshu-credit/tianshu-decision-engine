package com.hengshucredit.rule.core.engine;

import com.alibaba.qlexpress4.Express4Runner;
import com.alibaba.qlexpress4.InitOptions;

/**
 * 提供可复用的脚本解析器，并允许通过显式初始化选项创建独立的 QLExpress 运行器。
 */
public class QLExpressEngineFactory {

    private static volatile Express4Runner instance;

    /**
     * 按需创建共享运行器，供语法分析等需要复用解析器的操作使用。
     *
     * @return 启用表达式追踪的共享实例
     */
    public static Express4Runner getInstance() {
        if (instance == null) {
            synchronized (QLExpressEngineFactory.class) {
                if (instance == null) {
                    InitOptions options = InitOptions.builder()
                            .traceExpression(true)
                            .build();
                    instance = new Express4Runner(options);
                }
            }
        }
        return instance;
    }

    /**
     * 使用调用方指定的解析、安全及追踪选项创建独立运行器。
     *
     * @param options 初始化选项
     * @return 新建的 QLExpress 运行器
     */
    public static Express4Runner createRunner(InitOptions options) {
        return new Express4Runner(options);
    }
}
