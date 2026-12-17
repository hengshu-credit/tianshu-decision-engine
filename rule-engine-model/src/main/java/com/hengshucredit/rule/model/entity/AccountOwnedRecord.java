package com.hengshucredit.rule.model.entity;

/** 控制台审计事实的稳定账户归属；不能由调用方声明。 */
public interface AccountOwnedRecord {
    /**
     * 取得用于审计可见性过滤的账户归属。
     *
     * @return 稳定的控制台账户主键，未能确认归属时可为 null
     */
    Long getActorUserId();
    /**
     * 由服务端在记录写入或移交异步任务前保存账户归属。
     *
     * @param actorUserId 从可信上下文取得的控制台账户主键，不能采用客户端自报值
     */
    void setActorUserId(Long actorUserId);
}
