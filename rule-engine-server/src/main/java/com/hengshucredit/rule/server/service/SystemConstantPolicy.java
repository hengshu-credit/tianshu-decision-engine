package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.model.entity.RuleVariable;

/** 以数据库中的系统身份为准，不信任草稿中的编码、来源或标记。 */
public final class SystemConstantPolicy {
    /** 仅提供静态操作，禁止外部实例化。 */
    private SystemConstantPolicy() { }

    /**
     * 在写入前读取已保存的系统常量标记，拒绝修改受保护内容。调用入口见 {@code RuleVariableService.save}。
     *
     * @param stored 已保存的值
     */
    public static void requireMutable(RuleVariable stored) {
        requireMutableFlag(stored == null ? null : stored.getSystemConstant());
    }

    /**
     * 根据可信的持久化标记判断能否执行变更。调用入口见 {@code requireMutable}。
     *
     * @param systemConstant 是否系统常量
     * @throws IllegalArgumentException 系统常量只读，不允许修改、停用、删除或恢复版本
     */
    public static void requireMutableFlag(Boolean systemConstant) {
        if (Boolean.TRUE.equals(systemConstant)) {
            throw new IllegalArgumentException("系统常量只读，不允许修改、停用、删除或恢复版本");
        }
    }
}
