package com.hengshucredit.rule.model.dto;

import lombok.Data;

/** 日志和账单共用的规则版本筛选条件。默认保留全部历史记录，选择最新或固定版本时须同时指定规则。 */
@Data
public class ExecutionVersionQuery {
    /** LATEST 或 FIXED 模式必须指定的规则定义主键。 */
    private Long ruleId;
    /** ALL 查看全部版本，LATEST 取当前发布版本，FIXED 指定业务版本。 */
    private String versionMode;
    /** FIXED 模式下的正整数业务版本号。 */
    private Integer ruleVersion;
    /** 用于进一步限定执行记录的规则修订主键。 */
    private Long revisionId;
}
