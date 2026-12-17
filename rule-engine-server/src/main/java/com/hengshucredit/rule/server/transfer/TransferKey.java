package com.hengshucredit.rule.server.transfer;

/**
 * 迁移包中用于区分来源资源的身份。跨环境写入时必须另行解析目标主键。
 *
 * @param type 源端资源类别
 * @param id 对应类别下的正数源主键
 */
public record TransferKey(TransferResourceType type, long id) {
    /**
     * 以资源类别和正数主键确定包内唯一身份。
     *
     * @param type 迁移资源类型
     * @param id 业务资源主键
     */
    public TransferKey {
        if (type == null || id <= 0) throw new IllegalArgumentException("迁移资源必须包含类型和正整数 ID");
    }

    /**
     * 将资源身份序列化为迁移引用键。
     *
     * @return 以冒号分隔的类型和主键
     */
    public String value() { return type.name() + ":" + id; }

    /**
     * 校验并解析迁移键中的枚举类型与十进制主键。
     *
     * @param value 迁移键原文
     * @return 包内资源身份
     */
    public static TransferKey parse(String value) {
        if (value == null || !value.matches("[A-Z_]+:[1-9][0-9]*"))
            throw new IllegalArgumentException("迁移资源键无效: " + value);
        int split = value.indexOf(':');
        try {
            return new TransferKey(TransferResourceType.valueOf(value.substring(0, split)),
                    Long.parseLong(value.substring(split + 1)));
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException("不支持的迁移资源键: " + value, invalid);
        }
    }
}
