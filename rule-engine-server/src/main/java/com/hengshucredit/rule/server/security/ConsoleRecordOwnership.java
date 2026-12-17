package com.hengshucredit.rule.server.security;

import com.hengshucredit.rule.model.entity.AccountOwnedRecord;
import org.springframework.stereotype.Component;

/** 为审计、计费和历史记录捕获稳定账户主键，避免在异步写入时按登录名推断归属。 */
@Component
public class ConsoleRecordOwnership {
    @org.springframework.beans.factory.annotation.Autowired
    @org.springframework.context.annotation.Lazy
    private ConsoleProjectAccess access;

    /**
     * 在提交异步任务前设置当前账户归属，后台无控制台上下文时保留已有值，系统迁移版本不补写。
     *
     * @param record 准备写入的审计记录，业务令牌不能自报归属
     */
    public void capture(AccountOwnedRecord record) {
        if (record == null) return;
        if (record instanceof com.hengshucredit.rule.model.entity.GovernedResourceVersion version
                && "SYSTEM_MIGRATION".equals(version.getCreateBy())) return;
        var scope = access.current();
        if (scope != null) record.setActorUserId(scope.userId());
    }

    /**
     * 读取当前控制台范围中的账户身份。
     *
     * @return 稳定账户主键，无相关身份时为空
     */
    public Long currentUserId() {
        var scope = access.current();
        return scope == null ? null : scope.userId();
    }
}
