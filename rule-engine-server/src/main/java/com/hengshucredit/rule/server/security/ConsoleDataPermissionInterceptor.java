package com.hengshucredit.rule.server.security;

import com.baomidou.mybatisplus.extension.plugins.inner.DataPermissionInterceptor;
import net.sf.jsqlparser.statement.update.Update;
import net.sf.jsqlparser.statement.delete.Delete;

/** 对 UPDATE 和 DELETE 同时执行项目范围及操作权限检查，避免将其他项目的编辑资格用于当前记录。 */
public class ConsoleDataPermissionInterceptor extends DataPermissionInterceptor {
    private final ConsoleDataPermissionHandler policy;
    /**
     * 共享行级授权策略并注册到数据权限拦截器。
     *
     * @param policy 业务表权限条件生成器
     */
    public ConsoleDataPermissionInterceptor(ConsoleDataPermissionHandler policy) { super(policy); this.policy = policy; }
    /**
     * 在写入语义下为更新语句附加资源与项目权限条件，完成后恢复外层状态。
     *
     * @param statement 待改写的 SQL 语法树
     * @param index 语句在批次中的位置
     * @param sql 原 SQL 文本
     * @param context MyBatis 传入的语句解析上下文
     */
    @Override protected void processUpdate(Update statement, int index, String sql, Object context) {
        policy.forMutation(() -> { super.processUpdate(statement, index, sql, context); return null; });
    }
    /**
     * 在写入语义下为删除语句附加目标行限制，防止跨项目删除。
     *
     * @param statement 待改写的 SQL 语法树
     * @param index 语句在批次中的位置
     * @param sql 原 SQL 文本
     * @param context MyBatis 传入的语句解析上下文
     */
    @Override protected void processDelete(Delete statement, int index, String sql, Object context) {
        policy.forMutation(() -> { super.processDelete(statement, index, sql, context); return null; });
    }
}
