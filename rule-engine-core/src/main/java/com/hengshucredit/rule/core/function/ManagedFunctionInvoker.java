package com.hengshucredit.rule.core.function;

import com.alibaba.qlexpress4.Express4Runner;
import com.alibaba.qlexpress4.runtime.Parameters;
import com.alibaba.qlexpress4.runtime.Value;
import com.hengshucredit.rule.core.engine.RuntimeContextBridge;

/** 受管原生函数使用当前制品的 ID 绑定；不借用同名内置或当前环境函数。 */
public final class ManagedFunctionInvoker {
    public static final String NAME = "invokeFunctionById";
    /**
     * 限制实例化，受管方法按资源主键在请求内分发。
     */
    private ManagedFunctionInvoker() { }

    /**
     * 统一生成冻结函数的查找键，避免将同名实现混用。
     *
     * @param id 正数函数主键
     * @return 带 FUNCTION 前缀的绑定键
     */
    public static String bindingKey(Long id) {
        if (id == null || id <= 0) throw new IllegalArgumentException("函数引用 ID 必须为正整数");
        return "FUNCTION:" + id;
    }

    /**
     * 注册按 ID 调用的脚本入口。首项必须是十进制 ID 文本，其余实参原序交给当前请求已绑定的函数。
     *
     * @param runner 目标 QLExpress 运行器
     */
    public static void register(Express4Runner runner) {
        runner.addFunction(NAME, (context, parameters) -> {
            Object value = parameters.size() == 0 ? null : parameters.getValue(0);
            if (!(value instanceof String id) || !id.matches("[1-9][0-9]*"))
                throw new IllegalArgumentException("受管函数调用缺少明确的 ID");
            String key;
            try { key = bindingKey(Long.valueOf(id)); }
            catch (NumberFormatException error) { throw new IllegalArgumentException("函数引用 ID 超出范围", error); }
            var target = RuntimeContextBridge.currentContext().function(key);
            if (target == null) throw new IllegalStateException("当前规则制品未绑定函数 ID=" + id);
            Parameters arguments = new Parameters() {
                /**
                 * 从目标函数视角读取实参，跳过脚本调用中的首个函数 ID。
                 *
                 * @param index 从零开始的业务参数下标
                 * @return 引擎原始参数值，越界时为 null
                 */
                @Override public Value get(int index) { return index < 0 || index >= size() ? null : parameters.get(index + 1); }
                /**
                 * 从参数总数中扣除函数 ID。
                 *
                 * @return 实际传给目标方法的业务参数个数
                 */
                @Override public int size() { return parameters.size() - 1; }
            };
            return target.call(context, arguments);
        });
    }
}
