package com.hengshucredit.rule.server.service;

import java.util.Map;

/** 两条名单写入链路共用的业务别名；缺省值、ANY 和大小写策略由调用方处理。 */
final class ListRecordAliases {
    private static final Map<String, String> ITEM_TYPES = Map.ofEntries(
            Map.entry("手机号", "MOBILE"), Map.entry("手机", "MOBILE"),
            Map.entry("身份证", "ID_CARD"), Map.entry("地址", "ADDRESS"),
            Map.entry("设备号", "DEVICE"), Map.entry("设备", "DEVICE"),
            Map.entry("姓名", "NAME"), Map.entry("银行卡", "BANK_CARD"),
            Map.entry("邮箱", "EMAIL"), Map.entry("邮件", "EMAIL"),
            Map.entry("其他", "OTHER"));
    private static final Map<String, String> OPERATIONS = Map.of(
            "新增", "ADD", "添加", "ADD", "修改", "UPDATE",
            "更新", "UPDATE", "删除", "DELETE", "停用", "DELETE");

    /** 仅提供静态操作，禁止外部实例化。 */
    private ListRecordAliases() { }

    /**
     * 统一历史名单条目类型的表示。调用入口见 {@code RuleListChangeBatchService.normalizeItemType}。
     *
     * @param value 待处理的原值
     * @return 条目类型
     */
    static String itemType(String value) {
        return ITEM_TYPES.get(value);
    }

    /**
     * 解析历史记录中的名单操作名称。调用入口见 {@code RuleListChangeBatchService.normalizeOperation}。
     *
     * @param value 待处理的原值
     * @return 历史记录中的名单操作名称
     */
    static String operation(String value) {
        return OPERATIONS.get(value);
    }
}
