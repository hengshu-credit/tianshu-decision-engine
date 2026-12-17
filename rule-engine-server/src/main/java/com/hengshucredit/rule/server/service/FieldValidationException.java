package com.hengshucredit.rule.server.service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

/** 携带字段校验失败信息，使上层能够把错误定位到调用参数。 */
public class FieldValidationException extends RuntimeException {
    private final List<FieldValidationViolation> violations;

    /**
     * 保留失败原因和相关上下文，供调用方识别异常并决定后续处理方式。
     *
     * @param violations 违规项
     */
    public FieldValidationException(List<FieldValidationViolation> violations) {
        super(message(violations));
        this.violations = Collections.unmodifiableList(new ArrayList<>(violations));
    }

    /**
     * 读取违规项。
     *
     * @return 未通过校验的字段及原因
     */
    public List<FieldValidationViolation> getViolations() {
        return violations;
    }

    /**
     * 读取首个违规信息。
     *
     * @return 首个违规信息
     */
    public FieldValidationViolation getFirstViolation() {
        return violations.isEmpty() ? null : violations.get(0);
    }

    /**
     * 将字段校验问题整理为可展示的错误说明。
     *
     * @param violations 违规项
     * @return 消息
     */
    private static String message(List<FieldValidationViolation> violations) {
        if (violations == null || violations.isEmpty()) return "字段校验失败";
        return violations.stream().map(FieldValidationViolation::getMessage)
                .collect(Collectors.joining("；"));
    }
}
