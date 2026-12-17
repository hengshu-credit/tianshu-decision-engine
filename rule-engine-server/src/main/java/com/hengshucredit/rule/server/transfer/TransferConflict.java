package com.hengshucredit.rule.server.transfer;

/**
 * 预检发现的同编码或同身份冲突，附上已匹配的目标和可选处理方式，供用户确认导入动作。
 *
 * @param resourceKey 源资源键
 * @param resourceType 资源类型
 * @param resourceCode 来源业务编码
 * @param conflictType 冲突类型
 * @param existingResourceKey 已占用的目标资源键，未匹配时可为空
 * @param recommendedAction 建议采用的复用、覆盖、改名等动作
 * @param message 具体差异或处理说明
 */
public record TransferConflict(String resourceKey, String resourceType,
                               String resourceCode, String conflictType,
                               String existingResourceKey, String recommendedAction,
                               String message) {
}
