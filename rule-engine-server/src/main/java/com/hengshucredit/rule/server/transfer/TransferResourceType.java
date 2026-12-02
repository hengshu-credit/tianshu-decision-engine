package com.hengshucredit.rule.server.transfer;

/** 离线包白名单；运行日志、名单数据及环境鉴权凭据不能作为迁移资源。 */
public enum TransferResourceType {
    PROJECT("rule_project", "projectCode", "projectName", "project"),
    RULE("rule_definition", "ruleCode", "ruleName", "rule"),
    VARIABLE("rule_variable", "varCode", "varLabel", "variable"),
    DATA_OBJECT("rule_data_object", "objectCode", "objectLabel", "object"),
    FUNCTION("rule_function", "funcCode", "funcName", "function"),
    DATABASE("rule_db_datasource", "datasourceCode", "datasourceName", "database"),
    SFTP("rule_sftp_datasource", "datasourceCode", "datasourceName", "sftp"),
    EXTERNAL_DATASOURCE("rule_external_datasource", "datasourceCode", "datasourceName", "datasource"),
    EXTERNAL_API("rule_external_api_config", "apiCode", "apiName", "datasource"),
    LIST_LIBRARY("rule_list_library", "listCode", "listName", "list"),
    LIST_RECORD_BATCH("rule_list_record_batch", "batchCode", "batchCode", "list"),
    MODEL("rule_model", "modelCode", "modelName", "model"),
    EXPERIMENT("rule_experiment", "experimentCode", "experimentName", "experiment"),
    FIELD_VALIDATION("rule_field_validation", "validationCode", "validationName", "validation"),
    BILLING_CONFIG("rule_billing_config", "billingCode", "billingName", "billing"),
    RULE_VERSION("rule_version_binding", "versionNo", "versionNo", "rule");

    public final String table;
    public final String codeField;
    public final String nameField;
    public final String permissionModule;

    /** 仅用于包内清单预检。绑定已有资源后按目标库中的来源和类型再次精确授权。 */
    java.util.List<String> viewPermissions(java.util.Map<String,Object> source) {
        String module = this == VARIABLE && "CONSTANT".equals(source.get("varSource")) ? "constant" : permissionModule;
        if (this == VARIABLE && !source.containsKey("varSource"))
            return java.util.List.of("variable:view", "builtin-variable:view", "constant:view", "builtin-constant:view");
        return switch (this) {
            case VARIABLE, DATA_OBJECT, FIELD_VALIDATION, FUNCTION -> java.util.List.of(module + ":view", "builtin-" + module + ":view");
            default -> java.util.List.of(module + ":view");
        };
    }

    TransferResourceType(String table, String codeField, String nameField, String permissionModule) {
        this.table = table;
        this.codeField = codeField;
        this.nameField = nameField;
        this.permissionModule = permissionModule;
    }
}
