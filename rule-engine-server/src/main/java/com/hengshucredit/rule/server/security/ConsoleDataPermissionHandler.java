package com.hengshucredit.rule.server.security;

import com.baomidou.mybatisplus.extension.plugins.handler.MultiDataPermissionHandler;
import com.baomidou.mybatisplus.core.toolkit.SerializationUtils;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.schema.Table;
import org.springframework.stereotype.Component;
import java.util.Map;
import java.util.Set;

/** 为列表、计数、按主键读取及更新删除统一生成 SQL 访问条件。子资源沿真实父记录继承范围，审计事实额外按账户隔离。 */
@Component
public class ConsoleDataPermissionHandler implements MultiDataPermissionHandler {
    private final ConsoleProjectAccess access;
    private final ThreadLocal<Boolean> mutation = new ThreadLocal<>();
    // 治理查询包含多层 EXISTS。每次先按当前身份、读写操作和别名生成完整条件，
    // 只复用完全相同的语法解析结果。缓存内只放本进程解析器产生的字节，避免跨查询共享可变语法树。
    private final Cache<String, byte[]> governanceExpressions = Caffeine.newBuilder()
            .maximumWeight(8L * 1024 * 1024)
            .weigher((String sql, byte[] bytes) -> sql.length() * 2 + bytes.length)
            .expireAfterAccess(java.time.Duration.ofMinutes(5))
            .build();
    /**
     * 绑定控制台范围解析器，供 MyBatis 和 JDBC 复用行级授权条件。
     *
     * @param access 当前控制台项目授权上下文
     */
    public ConsoleDataPermissionHandler(ConsoleProjectAccess access) { this.access = access; }

    private static final Map<String, String> ROOT_MODULES = Map.ofEntries(
            Map.entry("rule_system_setting", "system"), Map.entry("rule_python_environment_version", "model"),
            Map.entry("rule_definition", "rule"), Map.entry("rule_variable", "variable"),
            Map.entry("rule_data_object", "object"), Map.entry("rule_data_object_field", "object"),
            Map.entry("rule_field_validation", "validation"), Map.entry("rule_model", "model"),
            Map.entry("rule_function", "function"), Map.entry("rule_list_library", "list"),
            Map.entry("rule_external_datasource", "datasource"), Map.entry("rule_db_datasource", "database"),
            Map.entry("rule_sftp_datasource", "sftp"), Map.entry("rule_billing_config", "billing"),
            Map.entry("rule_billing_policy", "billing"));
    private static final Map<String, String> RESOURCE_TABLES = Map.ofEntries(
            Map.entry("SYSTEM_SETTING", "rule_system_setting"),
            Map.entry("RULE", "rule_definition"), Map.entry("RULE_PROJECT_BINDING", "rule_definition_ref"),
            Map.entry("VARIABLE", "rule_variable"), Map.entry("CONSTANT", "rule_variable"),
            Map.entry("DATA_OBJECT", "rule_data_object"), Map.entry("DATA_OBJECT_ROOT", "rule_data_object"),
            Map.entry("DATA_FIELD", "rule_data_object_field"), Map.entry("DATA_OBJECT_FIELD", "rule_data_object_field"),
            Map.entry("FIELD_VALIDATION", "rule_field_validation"), Map.entry("MODEL", "rule_model"),
            Map.entry("MODEL_VERSION", "rule_model_version"), Map.entry("PYTHON_ENVIRONMENT", "rule_python_environment_version"),
            Map.entry("RULE_VERSION", "rule_version_binding"),
            Map.entry("FUNCTION", "rule_function"), Map.entry("LIST", "rule_list_library"),
            Map.entry("LIST_LIBRARY", "rule_list_library"), Map.entry("LIST_RECORD_BATCH", "rule_list_change_batch"),
            Map.entry("EXTERNAL_DATASOURCE", "rule_external_datasource"), Map.entry("DATASOURCE", "rule_external_datasource"),
            Map.entry("EXTERNAL_API", "rule_external_api_config"), Map.entry("API", "rule_external_api_config"),
            Map.entry("DATABASE", "rule_db_datasource"), Map.entry("DB", "rule_db_datasource"),
            Map.entry("DB_DATASOURCE", "rule_db_datasource"), Map.entry("SFTP_DATASOURCE", "rule_sftp_datasource"),
            Map.entry("SFTP", "rule_sftp_datasource"), Map.entry("BILLING_CONFIG", "rule_billing_config"),
            Map.entry("BILLING_POLICY", "rule_billing_policy"),
            Map.entry("EXPERIMENT", "rule_experiment"), Map.entry("PROJECT", "rule_project"));

    /**
     * 为受保护业务表生成访问条件，授权专用目录走受限例外。已发布依赖读取仍须满足模块和项目要求。
     *
     * @param table SQL 解析器识别的目标表及别名
     * @param where 原语句已有的过滤表达式
     * @param statementId 当前 Mapper 语句标识，用于限定例外读取
     * @return 待并入 SQL 的表达式，本表无需附加限制时为空
     */
    @Override public Expression getSqlSegment(Table table, Expression where, String statementId) {
        String name = table.getName().replace("`", "").toLowerCase(java.util.Locale.ROOT);
        if (isGrantDirectory(statementId) || (name.startsWith("console_") && !Set.of("console_operation_log", "console_security_audit_log").contains(name))
                || !(name.startsWith("rule_") || name.startsWith("govern") || name.startsWith("artifact_")
                || name.startsWith("decision_artifact") || name.equals("resource_impact_analysis") || name.equals("offline_transfer_log") || Set.of("console_operation_log", "console_security_audit_log").contains(name))) return null;
        ConsoleProjectAccess.Scope scope = access.current();
        if (scope == null) return null;
        String alias = table.getAlias() == null ? table.getFullyQualifiedName() : table.getAlias().getName();
        String predicate = predicate(scope, name, alias, 0);
        if (!Boolean.TRUE.equals(mutation.get()) && PublishedDependencyRead.applies(name, statementId)) {
            // 依赖解析仍应用所属资源的模块和项目权限。草稿、审批事件和审计历史不能走此入口。
            predicate = resourcePredicate(scope, name, alias, 0);
            if ("rule_revision".equals(name)) predicate += " AND " + alias + ".state IN ('PUBLISHED','OFFLINE') AND "
                    + alias + ".artifact_id IS NOT NULL";
        }
        if ("com.hengshucredit.rule.server.mapper.GovernedResourceMapper.linkBaselineVersion".equals(statementId)
                && "governed_resource".equals(name)) {
            Boolean previous = mutation.get(); mutation.set(false);
            try { predicate = predicate(scope, name, alias, 0); }
            finally { if (previous == null) mutation.remove(); else mutation.set(previous); }
        }
        if ("com.hengshucredit.rule.server.mapper.GovernedResourceMapper.selectProjectReferenceMetadata".equals(statementId)
                && "governed_resource".equals(name)) predicate = alias + ".resource_type = 'PROJECT' AND " + projectLabels(scope, alias + ".project_id");
        if ("com.hengshucredit.rule.server.mapper.GovernedResourceVersionMapper.selectProjectReferenceMetadata".equals(statementId)
                && "governed_resource_version".equals(name)) predicate = alias + ".resource_type = 'PROJECT' AND EXISTS (SELECT 1 FROM governed_resource sec_project_ref WHERE sec_project_ref.id = "
                + alias + ".governed_resource_id AND " + projectLabels(scope, "sec_project_ref.project_id") + ")";
        if ("rule_project".equals(name) && statementId != null && statementId.startsWith("com.hengshucredit.rule.server.mapper.ConsoleUserProjectMapper.browseOption")) {
            // 本人项目目录允许回显项目名称。只对四列选项查询生效，不能据此读取完整项目。
            String projectId = alias + ".id";
            predicate = "(" + projectLabels(scope, projectId) + " OR "
                    + projectPermission(scope, projectId, "builtin-sftp:download") + ")";
        }
        if (predicate == null) return null;
        try {
            String condition = "(" + predicate + ")";
            if (!name.startsWith("govern") || condition.length() < 1024 || condition.length() > 65536)
                return CCJSqlParserUtil.parseCondExpression(condition);
            var cached = governanceExpressions.getIfPresent(condition);
            if (cached == null) {
                var parsed = CCJSqlParserUtil.parseCondExpression(condition);
                governanceExpressions.put(condition, SerializationUtils.serialize(parsed));
                return parsed;
            }
            return java.util.Objects.requireNonNull((Expression) SerializationUtils.deserialize(cached));
        }
        catch (Exception error) { throw new IllegalStateException("无法应用控制台项目权限: " + name, error); }
    }

    /**
     * 识别只读取授权选项或确认项目存在性的固定语句。
     *
     * @param id Mapper 完整语句标识
     * @return 属于受信授权目录的指定查询时为 true
     */
    private boolean isGrantDirectory(String id) {
        return id != null && (id.equals("com.hengshucredit.rule.server.mapper.ConsoleUserProjectMapper.grantOptions")
                || id.equals("com.hengshucredit.rule.server.mapper.ConsoleUserProjectMapper.grantTargetExists"));
    }

    /**
     * 为直接 JDBC 查询应用与 MyBatis 相同的访问过滤。
     *
     * @param sql 应用内部组装的单条查询
     * @return 已追加权限条件的 SQL，无控制台上下文时保留原文
     */
    public String filterSql(String sql) {
        if (access.current() == null) return sql;
        return new com.baomidou.mybatisplus.extension.plugins.inner.DataPermissionInterceptor(this).parserSingle(sql, "console-jdbc");
    }

    /**
     * 全局历史统计需全局和全部项目的日志查看权限，项目统计仅检查对应项目。
     *
     * @param historyScope 历史统计所选的全局或项目范围
     * @param projectId 所属项目主键
     */
    public void requireHistoryScope(String historyScope, Long projectId) {
        var scope = access.current();
        if (scope == null) return;
        if ("GLOBAL".equals(historyScope)) {
            if (!scope.globalCan("log:view") || !scope.allProjectPermission("log:view")) throw new ConsoleAccessDeniedException("全局历史统计需要所有项目的日志查看权限");
        } else access.requirePermission("log:view", projectId);
    }

    /**
     * 临时启用写入权限判定，操作结束后恢复上一层上下文。
     *
     * @param <T> 回调的返回类型
     * @param operation 生成或执行写入条件的回调
     * @return 受写入权限约束的处理结果
     */
    public <T> T forMutation(java.util.function.Supplier<T> operation) {
        Boolean previous = mutation.get(); mutation.set(true);
        try { return operation.get(); }
        finally { if (previous == null) mutation.remove(); else mutation.set(previous); }
    }

    /**
     * 根据已验证的迁移动作、审批路径或当前请求授权确定实际写权限。
     *
     * @param module 业务模块权限前缀
     * @return 用于限制目标记录的模块操作编码
     */
    static String actionPermission(String module) {
        var actions = TRANSFER_ACTIONS.get();
        if (actions != null && actions.containsKey(module)) return module + ":" + actions.get(module);
        if (org.springframework.web.context.request.RequestContextHolder.getRequestAttributes() instanceof org.springframework.web.context.request.ServletRequestAttributes attrs) {
            var request = attrs.getRequest();
            if (request.getRequestURI().matches("/api/rule/governance/requests/[0-9]+/(approve|reject)")) return module + ":approve";
            Object draftAction = request.getAttribute(GOVERNANCE_ACTION + module);
            if (draftAction instanceof String action) return module + ":" + action;
            Object authorized = request.getAttribute(ConsolePermissionInterceptor.AUTHORIZED_PERMISSION);
            if (authorized instanceof String code && code.startsWith(module + ":") && !code.endsWith(":view")) return code;
        }
        return module + ":edit";
    }

    private static final String GOVERNANCE_ACTION = ConsoleDataPermissionHandler.class.getName() + ".action.";
    private static final ThreadLocal<Map<String, String>> TRANSFER_ACTIONS = new ThreadLocal<>();

    /**
     * 在迁移事务中独立记录已授权的资源动作，支持没有 HTTP 请求的任务，完成后恢复外层状态。
     *
     * @param <T> 迁移结果类型
     * @param operation 需要按资源切换授权动作的事务操作
     * @return 迁移回调的结果
     */
    public static <T> T withTransferActions(java.util.function.Supplier<T> operation) {
        var previous = TRANSFER_ACTIONS.get();
        TRANSFER_ACTIONS.set(new java.util.HashMap<>());
        try { return operation.get(); }
        finally { if (previous == null) TRANSFER_ACTIONS.remove(); else TRANSFER_ACTIONS.set(previous); }
    }

    /** 进入下一条迁移资源前清除前一资源登记的权限动作，避免跨资源复用。 */
    public static void beginTransferResource() {
        var actions = TRANSFER_ACTIONS.get();
        if (actions != null) actions.clear();
    }

    /**
     * 将已通过检查的草稿动作保存在当前迁移上下文或 HTTP 请求上。
     *
     * @param module 业务模块权限前缀
     * @param action 目标资源已授权的写入操作编码
     */
    static void authorizeDraftAction(String module, String action) {
        if (TRANSFER_ACTIONS.get() != null) {
            TRANSFER_ACTIONS.get().put(module, action);
            return;
        }
        if (org.springframework.web.context.request.RequestContextHolder.getRequestAttributes() instanceof org.springframework.web.context.request.ServletRequestAttributes attrs) {
            attrs.getRequest().setAttribute(GOVERNANCE_ACTION + module, action);
        }
    }

    /**
     * 把受支持的业务资源类型解析为固定表名，未登记的类型拒绝处理。
     *
     * @param type 治理资源类型
     * @return 用于后续授权查询的资源表名
     */
    public static String resourceTable(String type) {
        String table = RESOURCE_TABLES.get(type);
        if (table == null) throw new IllegalArgumentException("不支持的资源类型: " + type);
        return table;
    }

    /**
     * 为 JDBC 统计与资源定位生成与 MyBatis 一致的权限条件。表名和别名仅可由代码提供。
     *
     * @param table 受控业务表名
     * @param alias 关联查询中的表别名
     * @return 可放入 WHERE 的表达式，无控制台范围时返回恒真条件
     */
    public String predicate(String table, String alias) {
        var scope = access.current();
        return scope == null ? "1 = 1" : java.util.Objects.requireNonNullElse(predicate(scope, table, alias, 0), "1 = 1");
    }

    /**
     * 合并目标资源权限与独立账户归属条件，跨账户权限不绕过模块或项目限制。
     *
     * @param scope 本次请求已解析的账户及项目授权
     * @param table 受控业务表名
     * @param a 当前表的 SQL 别名
     * @param depth 递归关联深度，用于区分子查询别名
     * @return 两者的交集，未要求附加约束时可为空
     */
    public String predicate(ConsoleProjectAccess.Scope scope, String table, String a, int depth) {
        String resource = resourcePredicate(scope, table, a, depth);
        String owner = recordOwner(scope, table, a);
        return owner == null ? resource : resource == null ? owner : "(" + resource + ") AND (" + owner + ")";
    }

    /**
     * 对日志、申请、历史版本和间接依赖记录按账户主键隔离，必要时回查所属修订或申请。
     *
     * @param scope 本次请求已解析的账户及项目授权
     * @param table 受控业务表名
     * @param a 当前表的 SQL 别名
     * @return 账户归属条件，已获跨记录权限或无需隔离时为空
     */
    private String recordOwner(ConsoleProjectAccess.Scope scope, String table, String a) {
        if (scope.globalCan("account:cross-record-view")) return null;
        String user = scope.userId() == null ? "NULL" : String.valueOf(scope.userId());
        if (Set.of("console_operation_log", "console_security_audit_log").contains(table)) return a + ".user_id = " + user;
        if ("governed_resource_version".equals(table)) return "(" + a + ".actor_user_id = " + user
                + " OR EXISTS (SELECT 1 FROM governance_approval_request sec_owner_request WHERE sec_owner_request.id = "
                + a + ".approval_request_id AND sec_owner_request.actor_user_id = " + user + "))";
        if (Set.of("rule_execution_log", "rule_execution_log_current", "rule_runtime_call_log", "rule_billing_record",
                "rule_experiment_execution_log", "rule_list_record_log", "offline_transfer_log", "governance_approval_request",
                "rule_definition_version", "rule_model_version", "rule_function_version", "rule_experiment_version",
                "rule_revision", "rule_auth_access_log", "rule_billing_summary").contains(table)) return a + ".actor_user_id = " + user;
        if ("rule_version_binding".equals(table)) return "EXISTS (SELECT 1 FROM rule_definition_version sec_owner_snapshot WHERE sec_owner_snapshot.id = " + a + ".snapshot_id AND sec_owner_snapshot.actor_user_id = " + user + ")";
        if ("rule_list_change_batch".equals(table)) return "EXISTS (SELECT 1 FROM governance_approval_request sec_owner_batch WHERE sec_owner_batch.id = " + a + ".approval_request_id AND sec_owner_batch.actor_user_id = " + user + ")";
        if (Set.of("rule_lifecycle_event", "rule_regression_evidence").contains(table)) {
            return "EXISTS (SELECT 1 FROM rule_revision sec_owner_revision WHERE sec_owner_revision.id = " + a
                    + ".revision_id AND sec_owner_revision.actor_user_id = " + user + ")";
        }
        return null;
    }

    /**
     * 按真实表类型选择模块、项目、父资源或专门的日志和治理权限条件。
     *
     * @param scope 本次请求已解析的账户及项目授权
     * @param table 受控业务表名
     * @param a 当前表的 SQL 别名
     * @param depth 递归关联深度，用于区分子查询别名
     * @return 可见资源行的 SQL 范围表达式
     */
    private String resourcePredicate(ConsoleProjectAccess.Scope scope, String table, String a, int depth) {
        if (table.startsWith("rule_ledger_")) return ledgerPredicate(scope, table, a, depth);
        if ("rule_system_setting".equals(table)) return scope.globalCan(Boolean.TRUE.equals(mutation.get()) ? actionPermission("system") : "system:view") ? "1 = 1" : "1 = 0";
        if ("rule_data_object_field".equals(table)) {
            String parent = child(scope, a, "object_id", "rule_data_object", depth);
            return "((" + a + ".object_id > 0 AND " + parent + ") OR ((" + a + ".object_id IS NULL OR "
                    + a + ".object_id=0) AND " + moduleScope(scope,a,"object") + "))";
        }
        var modules = BuiltinPermissionCatalog.baseModules(table);
        if (!modules.isEmpty()) {
            String origin = "(" + BuiltinPermissionCatalog.originSql(table,a) + ")";
            String allowed = modules.stream().map(base -> {
                String business = moduleScope(scope,a,base);
                String builtin = moduleScope(scope,a,"builtin-" + base);
                // 来源未知的旧全局记录要求两组权限，避免把既有业务配置误判为内置。
                return "(" + BuiltinPermissionCatalog.typeCondition(base,a) + " AND ((" + origin + "=0 AND "
                        + business + ") OR (" + origin + "=1 AND " + builtin + ") OR (" + origin
                        + " IS NULL AND " + business + " AND " + builtin + ")))";
            }).collect(java.util.stream.Collectors.joining(" OR "));
            return "(" + allowed + ")" + (Boolean.TRUE.equals(mutation.get()) && "rule_variable".equals(table)
                    ? " AND " + a + ".system_constant=0" : "");
        }
        String module = ROOT_MODULES.get(table);
        if (module != null) {
            String global = scope.globalCan(module + ":view") ? a + ".scope = 'GLOBAL'" : "1 = 0";
            String own = "(" + global + " OR (" + a + ".scope = 'PROJECT' AND " + projectPermission(scope, a + ".project_id", module + ":view") + "))";
            if (Boolean.TRUE.equals(mutation.get())) {
                String action = actionPermission(module);
                String globalWrite = scope.globalCan(action) ? a + ".scope = 'GLOBAL'" : "1 = 0";
                own += " AND (" + globalWrite + " OR (" + a + ".scope = 'PROJECT' AND " + projectPermission(scope, a + ".project_id", action) + "))";
            }
            if ("rule_billing_policy".equals(table) && scope.can("billing:view"))
                own += " AND " + billingKind(scope, a + ".kind", a + ".project_id", a + ".auth_id");
            return own;
        }
        return switch (table) {
            case "rule_test_run" -> testRunAccess(scope, a);
            case "rule_test_result" -> child(scope, a, "run_id", "rule_test_run", depth);
            case "rule_project" -> (Boolean.TRUE.equals(mutation.get()) || projectContentRequest() ? projectPermission(scope, a + ".id", "project:view")
                    : projectLabels(scope, a + ".id")) + mutationPermission(scope, a + ".id", "project", false);
            case "rule_project_auth" -> "((" + a + ".institution_id IS NULL AND "
                    + projectPermission(scope, a + ".project_id", "project-auth:view")
                    + mutationPermission(scope, a + ".project_id", "project-auth", false) + ") OR ("
                    + a + ".institution_id IS NOT NULL AND " + institutionPermission(scope) + "))";
            case "rule_auth_institution", "rule_auth_project_grant" -> institutionPermission(scope);
            case "rule_project_auth_token" -> projectPermission(scope, a + ".project_id", "project-auth:view") + mutationPermission(scope, a + ".project_id", "project-auth", false);
            case "rule_auth_access_log" -> projectPermission(scope, a + ".project_id", "project-auth:logs");
            case "rule_definition_input_field", "rule_definition_output_field", "rule_definition_content", "rule_definition_version",
                 "rule_revision", "rule_api_doc_scenario", "rule_regression_evidence_latest", "rule_published", "rule_lifecycle_event", "rule_designer_save_operation",
                 "rule_publish_outbox", "rule_version_binding" -> child(scope, a, "definition_id", "rule_definition", depth);
            case "rule_regression_evidence" -> child(scope, a, "definition_id", "rule_definition", depth)
                    + " AND " + scopedPermission(scope, a + ".project_id", "rule:view");
            case "decision_artifact" -> "(" + (scope.globalCan(Boolean.TRUE.equals(mutation.get()) ? "rule:edit" : "rule:view")
                    ? "(" + a + ".definition_id IS NULL OR " + a + ".definition_id = 0)" : "1 = 0") + " OR " + child(scope, a, "definition_id", "rule_definition", depth) + ")";
            case "rule_definition_ref" -> project(scope, a + ".project_id", false) + " AND " + child(scope, a, "definition_id", "rule_definition", depth);
            case "rule_model_input_field", "rule_model_output_field", "rule_model_version" -> child(scope, a, "model_id", "rule_model", depth);
            case "rule_model_ref" -> project(scope, a + ".project_id", false) + " AND " + child(scope, a, "model_id", "rule_model", depth);
            case "rule_variable_option" -> child(scope, a, "variable_id", "rule_variable", depth);
            case "rule_data_object_field_option" -> child(scope, a, "field_id", "rule_data_object_field", depth);
            case "rule_function_version" -> child(scope, a, "function_id", "rule_function", depth);
            case "rule_external_api_config", "rule_external_api_trial" -> child(scope, a, "datasource_id", "rule_external_datasource", depth);
            case "rule_list_record", "rule_list_record_log", "rule_list_change_batch" -> child(scope, a, "list_id", "rule_list_library", depth);
            case "rule_list_change_item" -> child(scope, a, "batch_id", "rule_list_change_batch", depth);
            case "rule_experiment" -> scopedPermission(scope, a + ".project_id", "experiment:view") + mutationPermission(scope, a + ".project_id", "experiment", true);
            case "rule_experiment_group", "rule_experiment_version", "rule_experiment_execution_log", "rule_experiment_execution_state" -> child(scope, a, "experiment_id", "rule_experiment", depth);
            case "decision_artifact_component" -> child(scope, a, "artifact_id", "decision_artifact", depth);
            case "artifact_deployment" -> child(scope, a, "target_definition_id", "rule_definition", depth);
            case "artifact_resource_binding" -> child(scope, a, "deployment_id", "artifact_deployment", depth);
            case "governed_resource", "governance_approval_request" -> "(" + a + ".resource_type <> 'TRANSFER_PLAN' AND (" + governedModule(scope, table, a, depth)+ ") OR "
                    + a + ".resource_type = 'TRANSFER_PLAN' AND " + importPlanScope(scope,table,a) + ")";
            case "governed_resource_version" -> child(scope, a, "governed_resource_id", "governed_resource", depth);
            case "governance_approval_event", "governance_dependency_snapshot" -> child(scope, a, "request_id", "governance_approval_request", depth);
            case "resource_impact_analysis" -> resource(scope, a + ".resource_type", a + ".resource_id", depth);
            case "rule_execution_log", "rule_execution_log_current", "rule_history_root" -> executionLog(scope, a);
            case "rule_history_numeric_field" -> "EXISTS (SELECT 1 FROM rule_history_root sec_history WHERE sec_history.log_id = "
                    + a + ".log_id AND sec_history.log_create_time = " + a + ".log_create_time AND " + executionLog(scope, "sec_history") + ")";
            case "rule_execution_statistics", "rule_execution_statistics_current" -> "EXISTS (SELECT 1 FROM rule_execution_log sec_log WHERE sec_log.id = "
                    + a + ".id AND sec_log.create_time = " + a + ".create_time AND " + executionLog(scope, "sec_log") + ")";
            case "rule_set_statistics_event" -> "EXISTS (SELECT 1 FROM rule_execution_log sec_log WHERE sec_log.id = " + a
                    + ".log_id AND sec_log.create_time = " + a + ".create_time AND " + executionLog(scope, "sec_log") + ")";
            case "rule_runtime_call_log" -> "(" + Map.of("MODEL", "model:view", "DATABASE", "database:view", "DATASOURCE", "datasource:view", "LIST", "list:view")
                    .entrySet().stream().map(entry -> "(" + a + ".module_type = '" + entry.getKey() + "' AND " + logScope(scope, a, entry.getValue()) + ")").collect(java.util.stream.Collectors.joining(" OR "))
                    + " OR (" + a + ".module_type='SFTP' AND " + sftpLog(scope,a) + "))";
            case "rule_billing_record", "rule_billing_summary" -> logScope(scope, a, "billing:view");
            case "rule_execution_persistence_outbox" -> logScope(scope, a, "log:view");
            case "rule_execution_state" -> project(scope, a + ".project_id", true) + " AND " + child(scope, a, "definition_id", "rule_definition", depth);
            case "rule_application_history", "rule_trace_registry", "rule_list_action_receipt" -> scopedPermission(scope, a + ".project_id", "log:view");
            case "rule_execution_log_identity" -> "EXISTS (SELECT 1 FROM rule_execution_log sec_log WHERE sec_log.id = " + a
                    + ".log_id AND sec_log.create_time = " + a + ".log_create_time AND " + executionLog(scope, "sec_log") + ")";
            case "rule_execution_checkpoint" -> "EXISTS (SELECT 1 FROM rule_execution_state sec_state WHERE sec_state.root_trace_id = " + a + ".root_trace_id AND " + project(scope, "sec_state.project_id", true) + ")";
            // 汇总刷新为系统维护任务，不包含业务明细；响应另行去除全库计数和其他发起人身份。
            case "rule_billing_summary_task", "rule_billing_summary_lock" -> null;
            // 公共默认仅含共享映射；字段本身仍经变量/对象查询逐项授权，修改入口须有 system:edit。
            case "rule_dashboard_default" -> Boolean.TRUE.equals(mutation.get()) && !scope.globalCan("system:edit") ? "1 = 0" : null;
            case "offline_transfer_log" -> transferLog(scope, a, depth);
            case "console_operation_log" -> "(" + (scope.globalCan("system:audit") ? a + ".module = 'system' OR " : "")
                    + ledgerVisitPredicate(scope, a) + a + ".target_type IN ('CONSOLE_USER','CONSOLE_ROLE','ACCOUNT','ROLE') OR ("
                    + a + ".target_id REGEXP '^[0-9]+$' AND " + resource(scope, a + ".target_type", a + ".target_id", depth) + "))";
            case "console_security_audit_log" -> scope.globalCan("account:audit") ? null : "1 = 0";
            default -> table.startsWith("rule_") || table.startsWith("governance_") || table.startsWith("artifact_") ? "1 = 0" : null;
        };
    }

    /**
     * 将台账页面访问日志限定在可查看的文章或项目内，无具体归属的入口事件另行限制。
     *
     * @param scope 本次请求已解析的账户及项目授权
     * @param a 当前表的 SQL 别名
     * @return 用于日志查询的台账访问条件，未获台账查看权限时为空串
     */
    private String ledgerVisitPredicate(ConsoleProjectAccess.Scope scope, String a) {
        if (scope.userId() == null || !scope.can("ledger:view")) return "";
        // 首页及新建页没有文章归属。受限账号只查看自己无项目参数的入口事件。
        String entry = a + ".target_type = 'LEDGER_PAGE' AND " + a + ".target_id IS NULL";
        if (!scope.allProjectPermission("ledger:view")) {
            entry += " AND " + a + ".user_id = " + scope.userId()
                    + " AND " + a + ".page_path IN ('/ledger','/ledger/articles/new')";
        }
        String project = a + ".target_type = 'LEDGER_PROJECT' AND " + a + ".target_id REGEXP '^[0-9]+$' AND "
                + projectPermission(scope, a + ".target_id", "ledger:view");
        String article = a + ".target_type = 'LEDGER_ARTICLE' AND " + a + ".target_id REGEXP '^[0-9]+$'"
                + " AND EXISTS (SELECT 1 FROM rule_ledger_article audit_article WHERE audit_article.id = " + a + ".target_id AND ("
                + ledgerPredicate(scope, "rule_ledger_article", "audit_article", 0) + "))";
        return "(" + a + ".module = 'ledger' AND " + a + ".action = 'PAGE_VIEW' AND (("
                + entry + ") OR (" + project + ") OR (" + article + "))) OR ";
    }

    /**
     * 按全部项目或指定项目清单生成归属测试，清单为空时排除项目记录。
     *
     * @param s 当前账户的有效授权范围
     * @param column 指向项目主键的受信 SQL 列表达式
     * @param global 是否同时考虑全局作用域
     * @return 目标项目列的范围约束
     */
    private String project(ConsoleProjectAccess.Scope s, String column, boolean global) {
        String assigned = s.allProjects() ? column + " > 0" : s.projectIds().isEmpty() ? "1 = 0" : column + " IN (" + s.projectSql() + ")";
        return global && s.globalAccessible() ? "(" + column + " IS NULL OR " + column + " = 0 OR " + assigned + ")" : "(" + assigned + ")";
    }

    /**
     * 对台账文章、事件、素材和修订按团队范围授权，私有草稿和待检素材不借用审计跨账户权限。
     *
     * @param s 当前账户的有效授权范围
     * @param table 受控业务表名
     * @param a 当前表的 SQL 别名
     * @param depth 递归关联深度，用于区分子查询别名
     * @return 当前操作可访问的台账记录条件
     */
    private String ledgerPredicate(ConsoleProjectAccess.Scope s, String table, String a, int depth) {
        if (s.userId() == null) return "1 = 0";
        String permission = Boolean.TRUE.equals(mutation.get()) ? "ledger:edit" : "ledger:view";
        String own = a + ".owner_user_id = " + s.userId();
        String shared = "((" + a + ".scope = 'GLOBAL' AND " + (s.globalCan(permission) ? "1 = 1" : "1 = 0")
                + ") OR (" + a + ".scope = 'PROJECT' AND " + projectPermission(s, a + ".project_id", permission) + "))";
        String privateAccess = "(" + a + ".scope = 'PRIVATE' AND " + own + " AND " + (s.can(permission) ? "1 = 1" : "1 = 0") + ")";
        return switch (table) {
            case "rule_ledger_article" -> a + ".deleted = 0 AND ((" + privateAccess + " AND " + ledgerDraftScope(s, a, permission) + ") OR " + shared + ")";
            case "rule_ledger_asset" -> "(" + privateAccess + " OR (" + a + ".scan_status = 'CLEAN' AND " + shared + "))";
            case "rule_ledger_event" -> a + ".deleted = 0 AND " + shared;
            case "rule_ledger_revision" -> shared + " AND EXISTS (SELECT 1 FROM rule_ledger_article ledger_parent WHERE ledger_parent.id = " + a + ".article_id AND (" + ledgerPredicate(s, "rule_ledger_article", "ledger_parent", depth + 1) + "))";
            case "rule_ledger_revision_reference" -> child(s, a, "revision_id", "rule_ledger_revision", depth);
            case "rule_ledger_draft_reference" -> "EXISTS (SELECT 1 FROM rule_ledger_article ledger_draft WHERE ledger_draft.id = " + a
                    + ".article_id AND ledger_draft.deleted = 0 AND ledger_draft.draft_user_id = " + s.userId()
                    + " AND " + ledgerDraftScope(s, "ledger_draft", permission) + " AND (" + ledgerPredicate(s, "rule_ledger_article", "ledger_draft", depth + 1) + "))";
            default -> "1 = 0";
        };
    }
    /**
     * 按草稿的私有、全局或项目归属计算指定操作权限。
     *
     * @param s 当前账户的有效授权范围
     * @param a 当前表的 SQL 别名
     * @param permission 所需的完整权限编码
     * @return 草稿目标范围可见性表达式
     */
    private String ledgerDraftScope(ConsoleProjectAccess.Scope s, String a, String permission) {
        return "((" + a + ".draft_scope IS NULL OR " + a + ".draft_scope='PRIVATE') OR (" + a + ".draft_scope='GLOBAL' AND "
                + (s.globalCan(permission) ? "1 = 1" : "1 = 0") + ") OR (" + a + ".draft_scope='PROJECT' AND " + projectPermission(s, a + ".draft_project_id", permission) + "))";
    }
    /**
     * 为台账工作区检查草稿归属与当前权限，缺少账户身份时拒绝。
     *
     * @param alias 关联查询中的表别名
     * @return 仅允许查看本人合法草稿的 SQL 条件
     */
    public String ledgerDraftPredicate(String alias) {
        var scope = access.current();
        if (scope == null || scope.userId() == null) return "1 = 0";
        return "(" + alias + ".draft_user_id=" + scope.userId() + " AND " + ledgerDraftScope(scope, alias, "ledger:view") + ")";
    }

    /**
     * 通过离线迁移资源索引回查导入导出涉及的资源，避免仅按主日志判权。
     *
     * @param scope 本次请求已解析的账户及项目授权
     * @param alias 关联查询中的表别名
     * @param depth 递归关联深度，用于区分子查询别名
     * @return 符合资源归属限制的迁移记录条件
     */
    private String transferLog(ConsoleProjectAccess.Scope scope, String alias, int depth) {
        if (scope.userId() == null) return "1 = 0";
        String r = "sec_transfer";
        String allowed = "((" + r + ".resource_id > 0 AND " + resource(scope, r + ".resource_type", r + ".resource_id", depth + 1)
                + ") OR (" + r + ".resource_id = 0 AND " + resourceModule(scope, r + ".resource_type", "0") + ")"
                + (scope.globalCan("transfer:view") ? " OR " + r + ".resource_type = 'TRANSFER_LOG'" : "") + ")";
        return "EXISTS (SELECT 1 FROM offline_transfer_log_resource " + r + " WHERE " + r + ".log_id = " + alias + ".id)"
                + " AND NOT EXISTS (SELECT 1 FROM offline_transfer_log_resource " + r + " WHERE " + r + ".log_id = " + alias + ".id AND NOT " + allowed + ")";
    }

    /**
     * 按执行时记录的项目主键及账户范围限制规则日志，不能使用可变项目编码替代。
     *
     * @param scope 本次请求已解析的账户及项目授权
     * @param alias 关联查询中的表别名
     * @return 适用于执行记录的完整访问条件
     */
    private String executionLog(ConsoleProjectAccess.Scope scope, String alias) {
        String owner = recordOwner(scope, "rule_execution_log", alias);
        return (owner == null ? "" : "(" + owner + ") AND ") + "(" + projectPermission(scope, alias + ".execution_project_id", "log:view")
                + (scope.globalCan("log:view") ? " OR ((" + alias + ".execution_project_id IS NULL OR " + alias + ".execution_project_id = 0) AND ("
                + alias + ".project_code IS NULL OR " + alias + ".project_code = ''))" : "")
                + ")";
    }

    /**
     * 通过文件调用动作和请求标记区分内置与普通 SFTP，分别应用对应日志权限。
     *
     * @param scope 本次请求已解析的账户及项目授权
     * @param a 当前表的 SQL 别名
     * @return 当前账户可查看的文件调用日志条件
     */
    private String sftpLog(ConsoleProjectAccess.Scope scope, String a) {
        if (!scope.can("sftp:logs") && !scope.can("builtin-sftp:logs")) return "1=0";
        String internal = "(" + a + ".action_type='SFTP_VARIABLE_READ' AND CASE WHEN JSON_VALID(" + a
                + ".request_body) THEN COALESCE(JSON_UNQUOTE(JSON_EXTRACT(" + a + ".request_body,'$.engineSftp')),'false') ELSE 'false' END='true')";
        return "((" + internal + " AND " + logScope(scope,a,"builtin-sftp:logs")
                + ") OR (NOT " + internal + " AND " + logScope(scope,a,"sftp:logs") + "))";
    }

    /**
     * 组合项目日志访问权与满足全局权限的全局日志范围。
     *
     * @param scope 本次请求已解析的账户及项目授权
     * @param alias 关联查询中的表别名
     * @param permission 所需的完整权限编码
     * @return 当前日志类别的归属过滤表达式
     */
    private String logScope(ConsoleProjectAccess.Scope scope, String alias, String permission) {
        return "(" + projectPermission(scope, alias + ".project_id", permission)
                + (scope.globalCan(permission) ? " OR ((" + alias + ".project_id IS NULL OR " + alias + ".project_id = 0) AND ("
                + alias + ".project_code IS NULL OR " + alias + ".project_code = ''))" : "")
                + ")";
    }

    /**
     * 确定根业务表的权限模块，为项目表单独映射项目权限。
     *
     * @param table 受控业务表名
     * @return 表对应的模块前缀，无直接映射时为空
     */
    public static String moduleForTable(String table) { return "rule_project".equals(table) ? "project" : ROOT_MODULES.get(table); }

    /**
     * 沿外键关联父资源并递归核验，避免子表查询绕开父对象范围。
     *
     * @param s 当前账户的有效授权范围
     * @param alias 关联查询中的表别名
     * @param column 子表关联父资源的外键列
     * @param parent 父资源表名
     * @param depth 递归关联深度，用于区分子查询别名
     * @return 父记录存在且在可见范围内的条件
     */
    private String child(ConsoleProjectAccess.Scope s, String alias, String column, String parent, int depth) {
        String p = "sec_parent_" + depth;
        return "EXISTS (SELECT 1 FROM " + parent + " " + p + " WHERE " + p + ".id = " + alias + "." + column + " AND (" + predicate(s, parent, p, depth + 1) + "))";
    }

    /**
     * 根据计划主键或审批关联定位导入计划，要求迁移查看权限和目标范围一致。
     *
     * @param scope 本次请求已解析的账户及项目授权
     * @param table 受控业务表名
     * @param alias 关联查询中的表别名
     * @return 可读取的导入计划或审批单条件
     */
    private String importPlanScope(ConsoleProjectAccess.Scope scope,String table,String alias) {
        if (!scope.can("transfer:view")) return "1=0";
        String match="governance_approval_request".equals(table)
                ? "ip.approval_request_id="+alias+".id" : "ip.id="+alias+".resource_id";
        return "EXISTS (SELECT 1 FROM offline_import_plan ip WHERE " + match + " AND "
                + importPlanTargets(scope, "ip.id") + ")";
    }

    /**
     * 申请人查看历史时与审批队列共用全部目标的可见性校验。
     *
     * @param scope 本次请求已解析的账户及项目授权
     * @return 供别名为 p 的计划查询使用的范围条件
     */
    public String applicantPlanTargets(ConsoleProjectAccess.Scope scope) {
        return importPlanTargets(scope, "p.id");
    }

    /**
     * 要求目标范围已登记且不存在任何不可访问目标，避免跨项目迁移仅因部分可见而泄露。
     *
     * @param scope 本次请求已解析的账户及项目授权
     * @param planId 指向计划主键的内部 SQL 表达式
     * @return 整个导入计划的访问条件
     */
    private String importPlanTargets(ConsoleProjectAccess.Scope scope, String planId) {
        String project = "ips.target_project_id";
        String permitted = "((" + project + ">0 AND " + projectPermission(scope, project, "transfer:view") + ")"
                + (scope.globalCan("transfer:view") ? " OR " + project + "=0" : "")
                + (scope.allowsNewProjectAction("transfer:view") ? " OR " + project + "=-1" : "") + ")";
        return "EXISTS (SELECT 1 FROM offline_import_plan_scope known WHERE known.plan_id=" + planId + ")"
                + " AND NOT EXISTS (SELECT 1 FROM offline_import_plan_scope ips WHERE ips.plan_id=" + planId
                + " AND NOT " + permitted + ")";
    }

    /**
     * 依据资源类型列选择对应模块，并按真实项目归属判断访问范围。
     *
     * @param s 当前账户的有效授权范围
     * @param type 资源类型列的 SQL 表达式
     * @param projectId 归属项目列的 SQL 表达式
     * @return 类型与项目权限组合的表达式
     */
    private String resourceModule(ConsoleProjectAccess.Scope s, String type, String projectId) {
        return "(" + RESOURCE_TABLES.keySet().stream().sorted().map(value -> "(" + type + " = '" + value + "' AND "
                + scopedPermission(s, projectId, ConsoleAccessGuard.resourceModule(value) + ":view")
                + mutationPermission(s, projectId, ConsoleAccessGuard.resourceModule(value), true) + ")").collect(java.util.stream.Collectors.joining(" OR ")) + ")";
    }

    /**
     * 为治理记录生成业务模块约束，区分内置来源、计费对象及其他资源的授权维度。
     *
     * @param scope 本次请求已解析的账户及项目授权
     * @param table 受控业务表名
     * @param a 当前表的 SQL 别名
     * @param depth 递归关联深度，用于区分子查询别名
     * @return 按治理资源类别分支的可见性条件
     */
    private String governedModule(ConsoleProjectAccess.Scope scope, String table, String a, int depth) {
        // 现存业务资源以实际行来源授权。尚未落库的创建草稿只能创建业务资源。
        String type = a + ".resource_type";
        String id = a + ".resource_id";
        String project = a + ".project_id";
        var types = SPLIT_TYPES;
        String exclusions = types.stream().map(value -> "'" + value + "'").collect(java.util.stream.Collectors.joining(","));
        var clauses = new java.util.ArrayList<String>();
        clauses.add("(" + type + " NOT IN (" + exclusions + ",'BILLING_POLICY') AND " + resourceModule(scope,type,project) + ")");
        if (scope.can("billing:view")) {
            clauses.add("(" + type + "='BILLING_POLICY' AND " + governedBilling(scope, table, a, depth) + ")");
        }
        for (String value : types) {
            String target = resourceTable(value);
            if (BuiltinPermissionCatalog.baseModules(target).stream().noneMatch(module ->
                    scope.can(module + ":view") || scope.globalCan("builtin-" + module + ":view"))) continue;
            String alias = "sec_origin_" + depth;
            String existing = "EXISTS (SELECT 1 FROM " + target + " " + alias + " WHERE " + alias + ".id=" + id
                    + " AND (" + resourcePredicate(scope,target,alias,depth + 1) + "))";
            if ("governance_approval_request".equals(table)) {
                String base = ConsoleAccessGuard.resourceModule(value);
                String pending = scopedPermission(scope,project,base + ":view") + mutationPermission(scope,project,base,true);
                if ("VARIABLE".equals(value)) {
                    String isConstant = "COALESCE(JSON_UNQUOTE(JSON_EXTRACT(" + a + ".draft_snapshot_json,'$.varSource')),'')='CONSTANT'";
                    pending = "((" + isConstant + " AND " + scopedPermission(scope,project,"constant:view")
                            + mutationPermission(scope,project,"constant",true) + ") OR (NOT (" + isConstant + ") AND " + pending + "))";
                }
                existing = "(" + existing + " OR (" + id + "=0 AND " + a + ".action='CREATE' AND " + pending + "))";
            }
            clauses.add("(" + type + "='" + value + "' AND " + existing + ")");
        }
        return "(" + String.join(" OR ",clauses) + ")";
    }

    /**
     * 正式计费配置按业务主键核对，审批记录同时核对草稿和已提交快照，类型无法确认时拒绝。
     *
     * @param scope 本次请求已解析的账户及项目授权
     * @param table 受控业务表名
     * @param a 当前表的 SQL 别名
     * @param depth 递归关联深度，用于区分子查询别名
     * @return 适用于当前治理表的计费访问条件
     */
    private String governedBilling(ConsoleProjectAccess.Scope scope, String table, String a, int depth) {
        String project = a + ".project_id";
        String id = a + ".resource_id";
        String policy = "sec_billing_" + depth;
        String existing = "SELECT 1 FROM rule_billing_policy " + policy + " WHERE " + policy + ".id=" + id
                + " AND " + policy + ".project_id=" + project + " AND ("
                + resourcePredicate(scope, "rule_billing_policy", policy, depth + 1) + ")";
        if (!"governance_approval_request".equals(table)) return "EXISTS (" + existing + ")";

        // 首次申请尚未生成正式行。空草稿只能回退到提交快照，无法判定类型时拒绝。
        String draft = "NULLIF(NULLIF(TRIM(" + a + ".draft_snapshot_json),''),'{}')";
        String submitted = "NULLIF(NULLIF(TRIM(" + a + ".submitted_snapshot_json),''),'{}')";
        String snapshot = "COALESCE(" + draft + "," + submitted + ")";
        String json = "CASE WHEN JSON_VALID(" + snapshot + ") THEN " + snapshot + " ELSE '{}' END";
        String kind = "JSON_UNQUOTE(JSON_EXTRACT(" + json + ",'$.kind'))";
        String auth = billingAuthId(json);
        String pending = scopedPermission(scope, project, "billing:view")
                + mutationPermission(scope, project, "billing", true)
                + " AND " + billingKind(scope, kind, project, auth);
        // 申请详情同时含草稿和已提交快照，禁止通过改换类型或借用另一条可见配置的 ID 打开敏感申请。
        String frozen = "CASE WHEN JSON_VALID(" + submitted + ") THEN " + submitted + " ELSE '{}' END";
        String submittedKind = "JSON_UNQUOTE(JSON_EXTRACT(" + frozen + ",'$.kind'))";
        String submittedAuth = billingAuthId(frozen);
        String consistent = "(" + draft + " IS NULL OR " + submitted + " IS NULL OR (" + submittedKind + "=" + kind
                + " AND (" + kind + " NOT IN ('ACCOUNT','FUND') OR " + auth + "=" + submittedAuth + ")))";
        existing += " AND (" + snapshot + " IS NULL OR (" + policy + ".kind=" + kind
                + " AND (" + policy + ".kind NOT IN ('ACCOUNT','FUND') OR " + policy + ".auth_id=" + auth + ")))";
        return "(" + consistent + " AND (EXISTS (" + existing + ") OR (" + id + "=0 AND " + a + ".action='CREATE' AND " + pending + ")))";
    }

    /** JSON null 或非数字身份不可转成 0，也不能匹配账户或资金申请。 */
    private static String billingAuthId(String json) {
        String value = "JSON_UNQUOTE(JSON_EXTRACT(" + json + ",'$.authId'))";
        return "CAST(CASE WHEN " + value + " REGEXP '^[1-9][0-9]{0,18}$' THEN " + value + " ELSE NULL END AS DECIMAL(20,0))";
    }

    /**
     * 区分计划、策略和账户等计费目标，涉及凭据时同时核对归属。
     *
     * @param scope 本次请求已解析的账户及项目授权
     * @param kind 计费类型表达式
     * @param project 计费项目归属表达式
     * @param auth 关联凭据主键表达式
     * @return 计费对象类型及对应权限的联合条件
     */
    private String billingKind(ConsoleProjectAccess.Scope scope, String kind, String project, String auth) {
        boolean all = scope.globalCan("billing:view") && scope.allProjectPermission("billing:view");
        String account = projectPermission(scope, project, "project-auth:view");
        if (all && scope.globalCan("institution-auth:view")) account = "(" + account + " OR " + project + "=0)";
        boolean audit = !Boolean.TRUE.equals(mutation.get()) && scope.globalCan("account:cross-record-view");
        String fund = audit ? project + ">0" : projectPermission(scope, project, "billing:fund");
        if (all && (audit || scope.globalCan("billing:fund") && scope.allProjectPermission("billing:fund")))
            fund = "(" + fund + " OR " + project + "=0)";
        String owner = "EXISTS (SELECT 1 FROM rule_project_auth sec_billing_auth WHERE sec_billing_auth.id="
                + auth + " AND COALESCE(sec_billing_auth.project_id,0)=" + project + ")";
        return "(" + kind + " IN ('PLAN','POLICY') OR (" + owner + " AND ((" + kind + "='ACCOUNT' AND "
                + account + ") OR (" + kind + "='FUND' AND " + fund + "))))";
    }

    private static final java.util.List<String> SPLIT_TYPES = java.util.List.of("VARIABLE","CONSTANT","DATA_OBJECT","FIELD_VALIDATION","FUNCTION");

    /**
     * 按模块区分全局与项目的可见内容，写入时叠加对应业务动作。
     *
     * @param scope 本次请求已解析的账户及项目授权
     * @param a 当前表的 SQL 别名
     * @param module 业务模块权限前缀
     * @return 目标资源作用域约束
     */
    private String moduleScope(ConsoleProjectAccess.Scope scope, String a, String module) {
        String view = module + ":view";
        boolean write = Boolean.TRUE.equals(mutation.get());
        boolean global = scope.globalCan(view) && (!write || scope.globalCan(actionPermission(module)));
        String visible = global ? a + ".scope='GLOBAL'" : "1=0";
        if (module.startsWith("builtin-")) return "(" + visible + ")";
        return "(" + visible + " OR (" + a + ".scope='PROJECT' AND "
                + projectPermission(scope,a + ".project_id",view)
                + mutationPermission(scope,a + ".project_id",module,false) + "))";
    }

    /**
     * 仅在写操作上下文追加实际动作所需的权限，读取时不改变原条件。
     *
     * @param scope 本次请求已解析的账户及项目授权
     * @param column 指向项目主键的受信 SQL 列表达式
     * @param module 业务模块权限前缀
     * @param global 是否同时考虑全局作用域
     * @return 写入条件片段，普通读取返回空串
     */
    private String mutationPermission(ConsoleProjectAccess.Scope scope, String column, String module, boolean global) {
        if (!Boolean.TRUE.equals(mutation.get())) return "";
        String code = actionPermission(module);
        return " AND " + (global ? scopedPermission(scope, column, code) : projectPermission(scope, column, code));
    }

    /**
     * 核对全局机构凭据的查看或当前变更权限。
     *
     * @param scope 本次请求已解析的账户及项目授权
     * @return 对应授权结果的 SQL 条件
     */
    private String institutionPermission(ConsoleProjectAccess.Scope scope) {
        boolean allowed = scope.globalCan(Boolean.TRUE.equals(mutation.get()) ? actionPermission("institution-auth") : "institution-auth:view");
        return allowed ? "1 = 1" : "1 = 0";
    }

    /**
     * 根据归属列是否为零或空值，分别应用全局和项目权限。
     *
     * @param scope 本次请求已解析的账户及项目授权
     * @param column 指向项目主键的受信 SQL 列表达式
     * @param permission 所需的完整权限编码
     * @return 同时覆盖两类归属的权限条件
     */
    private String scopedPermission(ConsoleProjectAccess.Scope scope, String column, String permission) {
        return "(" + (scope.globalCan(permission) ? "(" + column + " IS NULL OR " + column + " = 0)" : "1 = 0")
                + " OR " + projectPermission(scope, column, permission) + ")";
    }

    /** 申请人读取本人的结果。处理他人生产申请还需目标模块审批权限，审批结束不授予逐单结果读取权。 */
    private String testRunAccess(ConsoleProjectAccess.Scope scope, String a) {
        if (scope.userId() == null) return "1 = 0";
        String project = a + ".project_id";
        String own = a + ".actor_user_id = " + scope.userId();
        String approval = (scope.globalCan("account:cross-record-view") ? "" : "1 = 0 AND ")
                + a + ".mode = 'PRODUCTION' AND " + a + ".status = 'PENDING' AND "
                + scopedPermission(scope, project, "approval:approve") + " AND "
                + scopedPermission(scope, project, "approval:view");
        return java.util.stream.Stream.of("rule", "experiment").map(module -> "(" + a + ".target_type = '"
                + module.toUpperCase(java.util.Locale.ROOT) + "' AND " + scopedPermission(scope, project, module + ":view")
                + " AND (" + own + " OR (" + approval + " AND " + scopedPermission(scope, project, module + ":approve")
                + ")))").collect(java.util.stream.Collectors.joining(" OR ", "(", ")"));
    }

    /**
     * 为指定项目生成权限表达式，迁移查看允许由导入或导出权限推导。
     *
     * @param scope 本次请求已解析的账户及项目授权
     * @param column 指向项目主键的受信 SQL 列表达式
     * @param permission 所需的完整权限编码
     * @return 应用项目范围及相应例外后的条件
     */
    private String projectPermission(ConsoleProjectAccess.Scope scope, String column, String permission) {
        if ("transfer:view".equals(permission)) {
            return "(" + directProjectPermission(scope, column, permission)
                    + " OR " + directProjectPermission(scope, column, "transfer:import")
                    + " OR " + directProjectPermission(scope, column, "transfer:export") + ")";
        }
        return directProjectPermission(scope, column, permission);
    }

    /**
     * 基于默认权限和项目内 ALLOW、DENY 覆盖生成记录级检查。
     *
     * @param scope 本次请求已解析的账户及项目授权
     * @param column 指向项目主键的受信 SQL 列表达式
     * @param permission 所需的完整权限编码
     * @return 项目范围与直接权限的交集
     */
    private String directProjectPermission(ConsoleProjectAccess.Scope scope, String column, String permission) {
        boolean inherited = scope.permissions().contains(permission);
        String effect = inherited ? "DENY" : "ALLOW";
        String ids = scope.projectOverrides().entrySet().stream().filter(entry -> effect.equals(entry.getValue().get(permission)))
                .map(Map.Entry::getKey).sorted().map(String::valueOf).collect(java.util.stream.Collectors.joining(","));
        String allowed = ids.isEmpty() ? (inherited ? "1 = 1" : "1 = 0") : column + (inherited ? " NOT IN (" : " IN (") + ids + ")";
        return "(" + project(scope, column, false) + " AND (" + allowed + "))";
    }

    /**
     * 汇集可用于项目级授权的查看权限，限制关联数据中的项目标签。
     *
     * @param scope 本次请求已解析的账户及项目授权
     * @param column 指向项目主键的受信 SQL 列表达式
     * @return 允许读取项目名称等标签的条件
     */
    private String projectLabels(ConsoleProjectAccess.Scope scope, String column) {
        return "(" + ConsolePermissionCodes.allCodes().stream().filter(code -> code.endsWith(":view") && ConsoleProjectAccess.isProjectPermission(code))
                .sorted().map(code -> projectPermission(scope, column, code)).collect(java.util.stream.Collectors.joining(" OR ")) + ")";
    }

    /**
     * 区分项目内容管理请求与其他模块仅补齐项目标签的场景。
     *
     * @return 当前请求需要按项目内容权限检查时为 true
     */
    private boolean projectContentRequest() {
        if (!(org.springframework.web.context.request.RequestContextHolder.getRequestAttributes() instanceof org.springframework.web.context.request.ServletRequestAttributes attrs)) return false;
        String uri = attrs.getRequest().getRequestURI();
        return (uri.equals("/api/rule/project") || uri.startsWith("/api/rule/project/")) && !uri.startsWith("/api/rule/project/options");
    }

    /**
     * 按固定资源类型映射逐表核对目标主键及父级权限，拒绝无法确认的引用。
     *
     * @param s 当前账户的有效授权范围
     * @param type 资源类型列的内部表达式
     * @param id 引用目标主键的内部表达式
     * @param depth 递归关联深度，用于区分子查询别名
     * @return 任一受支持资源匹配且可见的 SQL 表达式
     */
    private String resource(ConsoleProjectAccess.Scope s, String type, String id, int depth) {
        String p = "sec_resource_" + depth;
        return "(" + RESOURCE_TABLES.entrySet().stream().sorted(Map.Entry.comparingByKey()).map(entry -> "(" + type + " = '" + entry.getKey()
                + "' AND EXISTS (SELECT 1 FROM " + entry.getValue() + " " + p + " WHERE " + p + ".id = " + id + " AND ("
                + predicate(s, entry.getValue(), p, depth + 1) + ")))" ).collect(java.util.stream.Collectors.joining(" OR ")) + ")";
    }
}
