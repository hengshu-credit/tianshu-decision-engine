package com.hengshucredit.rule.server.example;

/**
 * 独立样例命令的分派入口，支持准备安装凭据、启动模拟供应商和准备历史测试数据，无需启动管理控制台。
 */
public final class ExampleCommands {
    /**
     * 限制实例化，样例命令统一从静态启动入口分派。
     */
    private ExampleCommands() {}
    /**
     * 识别凭据准备、模拟供应商及历史用例命令，执行失败时只记录异常类别并退出。
     *
     * @param args 应用启动参数，仅识别单个专用命令
     * @return 命中且已处理样例命令时为 true
     */
    public static boolean run(String[] args) {
        if (args.length != 1 || !java.util.Set.of("--credit-example-provision", "--credit-example-supplier", "--prepare-credit-example-history").contains(args[0])) return false;
        try {
            if (args[0].equals("--credit-example-provision")) ExampleCredentials.provision();
            else if (args[0].equals("--prepare-credit-example-history")) ExampleHistoryCases.prepare();
            else new ExampleSupplier().run();
        } catch (Exception error) {
            // Never print JDBC arguments, generated passwords or request payloads.
            System.err.println("演示服务启动失败：" + error.getClass().getSimpleName());
            System.exit(1);
        }
        return true;
    }
}
