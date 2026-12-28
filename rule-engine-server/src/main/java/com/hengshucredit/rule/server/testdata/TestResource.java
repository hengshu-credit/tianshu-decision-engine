package com.hengshucredit.rule.server.testdata;

/** 仅使用固定的资源表与归属字段构建用例目录查询。 */
public enum TestResource {
    RULE("rule_definition","rule_name","rule_code","rule_api_doc_scenario","definition_id","RULE"),
    VARIABLE("rule_variable","var_label","var_code","rule_variable_test_case","variable_id","VARIABLE"),
    MODEL("rule_model","model_name","model_code","rule_model_test_case","model_id","MODEL"),
    FUNCTION("rule_function","func_name","func_code",null,null,"FUNCTION"),
    API("rule_external_api_config","api_name","api_code","rule_api_test_case","api_id","EXTERNAL_API");
    final String table, label, code, cases, owner, accessType;
    static final String TESTABLE_VARIABLE = "r.system_constant=0 AND r.var_source IN ('INPUT','API','DB','SFTP','LIST','DERIVED')";

    /**
     * 资源选择与用例目录共用权限标志、用例编码及规则版本列，避免将资源编码误作场景编码。
     *
     * @param expanded 是否已关联固定用例表
     * @return 以 r 为资源、c 为用例的查询列
     */
    String catalogColumns(boolean expanded) {
        return "," + (this == VARIABLE || this == FUNCTION ? "r.built_in" : "NULL") + " AS builtIn,"
                + (this == VARIABLE ? "r.var_source" : "NULL") + " AS varSource,"
                + (this == VARIABLE ? "r.system_constant" : "NULL") + " AS systemConstant,"
                + (this == RULE ? "r.published_version" : "NULL") + " AS publishedVersion,"
                + (this == RULE ? "r.current_version" : "NULL") + " AS currentVersion,"
                + (expanded && this != RULE ? "c.case_code" : "NULL") + " AS caseCode";
    }

    /**
     * 声明业务资源与独立测试用例的表及授权关系。
     *
     * @param table 资源主表
     * @param label 资源展示名列
     * @param code 资源编码列
     * @param cases 独立用例表，原配置保存时为空
     * @param owner 用例表中的所属资源列
     * @param accessType 检查资源权限时使用的类型码
     */
    TestResource(String table, String label, String code, String cases, String owner, String accessType) {
        this.table = table; this.label = label; this.code = code; this.cases = cases;
        this.owner = owner; this.accessType = accessType;
    }
}
