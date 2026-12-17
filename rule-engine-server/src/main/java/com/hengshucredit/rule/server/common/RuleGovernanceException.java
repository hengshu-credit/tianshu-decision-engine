package com.hengshucredit.rule.server.common;

import com.hengshucredit.rule.model.dto.RuleValidationIssue;

import java.util.Collections;
import java.util.List;

/** 规则审批与发布异常，携带独立治理编码和可定位到具体配置的校验问题。 */
public final class RuleGovernanceException extends RuntimeException {
    private final int httpStatus;
    private final String code;
    private final List<RuleValidationIssue> issues;

    /**
     * 保存请求级错误和治理分类，复制问题列表以免调用方修改。
     *
     * @param httpStatus 建议返回的 HTTP 状态
     * @param code 治理业务错误码
     * @param message 本次错误说明
     * @param issues 具体校验问题，null 视为空列表
     */
    public RuleGovernanceException(int httpStatus, String code, String message,
                                   List<RuleValidationIssue> issues) {
        super(message);
        this.httpStatus = httpStatus;
        this.code = code;
        this.issues = issues == null
                ? Collections.emptyList() : List.copyOf(issues);
    }

    /**
     * 获取治理响应应采用的 HTTP 状态。
     *
     * @return 创建异常时指定的状态码
     */
    public int getHttpStatus() {
        return httpStatus;
    }

    /**
     * 读取供页面区分治理失败原因的标识。
     *
     * @return 治理错误码
     */
    public String getCode() {
        return code;
    }

    /**
     * 提供可定位的校验诊断。
     *
     * @return 只读问题列表，未提供问题时为空列表
     */
    public List<RuleValidationIssue> getIssues() {
        return issues;
    }
}
