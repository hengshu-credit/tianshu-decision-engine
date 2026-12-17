package com.hengshucredit.rule.model.dto;

import lombok.Data;

/** 规则分页查询条件。关键字匹配编码或名称，项目可用规则列表还会计入该项目关联的全局规则。 */
@Data
public class RuleQueryDTO {

    /** 查询页码，从 1 开始。 */
    private Integer pageNum = 1;
    /** 每页返回记录数，默认 20。 */
    private Integer pageSize = 20;
    /** 规则自身所属的项目主键，用于等值筛选。 */
    private Long projectId;
    /** 按设计器类型精确筛选。 */
    private String modelType;
    /** 在规则名称和规则编码中模糊匹配的文本。 */
    private String keyword;
    /** 按项目名称模糊匹配。 */
    private String projectName;
    /** 按 GLOBAL 或 PROJECT 限定规则作用域。 */
    private String scope;
    /** 按规则定义的当前状态精确筛选。 */
    private String status;
    /** 按规则原始编码模糊匹配。 */
    private String ruleCode;
    /** 按规则名称模糊匹配。 */
    private String ruleName;
    /** 按所属项目编码模糊匹配。 */
    private String projectCode;
    /** 精确匹配当前已发布的版本号。 */
    private String publishedVersion;
    /** 创建日期下限，yyyy-MM-dd，当日零时起。 */
    private String createBeginTime;
    /** 创建日期上限，yyyy-MM-dd，含当日最后一秒。 */
    private String createEndTime;
    /** 更新日期下限，yyyy-MM-dd，当日零时起。 */
    private String updateBeginTime;
    /** 更新日期上限，yyyy-MM-dd，含当日最后一秒。 */
    private String updateEndTime;

    /** 保留的兼容标记，当前查询按 scope 筛选全局或项目规则。 */
    private Boolean globalOnly;

    /**
     * 为分页查询选择有效的起始页。
     *
     * @return 请求中的正整数页码，未指定或非正数时返回 1
     */
    public int getPageNumOrDefault() {
        return pageNum != null && pageNum > 0 ? pageNum : 1;
    }

    /**
     * 为分页查询选择有效的每页条数。
     *
     * @return 请求中的正整数条数，未指定或非正数时返回 20
     */
    public int getPageSizeOrDefault() {
        return pageSize != null && pageSize > 0 ? pageSize : 20;
    }
}