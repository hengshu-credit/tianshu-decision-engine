package com.hengshucredit.rule.server.service;

/** 描述违反约束的字段、关联校验规则和失败原因。 */
public class FieldValidationViolation {
    private final String field;
    private final Long validationId;
    private final String validationCode;
    private final String validationName;
    private final String message;

    /**
     * 初始化字段校验问题的运行参数。
     *
     * @param field 当前处理的字段
     * @param validationId 校验主键
     * @param validationCode 校验编码
     * @param validationName 校验名称
     * @param message 返回或记录的提示信息
     */
    public FieldValidationViolation(String field, Long validationId, String validationCode,
                                    String validationName, String message) {
        this.field = field;
        this.validationId = validationId;
        this.validationCode = validationCode;
        this.validationName = validationName;
        this.message = message;
    }

    /**
     * 读取字段。
     *
     * @return 当前处理的字段
     */
    public String getField() { return field; }
    /**
     * 读取校验主键。
     *
     * @return 校验主键
     */
    public Long getValidationId() { return validationId; }
    /**
     * 读取校验编码。
     *
     * @return 校验编码
     */
    public String getValidationCode() { return validationCode; }
    /**
     * 读取校验名称。
     *
     * @return 校验名称
     */
    public String getValidationName() { return validationName; }
    /**
     * 读取消息。
     *
     * @return 返回或记录的提示信息
     */
    public String getMessage() { return message; }
}
