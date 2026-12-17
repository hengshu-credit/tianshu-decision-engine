package com.hengshucredit.rule.server.service;

import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.util.StreamUtils;

import jakarta.annotation.PostConstruct;
import java.sql.Connection;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.boot.autoconfigure.sql.init.SqlInitializationProperties;
import org.springframework.boot.sql.init.DatabaseInitializationMode;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 检查数据库结构并补齐历史业务数据。使用包内SQL定义作为目标结构，兼容逻辑按当前数据库状态执行。 */
@Service
@DependsOnDatabaseInitialization
public class SchemaSyncService {

    private static final Logger log = LoggerFactory.getLogger(SchemaSyncService.class);

    @Autowired(required = false)
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private SqlInitializationProperties initialization;

    private static final Pattern TABLE_BLOCK_PATTERN = Pattern.compile(
            "(-- =+\\s*\\n-- \\d+\\. %s -[^\n]*\\n-- =+\\s*\\n)(CREATE TABLE IF NOT EXISTS `%s`[\\s\\S]*?;)",
            Pattern.MULTILINE);

    private static final List<String> REF_TYPE_TABLES = Arrays.asList(
            "rule_definition_input_field",
            "rule_definition_output_field",
            "rule_model_input_field",
            "rule_model_output_field"
    );

    private static final List<String> CONSOLE_RBAC_TABLES = Arrays.asList(
            "console_security_lock",
            "console_user",
            "console_user_login_activity",
            "console_role",
            "console_permission",
            "console_user_project",
            "console_user_project_permission",
            "console_user_role",
            "console_role_permission",
            "console_user_permission_override",
            "console_security_audit_log",
            "console_account_token"
    );

    private static final List<String> GOVERNANCE_TABLES = Arrays.asList(
            "governed_resource",
            "governed_resource_version",
            "governance_approval_request",
            "governance_approval_event",
            "governance_dependency_snapshot"
    );

    /**
     * 结构升级完成后执行服务端业务数据初始化。
     * Use the lock owner's physical connection for compatibility DML and external script upgrades.
     *
     * @param connection 当前操作使用的连接
     * @param packaged 是否使用随包发布的配置
     */
    public static void finishInitialization(Connection connection, boolean packaged) {
        var service = new SchemaSyncService();
        service.jdbcTemplate = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
        if (!packaged) {
            log.info("[SchemaUpgrade] 使用外部初始化脚本，执行旧版兼容步骤");
            service.ensureRuntimeSchema();
            return;
        }
        service.initializeBusinessRows();
    }

    /** 在表结构可用后补齐业务基础记录。供 {@code consolidateAdministrators} 使用。 */
    private void initializeBusinessRows() {
        log.info("[SchemaUpgrade] 核对系统配置及历史业务归属");
        seedSystemRows();
        jdbcTemplate.update("UPDATE console_user SET operator_name=username WHERE operator_name IS NULL");
        backfillSecurityLock();
        backfillRegistration();
        backfillLedgerCodes();
        backfillProjectTraceCodes();
        ensureRuleGovernanceEffectiveStatus();
        ensureModelScopeConsistency();
    }

    /** 写入系统运行必需的初始行。供 {@code ensureRuntimeSchema} 使用。 */
    private void seedSystemRows() {
        jdbcTemplate.update("INSERT IGNORE INTO rule_system_setting (id, config_json) VALUES (1, '{}'), (2, '{}'), (3, '{}'), (4, '{}')");
        jdbcTemplate.update("INSERT IGNORE INTO console_security_lock (id) VALUES (1)");
    }

    /** 补齐用于串行化账户安全操作的锁记录。供 {@code ensureRuntimeSchema} 使用。 */
    private void backfillSecurityLock() {
        jdbcTemplate.update("""
                UPDATE console_security_lock SET initialized_at=CURRENT_TIMESTAMP,
                administrator_user_id=(SELECT MIN(u.id) FROM console_user u
                  JOIN console_user_role ur ON ur.user_id=u.id JOIN console_role r ON r.id=ur.role_id
                  WHERE r.role_code='SUPER_ADMIN')
                WHERE id=1 AND initialized_at IS NULL AND EXISTS (SELECT 1 FROM console_user)
                """);
    }

    /** 为历史台账记录补齐编码。供 {@code initializeBusinessRows} 使用。 */
    private void backfillLedgerCodes() {
        jdbcTemplate.update("UPDATE rule_ledger_type SET type_code=COALESCE(legacy_code,CONCAT('TYPE_',id)) WHERE type_code IS NULL");
        jdbcTemplate.update("UPDATE rule_ledger_event SET event_code=CONCAT('EVENT_',id) WHERE event_code IS NULL");
    }

    /** 为历史项目补齐追踪标识。供 {@code ensureTraceSchema} 使用。 */
    private void backfillProjectTraceCodes() {
        jdbcTemplate.execute("UPDATE `rule_project` SET `trace_scope_code` = LPAD(UPPER(CONV(`id`, 10, 36)), 4, '0') "
                + "WHERE `trace_scope_code` IS NULL AND `id` BETWEEN 1 AND 1679615");
    }

    /** 补齐旧环境的注册初始化标记。供 {@code initializeBusinessRows} 使用。 */
    private void backfillRegistration() {
        jdbcTemplate.update("UPDATE `console_user` SET `registration_status` = 'ACTIVE' WHERE `registration_status` IS NULL OR `registration_status` = ''");
        jdbcTemplate.update("UPDATE `console_user` SET `registration_source` = 'ADMIN' WHERE `registration_source` IS NULL OR `registration_source` = ''");
    }

    /**
     * 核对运行期所需的历史表结构和兼容列。
     *
     * @throws IllegalStateException 旧版兼容数据库结构同步失败
     */
    public void ensureRuntimeSchema() {
        if (jdbcTemplate == null) return;
        try {
            ensureRefTypeColumns();
            ensureCompiledScriptCapacity();
            ensureFieldValidationSchema();
            ensureVariableSourceConfigColumn();
            ensureListTables();
            ensureListIndexes();
            ensureListChangeBatchSchema();
            ensureExperimentTables();
            ensureExperimentRuleReferenceSchema();
            ensureRuntimeCallLogTable();
            ensureTraceSchema();
            ensureProjectAuthSchema();
            ensureConsoleRbacSchema();
            ensureTablesFromSchema(List.of("rule_system_setting", "rule_system_asset"));
            if (!columnHasDataType("rule_system_asset", "content", "longblob")) {
                jdbcTemplate.execute("ALTER TABLE rule_system_asset MODIFY COLUMN content LONGBLOB NOT NULL COMMENT '品牌图片或字体的二进制内容'");
            }
            seedSystemRows();
            addColumnIfMissing("console_user", "operator_name", "`operator_name` VARCHAR(64) DEFAULT NULL COMMENT '固定业务归属标识，恢复改名时保留'");
            addColumnIfMissing("console_user", "merged_into_user_id", "`merged_into_user_id` BIGINT DEFAULT NULL COMMENT '合并归档后的主账户ID'");
            addColumnIfMissing("console_user", "merged_username", "`merged_username` VARCHAR(64) DEFAULT NULL COMMENT '合并前登录名，保留给主账户恢复使用'");
            jdbcTemplate.update("UPDATE console_user SET operator_name=username WHERE operator_name IS NULL");
            if (!indexExists("console_user", "uk_console_user_operator_name")) {
                jdbcTemplate.execute("ALTER TABLE console_user ADD UNIQUE KEY uk_console_user_operator_name (operator_name)");
            }
            addColumnIfMissing("console_security_lock", "permission_catalog_version", "`permission_catalog_version` INT NOT NULL DEFAULT 0 COMMENT '已完成授权重置的权限目录版本，0表示尚未执行'");
            addColumnIfMissing("console_security_lock", "initialized_at", "`initialized_at` DATETIME DEFAULT NULL COMMENT '首次初始化完成时间，不能因重启或账户停用清除'");
            addColumnIfMissing("console_security_lock", "administrator_user_id", "`administrator_user_id` BIGINT DEFAULT NULL COMMENT '超管恢复目标，关联稳定账户ID'");
            backfillSecurityLock();
            addColumnIfMissing("console_account_token", "target_email", "`target_email` VARCHAR(256) DEFAULT NULL COMMENT '签发时的邮箱，防止链接验证其他邮箱'");
            addColumnIfMissing("console_user", "project_access_mode", "`project_access_mode` VARCHAR(16) NOT NULL DEFAULT 'ALL' COMMENT '项目访问模式：ALL=默认不限制项目，SELECTED=仅授权项目'");
            addColumnIfMissing("console_user", "global_accessible", "`global_accessible` TINYINT NOT NULL DEFAULT 1 COMMENT '是否允许访问全局业务内容，仍需对应功能权限'");
            addColumnIfMissing("console_user", "global_editable", "`global_editable` TINYINT NOT NULL DEFAULT 1 COMMENT '是否允许编辑全局内容：0=只读，1=可编辑；仍需对应模块权限'");
            ensureGovernanceSchema();
            ensureRuleGovernanceEffectiveStatus();
            ensureRuleGovernanceLink();
            ensureApiDocScenarioSchema();
            ensureOpenApiContractColumns();
            ensureExternalApiCacheColumns();
            ensureExternalApiJsonColumns();
            ensureDbDatasourceConnectionColumns();
            ensureModelRuntimeColumns();
            ensureModelScopeConsistency();
            ensureModelCodeScopeKey();
            ensureModelFieldForeignKeysRemoved();
            ensureDataObjectFieldReferenceSchema();
            ensureDataObjectReferenceLoading();
            ensureDataObjectFieldUniqueKey();
            ensureDashboardIndexes();
            ensureHistoricalFieldSnapshots();
            ensurePublishOutboxSchema();
            ensureExecutionPersistenceOutboxSchema();
            ensureTablesFromSchema(List.of("rule_history_bucket", "rule_history_index_state", "rule_history_root", "rule_history_numeric_field", "rule_application_history", "rule_execution_state",
                    "rule_execution_persistence_outbox",
                    "rule_execution_checkpoint", "rule_experiment_execution_state", "rule_http_execution_receipt"));
            for (String table : List.of("rule_execution_state", "rule_experiment_execution_state")) {
                addColumnIfMissing(table, "dispatch_json", "`dispatch_json` JSON DEFAULT NULL COMMENT '服务端接单上下文，保存鉴权标识、执行方式及恢复选项，不含凭据'");
            }
            addColumnIfMissing("rule_experiment_execution_state", "request_json", "`request_json` LONGTEXT DEFAULT NULL COMMENT '实验订单原始请求，供按追踪号恢复时校验入参'");
            if (tableExists("rule_execution_state")) {
                addColumnIfMissing("rule_execution_state", "result_json", "`result_json` LONGTEXT DEFAULT NULL COMMENT '已完成执行的结果快照，JSON 格式'");
                addColumnIfMissing("rule_execution_state", "expire_time",
                        "`expire_time` DATETIME(6) DEFAULT NULL COMMENT '规则业务幂等键保留截止时间，完成后按完成时间续算'");
                addIndexIfMissing("rule_execution_state", "idx_execution_state_expire", "`expire_time`");
            }
            addColumnIfMissing("rule_execution_state","http_receipt_until",
                    "`http_receipt_until` DATETIME(6) DEFAULT NULL COMMENT '原规则结果及关联 HTTP 接单回执最早可清理时间，未绑定 HTTP 幂等键时为空'");
            addColumnIfMissing("rule_experiment_execution_state","http_receipt_until",
                    "`http_receipt_until` DATETIME(6) DEFAULT NULL COMMENT '原实验结果及关联 HTTP 接单回执最早可清理时间，未绑定 HTTP 幂等键时为空'");
            addIndexIfMissing("rule_execution_state","idx_execution_state_receipt_expire","`status`,`http_receipt_until`,`expire_time`");
            addIndexIfMissing("rule_experiment_execution_state","idx_experiment_state_receipt_expire","`status`,`http_receipt_until`,`expire_time`");
        } catch (Exception e) {
            throw new IllegalStateException("旧版兼容数据库结构同步失败", e);
        }
        // 该视图是日志、看板及历史派生的共同读模型；缺失时不能静默启动为可用状态。
        ensureRuleSetStatisticsSchema();
        ensureLogicalExecutionLogSchema();
        createExecutionView("rule_execution_statistics_current");
        // 新事件的计费事实与恢复确认依赖这些列，缺失时不能继续接受执行。
        ensureExecutionBillingSnapshotSchema();
        ensureLedgerCodesSchema();
        ensureApiScenarioExpectationSchema();
        ensureExternalApiTrialSchema();
        ensureModelVersionExecutionSchema();
        ensureConsoleOperationLogSchema();
        ensureTablesFromSchema(List.of("rule_billing_summary_lock", "rule_billing_summary_task", "offline_transfer_log", "offline_transfer_log_resource"));
    }

    /** 将重复的超级管理员身份合并到保留账户。由容器在依赖注入完成后调用。 */
    @PostConstruct
    void consolidateAdministrators() {
        // 账户安全约束独立于是否启用结构自动升级；使用已有账户安全行锁。
        if (initialization.getMode() == DatabaseInitializationMode.NEVER) {
            log.info("[SchemaUpgrade] 初始化模式为 never，跳过表结构比对与更新");
            // 手工准备结构的部署仍需初始化账户锁和系统配置；此路径不执行 DDL。
            initializeBusinessRows();
        }
        jdbcTemplate.execute((org.springframework.jdbc.core.ConnectionCallback<Void>) connection -> {
            com.hengshucredit.rule.server.consolelogin.ConsoleAdministratorMerge.upgradeAuthorization(connection);
            return null;
        });
    }

    /** 检查规则集命中统计所需的存储结构。供 {@code ensureRuntimeSchema} 使用。 */
    private void ensureRuleSetStatisticsSchema() {
        addColumnIfMissing("rule_execution_log", "rule_set_stats_status", "`rule_set_stats_status` VARCHAR(16) DEFAULT NULL COMMENT '规则集统计处理状态'");
        addColumnIfMissing("rule_execution_log", "rule_set_stats_version", "`rule_set_stats_version` INT DEFAULT NULL COMMENT '统计提取格式版本，NULL待补齐'");
        String index = "idx_rule_set_stats_pending";
        String columns = "`rule_set_stats_version`, `id`, `create_time`";
        if (indexExists("rule_execution_log", index) && !sameColumns(indexColumns("rule_execution_log", index), List.of("rule_set_stats_version", "id", "create_time"))) {
            jdbcTemplate.execute("ALTER TABLE `rule_execution_log` DROP INDEX `" + index + "`, ADD INDEX `" + index + "` (" + columns + ")");
        } else addIndexIfMissing("rule_execution_log", index, columns);
        ensureTablesFromSchema(List.of("rule_execution_statistics", "rule_set_statistics_event"));
        addColumnIfMissing("rule_execution_statistics", "format_version", "`format_version` INT NOT NULL DEFAULT 1 COMMENT '统计提取格式版本'");
        addIndexIfMissing("rule_execution_statistics", "idx_execution_statistics_scope", "`format_version`,`project_code`,`create_time`,`trace_id`,`rule_set_stats_status`");
        addColumnIfMissing("rule_set_statistics_event", "order_key", "`order_key` VARBINARY(22) GENERATED ALWAYS AS (UNHEX(CONCAT(LPAD(HEX(TO_SECONDS(`create_time`)),12,'0'),LPAD(HEX(`log_id`),16,'0'),LPAD(HEX(`frame_index`),8,'0'),LPAD(HEX(`item_index`),8,'0')))) STORED COMMENT '由执行时间、日志标识、帧序号和项序号生成的稳定排序键'");
        if (!indexExists("rule_set_statistics_event", "uk_rule_set_event_order")) {
            jdbcTemplate.execute("ALTER TABLE `rule_set_statistics_event` ADD UNIQUE KEY `uk_rule_set_event_order` (`order_key`)");
        }
    }

    /** 检查控制台操作日志及其检索字段。供 {@code ensureRuntimeSchema} 使用。 */
    private void ensureConsoleOperationLogSchema() {
        ensureTablesFromSchema(List.of("console_operation_log", "console_operation_log_lock"));
        addColumnIfMissing("console_operation_log", "target_version", "`target_version` VARCHAR(64) DEFAULT NULL COMMENT '本次操作关联的业务版本标识'");
        addColumnIfMissing("console_operation_log", "change_summary", "`change_summary` VARCHAR(160) DEFAULT NULL COMMENT '操作与变更摘要'");
        addColumnIfMissing("console_operation_log", "leave_time", "`leave_time` DATETIME(6) DEFAULT NULL COMMENT '连续相同操作最后一次完成的时间'");
        addIndexIfMissing("console_operation_log", "idx_console_operation_user_last", "`user_id`, `id`");
    }

    /** 核对台账事件和类型的编码结构。供 {@code ensureRuntimeSchema} 使用。 */
    private void ensureLedgerCodesSchema() {
        ensureTablesFromSchema(List.of("rule_ledger_type", "rule_ledger_event"));
        addColumnIfMissing("rule_ledger_type", "type_code", "`type_code` VARCHAR(128) DEFAULT NULL COMMENT '台账类型的业务编码'");
        addColumnIfMissing("rule_ledger_event", "event_code", "`event_code` VARCHAR(128) DEFAULT NULL COMMENT '台账事件的业务编码'");
        backfillLedgerCodes();
        if (!indexExists("rule_ledger_type", "uk_ledger_type_code")) jdbcTemplate.execute("ALTER TABLE rule_ledger_type ADD UNIQUE KEY uk_ledger_type_code (type_code)");
        if (!indexExists("rule_ledger_event", "uk_ledger_event_code")) jdbcTemplate.execute("ALTER TABLE rule_ledger_event ADD UNIQUE KEY uk_ledger_event_code (event_code)");
    }

    /** 核对历史模型版本保存执行配置所需的字段。供 {@code ensureRuntimeSchema} 使用。 */
    private void ensureModelVersionExecutionSchema() {
        ensureTablesFromSchema(List.of("rule_model_version"));
        addColumnIfMissing("rule_model", "business_version", "`business_version` INT DEFAULT NULL COMMENT '业务版本号'");
        addColumnIfMissing("rule_model_version", "business_version", "`business_version` INT DEFAULT NULL COMMENT '业务版本号'");
        addColumnIfMissing("rule_model_version", "execution_snapshot_json",
                "`execution_snapshot_json` LONGTEXT DEFAULT NULL COMMENT '完整模型配置与冻结执行依赖'");
        addColumnIfMissing("rule_model_version", "execution_snapshot_digest",
                "`execution_snapshot_digest` CHAR(64) DEFAULT NULL COMMENT '完整执行快照SHA256'");
    }

    /** 检查外数试算任务的持久化结构。 */
    private void ensureExternalApiTrialSchema() {
        // 独立持久状态缺失时不得继续接受可能产生外部副作用的试运行。
        ensureTablesFromSchema(List.of("rule_external_api_trial"));
    }

    /** 核对接口测试用例用于保存预期值的字段。供 {@code ensureRuntimeSchema} 使用。 */
    private void ensureApiScenarioExpectationSchema() {
        // 场景实体读取包含该列；不能在迁移失败后继续宣称测试配置可用。
        ensureTablesFromSchema(List.of("rule_api_doc_scenario"));
        addColumnIfMissing("rule_api_doc_scenario", "expectation_json",
                "`expectation_json` LONGTEXT DEFAULT NULL COMMENT '版本化测试预期；NULL保留历史JSON快照模式'");
    }

    /** 检查执行事件的计费快照字段。供 {@code ensureRuntimeSchema} 使用。 */
    private void ensureExecutionBillingSnapshotSchema() {
        ensureTablesFromSchema(List.of("rule_execution_persistence_outbox", "rule_billing_record"));
        addColumnIfMissing("rule_execution_persistence_outbox", "billing_snapshot_json",
                "`billing_snapshot_json` LONGTEXT DEFAULT NULL COMMENT '接受执行事件时冻结的计费事实'");
        addColumnIfMissing("rule_billing_record", "billing_config_id",
                "`billing_config_id` BIGINT DEFAULT NULL COMMENT '计费项ID，历史明细可为空'");
        addColumnIfMissing("rule_billing_record", "billing_basis",
                "`billing_basis` VARCHAR(32) DEFAULT NULL COMMENT '执行快照或当前配置及历史重放依据'");
    }

    /** 核对规则发布待投递表的结构。供 {@code ensureRuntimeSchema} 使用。 */
    private void ensurePublishOutboxSchema() {
        if (!tableExists("rule_publish_outbox")) return;
        addColumnIfMissing("rule_publish_outbox", "dead_letter_time",
                "`dead_letter_time` DATETIME DEFAULT NULL COMMENT '进入死信状态时间'");
        addColumnIfMissing("rule_publish_outbox", "claim_token",
                "`claim_token` CHAR(36) DEFAULT NULL COMMENT '投递租约令牌'");
        addColumnIfMissing("rule_publish_outbox", "lease_until",
                "`lease_until` DATETIME DEFAULT NULL COMMENT '投递租约到期时间'");
        addIndexIfMissing("rule_publish_outbox", "idx_outbox_status_time",
                "`delivery_status`, `create_time`");
    }

    /** 检查执行结果恢复队列需要的表结构。供 {@code ensureRuntimeSchema} 使用。 */
    private void ensureExecutionPersistenceOutboxSchema() {
        if (!tableExists("rule_execution_persistence_outbox")) return;
        addColumnIfMissing("rule_execution_persistence_outbox", "claim_token",
                "`claim_token` CHAR(36) DEFAULT NULL COMMENT '恢复租约令牌'");
        addColumnIfMissing("rule_execution_persistence_outbox", "lease_until",
                "`lease_until` DATETIME DEFAULT NULL COMMENT '恢复租约到期时间'");
        addIndexIfMissing("rule_execution_persistence_outbox", "idx_execution_persistence_lease",
                "`delivery_status`, `lease_until`");
    }

    /**
     * 检查执行日志逻辑身份和物理记录的关联。供 {@code ensureRuntimeSchema} 使用。
     *
     * @throws IllegalStateException 缺少执行日志审计表，无法建立逻辑日志读取视图
     */
    private void ensureLogicalExecutionLogSchema() {
        if (!tableExists("rule_execution_log")) throw new IllegalStateException("缺少执行日志审计表，无法建立逻辑日志读取视图");
        addTraceColumns("rule_execution_log", false);
        addColumnIfMissing("rule_execution_log", "attempt_no",
                "`attempt_no` INT DEFAULT NULL COMMENT '逻辑执行恢复尝试次数'");
        ensureTablesFromSchema(List.of("rule_execution_log_identity"));
        createExecutionView("rule_execution_log_current");
    }

    /**
     * 建立逻辑执行日志的读取视图。供 {@code ensureRuntimeSchema} 使用。
     *
     * @param view 视图
     * @throws IllegalStateException 无法读取逻辑执行视图
     */
    private void createExecutionView(String view) {
        try {
            jdbcTemplate.execute(executionViewDdl(readSchema(), view));
        } catch (IOException error) {
            throw new IllegalStateException("无法读取逻辑执行视图 " + view, error);
        }
    }

    // The manual bootstrap guards each view with IF(..., 'CREATE ...', 'SELECT 1').
    // Compatibility initialization already repaired the columns and must execute the DDL or fail.
    /**
     * 取得用于读取逻辑执行日志的视图定义。调用入口见 {@code createExecutionView}。
     *
     * @param schema 字段结构描述
     * @param view 视图
     * @return 执行视图DDL
     * @throws IllegalStateException schema.sql 缺少视图定义
     */
    static String executionViewDdl(String schema, String view) {
        var definition = Pattern.compile("(?im)^\\h*'(CREATE OR REPLACE SQL SECURITY INVOKER VIEW `"
                + Pattern.quote(view) + "`\\s+AS\\s+(?:[^']++|'')++)'\\h*,").matcher(schema);
        if (!definition.find()) throw new IllegalStateException("schema.sql 缺少视图定义 " + view);
        return definition.group(1).replace("''", "'");
    }

    /**
     * 读取当前部署包的数据库结构定义。
     * Read the current schema.sql and return its content.
     * <p>调用入口见 {@code syncAndGetStatus}。
     *
     * @return 当前部署的数据库结构定义文本
     * @throws IOException 读取数据库结构定义或执行同步失败
     */
    public String readSchema() throws IOException {
        ClassPathResource resource = new ClassPathResource("sql/schema.sql");
        return StreamUtils.copyToString(resource.getInputStream(), StandardCharsets.UTF_8);
    }

    /** 核对对象引用字段的加载策略配置。供 {@code ensureRuntimeSchema} 使用。 */
    private void ensureDataObjectReferenceLoading() {
        if (tableExists("rule_data_object")) addColumnIfMissing("rule_data_object", "lazy_load_references",
                "`lazy_load_references` TINYINT NOT NULL DEFAULT 0 COMMENT '引用型叶子字段按需取值，默认关闭'");
        if (tableExists("rule_data_object_field")) addColumnIfMissing("rule_data_object_field", "reference_mode",
                "`reference_mode` VARCHAR(16) NOT NULL DEFAULT 'VALUE' COMMENT 'VALUE缺失时引用取值，STRUCTURE仅复用定义'");
    }

    /** 检查历史取值快照所需的字段。供 {@code ensureRuntimeSchema} 使用。 */
    private void ensureHistoricalFieldSnapshots() {
        for (String table : List.of("rule_variable", "rule_data_object_field", "rule_model_output_field")) {
            if (tableExists(table)) addColumnIfMissing(table, "record_result",
                    "`record_result` TINYINT NOT NULL DEFAULT 0 COMMENT '显式记录字段结果供历史统计'");
        }
        if (tableExists("rule_execution_log")) {
            addColumnIfMissing("rule_execution_log", "root_rule_id", "`root_rule_id` BIGINT DEFAULT NULL COMMENT '根规则ID快照'");
            addColumnIfMissing("rule_execution_log", "execution_project_id", "`execution_project_id` BIGINT DEFAULT NULL COMMENT '执行项目ID快照'");
            addColumnIfMissing("rule_execution_log", "started_at", "`started_at` DATETIME(6) DEFAULT NULL COMMENT '根请求开始时间'");
            addColumnIfMissing("rule_execution_log", "history_fields", "`history_fields` LONGTEXT DEFAULT NULL COMMENT '按ID存储的请求和显式记录结果快照'");
            addColumnIfMissing("rule_execution_log", "attempt_no", "`attempt_no` INT DEFAULT NULL COMMENT '逻辑执行恢复尝试次数'");
            addIndexIfMissing("rule_execution_log", "idx_history_scope_time", "`execution_project_id`, `root_rule_id`, `started_at`");
            addIndexIfMissing("rule_execution_log", "idx_execution_project_time", "`execution_project_id`, `create_time`, `id`");
        }
        if (tableExists("rule_runtime_call_log")) {
            addColumnIfMissing("rule_runtime_call_log", "root_trace_id", "`root_trace_id` CHAR(36) DEFAULT NULL COMMENT '根请求追踪 ID'");
            addColumnIfMissing("rule_runtime_call_log", "history_fields", "`history_fields` LONGTEXT DEFAULT NULL COMMENT '逻辑外数调用的受管字段ID结果快照'");
            addIndexIfMissing("rule_runtime_call_log", "idx_history_root_api", "`root_trace_id`, `action_type`, `target_ref_id`");
        }
    }

    /**
     * 发起结构同步并返回检查结果。
     * Trigger a full schema sync — re-read and update all managed table blocks.
     * Currently this just verifies the file is readable; the actual DDL is maintained
     * by the schema.sql file directly, which was updated at migration time.
     *
     * @return 本次结构同步的状态说明
     * @throws IOException 读取数据库结构定义或执行同步失败
     */
    public String syncAndGetStatus() throws IOException {
        String content = readSchema();
        boolean hasDataObject = content.contains("rule_data_object");
        boolean hasObjectField = content.contains("rule_data_object_field");

        StringBuilder sb = new StringBuilder();
        sb.append("rule_data_object: ").append(hasDataObject ? "OK" : "MISSING").append("; ");
        sb.append("rule_data_object_field: ").append(hasObjectField ? "OK" : "MISSING");
        return sb.toString();
    }

    /** 检查规则修订到统一审批单的关联。供 {@code ensureRuntimeSchema} 使用。 */
    private void ensureRuleGovernanceLink() {
        if (!tableExists("rule_revision")) return;
        addColumnIfMissing("rule_revision",
                "governance_request_id",
                "`governance_request_id` BIGINT DEFAULT NULL "
                        + "COMMENT '统一生命周期审批申请ID' "
                        + "AFTER `artifact_id`");
        if (!indexExists("rule_revision",
                "idx_revision_governance_request")) {
            jdbcTemplate.execute(
                    "ALTER TABLE `rule_revision` ADD INDEX "
                            + "`idx_revision_governance_request` "
                            + "(`governance_request_id`)");
        }
    }

    /** 补齐区分字段资源类型的引用列。供 {@code ensureRuntimeSchema} 使用。 */
    private void ensureRefTypeColumns() {
        for (String table : REF_TYPE_TABLES) {
            if (!tableExists(table)) continue;
            if (!columnExists(table, "ref_type")) {
                jdbcTemplate.execute("ALTER TABLE `" + table + "` ADD COLUMN `ref_type` VARCHAR(32) DEFAULT NULL COMMENT '引用类型：VARIABLE/CONSTANT/DATA_OBJECT/MODEL' AFTER `var_id`");
            }
            if (!indexExists(table, "idx_ref_type_var_id")) {
                jdbcTemplate.execute("ALTER TABLE `" + table + "` ADD INDEX `idx_ref_type_var_id` (`ref_type`, `var_id`)");
            }
        }
    }

    /**
     * 早期统一审批在应用草稿快照后才自动发布规则，导致治理根资源仍保留
     * 草稿阶段的 DISABLED 状态。以实际已发布规则投影为准修复历史状态。
     */
    private void ensureRuleGovernanceEffectiveStatus() {
        if (!tableExists("governed_resource")
                || !tableExists("rule_definition")) {
            return;
        }
        jdbcTemplate.execute("UPDATE `governed_resource` gr "
                + "JOIN `rule_definition` rd ON gr.`resource_type` = 'RULE' "
                + "AND gr.`resource_id` = rd.`id` "
                + "SET gr.`effective_status` = 'ACTIVE' "
                + "WHERE rd.`status` = 1 "
                + "AND gr.`effective_status` <> 'ACTIVE'");
    }

    /**
     * 规则集、决策流等可视化模型在业务规则较多时，编译脚本会自然超过
     * MySQL TEXT 的 64 KiB 上限。设计态、版本快照和发布态必须使用同一容量，
     * 否则会在保存、创建版本或发布中的任一步出现截断。
     */
    private void ensureCompiledScriptCapacity() {
        ensureLongTextColumn("rule_definition_content", "compiled_script", true,
                "编译后脚本");
        ensureLongTextColumn("rule_definition_version", "compiled_script", true,
                "版本快照 - 编译后脚本");
        ensureLongTextColumn("rule_published", "compiled_script", false,
                "编译后脚本");
    }

    /** 检查字段校验规则及关联配置。供 {@code ensureRuntimeSchema} 使用。 */
    private void ensureFieldValidationSchema() {
        if (!tableExists("rule_field_validation")) {
            jdbcTemplate.execute("CREATE TABLE `rule_field_validation` ("
                    + "`id` BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',"
                    + "`project_id` BIGINT NOT NULL DEFAULT 0 COMMENT '所属项目ID，0表示全局',"
                    + "`scope` VARCHAR(16) NOT NULL DEFAULT 'PROJECT' COMMENT '作用范围：GLOBAL/PROJECT',"
                    + "`validation_code` VARCHAR(128) NOT NULL COMMENT '校验编码',"
                    + "`validation_name` VARCHAR(128) NOT NULL COMMENT '校验名称',"
                    + "`validation_type` VARCHAR(32) NOT NULL COMMENT '校验类型',"
                    + "`validation_value` TEXT DEFAULT NULL COMMENT '校验值',"
                    + "`error_message` VARCHAR(512) NOT NULL COMMENT '校验失败提示',"
                    + "`description` VARCHAR(512) DEFAULT NULL COMMENT '说明',"
                    + "`status` TINYINT NOT NULL DEFAULT 1 COMMENT '状态：0-停用，1-启用',"
                    + "`create_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',"
                    + "`update_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',"
                    + "PRIMARY KEY (`id`),"
                    + "UNIQUE KEY `uk_field_validation_scope_code` (`scope`, `project_id`, `validation_code`),"
                    + "KEY `idx_field_validation_project` (`project_id`),"
                    + "KEY `idx_field_validation_type_status` (`validation_type`, `status`)"
                    + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='字段校验规则库'");
        }
        if (!tableExists("rule_definition_input_field")) return;
        addColumnIfMissing("rule_definition_input_field", "validation_rule_ids",
                "`validation_rule_ids` JSON DEFAULT NULL COMMENT '字段校验规则ID列表JSON' AFTER `transform_params`");
        addColumnIfMissing("rule_definition_input_field", "validation_override",
                "`validation_override` TINYINT NOT NULL DEFAULT 0 COMMENT '是否由当前规则覆盖子规则校验' AFTER `validation_rule_ids`");
    }

    /** 检查变量取值来源的配置列。供 {@code ensureRuntimeSchema} 使用。 */
    private void ensureVariableSourceConfigColumn() {
        String table = "rule_variable";
        if (!tableExists(table)) return;
        if (!columnExists(table, "source_config")) {
            jdbcTemplate.execute("ALTER TABLE `" + table + "` ADD COLUMN `source_config` JSON DEFAULT NULL COMMENT '外部来源配置JSON：API/DB/LIST变量绑定接口、SQL、入参映射、结果路径等' AFTER `var_source`");
        }
    }

    /** 检查名单库与名单记录存储结构。供 {@code ensureRuntimeSchema} 使用。 */
    private void ensureListTables() {
        if (!tableExists("rule_list_library")) {
            jdbcTemplate.execute("CREATE TABLE `rule_list_library` ("
                    + "`id` BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',"
                    + "`project_id` BIGINT NOT NULL DEFAULT 0 COMMENT '所属项目ID，0 表示全局',"
                    + "`scope` VARCHAR(16) NOT NULL DEFAULT 'PROJECT' COMMENT '作用范围：GLOBAL/PROJECT',"
                    + "`list_code` VARCHAR(128) NOT NULL COMMENT '名单库编码',"
                    + "`list_name` VARCHAR(128) NOT NULL COMMENT '名单库名称',"
                    + "`list_type` VARCHAR(32) NOT NULL DEFAULT 'BLACK' COMMENT '名单库类型：BLACK/GREY/WHITE/OTHER，仅用于标识',"
                    + "`description` VARCHAR(512) DEFAULT NULL COMMENT '说明',"
                    + "`status` TINYINT NOT NULL DEFAULT 1 COMMENT '状态：0-停用，1-启用',"
                    + "`create_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',"
                    + "`update_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',"
                    + "PRIMARY KEY (`id`),"
                    + "UNIQUE KEY `uk_list_scope_project_code` (`scope`, `project_id`, `list_code`),"
                    + "KEY `idx_list_project_id` (`project_id`),"
                    + "KEY `idx_list_type_status` (`list_type`, `status`)"
                    + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='名单库配置表'");
        }
        ensureUtf8mb4Table("rule_list_library");
        if (!tableExists("rule_list_record")) {
            jdbcTemplate.execute("CREATE TABLE `rule_list_record` ("
                    + "`id` BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',"
                    + "`list_id` BIGINT NOT NULL COMMENT '名单库ID',"
                    + "`item_type` VARCHAR(32) NOT NULL COMMENT '名单内容类型',"
                    + "`item_content` VARCHAR(512) NOT NULL COMMENT '名单内容',"
                    + "`effective_time` DATETIME DEFAULT NULL COMMENT '生效时间',"
                    + "`expire_time` DATETIME DEFAULT NULL COMMENT '失效时间',"
                    + "`reason` VARCHAR(512) DEFAULT NULL COMMENT '插入原因',"
                    + "`remark` VARCHAR(512) DEFAULT NULL COMMENT '插入备注',"
                    + "`last_operation` VARCHAR(16) NOT NULL DEFAULT 'ADD' COMMENT '最近一次操作：ADD/UPDATE/DELETE',"
                    + "`status` TINYINT NOT NULL DEFAULT 1 COMMENT '状态：0-停用，1-启用',"
                    + "`create_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '插入时间',"
                    + "`update_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',"
                    + "PRIMARY KEY (`id`),"
                    + "UNIQUE KEY `uk_list_type_content` (`list_id`, `item_type`, `item_content`),"
                    + "KEY `idx_list_record_lookup` (`list_id`, `item_type`, `item_content`, `status`),"
                    + "KEY `idx_list_record_effective` (`effective_time`, `expire_time`)"
                    + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='名单当前记录表'");
        }
        ensureUtf8mb4Table("rule_list_record");
        if (!tableExists("rule_list_record_log")) {
            jdbcTemplate.execute("CREATE TABLE `rule_list_record_log` ("
                    + "`id` BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',"
                    + "`list_id` BIGINT NOT NULL COMMENT '名单库ID',"
                    + "`record_id` BIGINT DEFAULT NULL COMMENT '名单记录ID',"
                    + "`item_type` VARCHAR(32) NOT NULL COMMENT '名单内容类型',"
                    + "`item_content` VARCHAR(512) NOT NULL COMMENT '名单内容',"
                    + "`effective_time` DATETIME DEFAULT NULL COMMENT '生效时间',"
                    + "`expire_time` DATETIME DEFAULT NULL COMMENT '失效时间',"
                    + "`reason` VARCHAR(512) DEFAULT NULL COMMENT '插入原因',"
                    + "`remark` VARCHAR(512) DEFAULT NULL COMMENT '插入备注',"
                    + "`operation` VARCHAR(16) NOT NULL COMMENT '执行操作：ADD/UPDATE/DELETE',"
                    + "`operator` VARCHAR(64) DEFAULT NULL COMMENT '操作人',"
                    + "`action_source` JSON DEFAULT NULL COMMENT '规则名单动作来源快照，含触发规则ID与追踪ID、实验组及根规则执行结果',"
                    + "`create_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '操作时间',"
                    + "PRIMARY KEY (`id`),"
                    + "KEY `idx_list_log_list_record` (`list_id`, `record_id`),"
                    + "KEY `idx_list_log_content` (`list_id`, `item_type`, `item_content`),"
                    + "KEY `idx_list_log_time` (`create_time`)"
                    + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='名单变更日志表'");
        }
        ensureUtf8mb4Table("rule_list_record_log");
        if (!tableExists("rule_list_action_receipt")) {
            jdbcTemplate.execute("CREATE TABLE `rule_list_action_receipt` ("
                    + "`task_id` VARCHAR(64) NOT NULL COMMENT '名单动作任务唯一标识，用于幂等去重',"
                    + "`project_id` BIGINT DEFAULT NULL COMMENT '所属项目标识，关联 rule_project.id；0 表示全局资源',"
                    + "`root_trace_id` CHAR(36) DEFAULT NULL COMMENT '本次逻辑执行的根追踪标识',"
                    + "`rule_code` VARCHAR(128) DEFAULT NULL COMMENT '规则编码快照',"
                    + "`rule_version` VARCHAR(32) DEFAULT NULL COMMENT '执行时的规则业务版本号',"
                    + "`revision_id` VARCHAR(64) DEFAULT NULL COMMENT '规则修订标识，关联 rule_revision.id',"
                    + "`artifact_digest` CHAR(64) DEFAULT NULL COMMENT '决策制品的 SHA-256 摘要',"
                    + "`changed_count` INT NOT NULL DEFAULT 0 COMMENT '已实际变更的名单记录数量',"
                    + "`action_source` JSON DEFAULT NULL COMMENT '规则名单动作来源快照，含触发规则ID与追踪ID、实验组及根规则执行结果',"
                    + "`create_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '记录创建时间',"
                    + "PRIMARY KEY (`task_id`)"
                    + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='异步名单动作幂等回执'");
        }
        ensureUtf8mb4Table("rule_list_action_receipt");
        addColumnIfMissing("rule_list_action_receipt", "action_source", "`action_source` JSON DEFAULT NULL COMMENT '规则名单动作来源快照，含触发规则ID与追踪ID、实验组及根规则执行结果'");
        addColumnIfMissing("rule_list_action_receipt", "root_trace_id", "`root_trace_id` CHAR(36) DEFAULT NULL COMMENT '本次逻辑执行的根追踪标识'");
        addColumnIfMissing("rule_list_action_receipt", "rule_code", "`rule_code` VARCHAR(128) DEFAULT NULL COMMENT '规则编码快照'");
        addColumnIfMissing("rule_list_action_receipt", "rule_version", "`rule_version` VARCHAR(32) DEFAULT NULL COMMENT '执行时的规则业务版本号'");
        addColumnIfMissing("rule_list_action_receipt", "revision_id", "`revision_id` VARCHAR(64) DEFAULT NULL COMMENT '规则修订标识，关联 rule_revision.id'");
        addColumnIfMissing("rule_list_action_receipt", "artifact_digest", "`artifact_digest` CHAR(64) DEFAULT NULL COMMENT '决策制品的 SHA-256 摘要'");
        addColumnIfMissing("rule_list_record_log", "task_id", "`task_id` VARCHAR(64) DEFAULT NULL COMMENT '规则名单动作任务ID'");
        addColumnIfMissing("rule_list_record_log", "action_source", "`action_source` JSON DEFAULT NULL COMMENT '规则名单动作来源快照，含触发规则ID与追踪ID、实验组及根规则执行结果'");
        addColumnIfMissing("rule_list_record_log", "root_trace_id", "`root_trace_id` CHAR(36) DEFAULT NULL COMMENT '规则根追踪 ID'");
        addColumnIfMissing("rule_list_record_log", "rule_code", "`rule_code` VARCHAR(128) DEFAULT NULL COMMENT '规则编码'");
        addColumnIfMissing("rule_list_record_log", "rule_version", "`rule_version` VARCHAR(32) DEFAULT NULL COMMENT '规则版本'");
        addColumnIfMissing("rule_list_record_log", "revision_id", "`revision_id` VARCHAR(64) DEFAULT NULL COMMENT '规则修订ID'");
        addColumnIfMissing("rule_list_record_log", "artifact_digest", "`artifact_digest` CHAR(64) DEFAULT NULL COMMENT '规则制品摘要'");
    }

    /** 核对匹配名单时使用的索引。供 {@code ensureRuntimeSchema} 使用。 */
    private void ensureListIndexes() {
        addIndexIfMissing("rule_list_record", "idx_list_record_content_status",
                "`list_id`,`item_content`,`status`");
        addIndexIfMissing("rule_list_record", "idx_list_record_effective_lookup",
                "`list_id`,`status`,`effective_time`,`expire_time`");
        addIndexIfMissing("rule_list_record_log", "idx_list_log_task_trace",
                "`task_id`,`root_trace_id`,`create_time`");
    }

    /** 检查名单批量变更及其明细表。供 {@code ensureRuntimeSchema} 使用。 */
    private void ensureListChangeBatchSchema() {
        if (!tableExists("rule_list_change_batch")) {
            jdbcTemplate.execute("CREATE TABLE `rule_list_change_batch` ("
                    + "`id` BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',"
                    + "`list_id` BIGINT NOT NULL COMMENT '名单库ID',"
                    + "`source_type` VARCHAR(16) NOT NULL COMMENT '来源：SINGLE/IMPORT',"
                    + "`status` VARCHAR(32) NOT NULL COMMENT '批次状态',"
                    + "`total_count` INT NOT NULL DEFAULT 0 COMMENT '总行数',"
                    + "`add_count` INT NOT NULL DEFAULT 0 COMMENT '新增数',"
                    + "`update_count` INT NOT NULL DEFAULT 0 COMMENT '更新数',"
                    + "`delete_count` INT NOT NULL DEFAULT 0 COMMENT '删除数',"
                    + "`duplicate_count` INT NOT NULL DEFAULT 0 COMMENT '重复数',"
                    + "`invalid_count` INT NOT NULL DEFAULT 0 COMMENT '无效数',"
                    + "`content_digest` CHAR(64) NOT NULL COMMENT '规范化批次内容SHA-256',"
                    + "`approval_request_id` BIGINT DEFAULT NULL COMMENT '审批申请ID',"
                    + "`created_by` VARCHAR(64) NOT NULL COMMENT '创建人',"
                    + "`applied_by` VARCHAR(64) DEFAULT NULL COMMENT '应用人',"
                    + "`applied_time` DATETIME DEFAULT NULL COMMENT '应用时间',"
                    + "`terminal_message` VARCHAR(512) DEFAULT NULL COMMENT '终止或失败说明',"
                    + "`create_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',"
                    + "`update_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',"
                    + "PRIMARY KEY (`id`),"
                    + "KEY `idx_list_change_batch_list_status` (`list_id`, `status`),"
                    + "KEY `idx_list_change_batch_approval` (`approval_request_id`)"
                    + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='名单变更暂存批次'"
            );
        }
        ensureUtf8mb4Table("rule_list_change_batch");
        if (!tableExists("rule_list_change_item")) {
            jdbcTemplate.execute("CREATE TABLE `rule_list_change_item` ("
                    + "`id` BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',"
                    + "`batch_id` BIGINT NOT NULL COMMENT '变更批次ID',"
                    + "`source_row` INT NOT NULL COMMENT '来源行号',"
                    + "`operation` VARCHAR(16) DEFAULT NULL COMMENT '操作：ADD/UPDATE/DELETE',"
                    + "`target_record_id` BIGINT DEFAULT NULL COMMENT '目标生效记录ID',"
                    + "`item_type` VARCHAR(32) DEFAULT NULL COMMENT '名单内容类型',"
                    + "`item_content` VARCHAR(512) DEFAULT NULL COMMENT '名单内容',"
                    + "`effective_time` DATETIME DEFAULT NULL COMMENT '生效时间',"
                    + "`expire_time` DATETIME DEFAULT NULL COMMENT '失效时间',"
                    + "`reason` VARCHAR(512) DEFAULT NULL COMMENT '原因',"
                    + "`remark` VARCHAR(512) DEFAULT NULL COMMENT '备注',"
                    + "`target_status` TINYINT DEFAULT NULL COMMENT '目标状态',"
                    + "`validation_status` VARCHAR(16) NOT NULL COMMENT '行校验结果：VALID=有效，DUPLICATE=重复，INVALID=无效',"
                    + "`validation_message` VARCHAR(512) DEFAULT NULL COMMENT '校验信息',"
                    + "`baseline_digest` CHAR(64) DEFAULT NULL COMMENT '目标记录基线SHA-256',"
                    + "`create_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',"
                    + "PRIMARY KEY (`id`),"
                    + "UNIQUE KEY `uk_list_change_item_row` (`batch_id`, `source_row`),"
                    + "KEY `idx_list_change_item_batch_status` (`batch_id`, `validation_status`),"
                    + "KEY `idx_list_change_item_target` (`target_record_id`)"
                    + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='名单变更暂存明细'"
            );
        }
        if (columnExists("rule_list_change_item", "row_number")
                && !columnExists("rule_list_change_item", "source_row")) {
            jdbcTemplate.execute("ALTER TABLE `rule_list_change_item` "
                    + "CHANGE COLUMN `row_number` `source_row` INT NOT NULL "
                    + "COMMENT '来源行号'");
        }
        ensureUtf8mb4Table("rule_list_change_item");
    }

    /** 复核分流实验和分组存储结构。供 {@code ensureRuntimeSchema} 使用。 */
    private void ensureExperimentTables() {
        if (!tableExists("rule_experiment")) {
            jdbcTemplate.execute("CREATE TABLE `rule_experiment` ("
                    + "`id` BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',"
                    + "`project_id` BIGINT DEFAULT NULL COMMENT '所属项目ID',"
                    + "`project_code` VARCHAR(128) DEFAULT NULL COMMENT '所属项目编码',"
                    + "`experiment_code` VARCHAR(128) NOT NULL COMMENT '实验编码',"
                    + "`experiment_name` VARCHAR(128) NOT NULL COMMENT '实验名称',"
                    + "`description` VARCHAR(512) DEFAULT NULL COMMENT '说明',"
                    + "`routing_mode` VARCHAR(32) NOT NULL DEFAULT 'RATIO' COMMENT '分流方式',"
                    + "`routing_error_policy` VARCHAR(16) NOT NULL DEFAULT 'FALLBACK' COMMENT '生产分流异常策略：FALLBACK执行兜底组，PAUSE保留订单等待修复后恢复',"
                    + "`test_routing_mode` VARCHAR(32) NOT NULL DEFAULT 'CONDITION' COMMENT '测试组分流方式',"
                    + "`condition_rule_code` VARCHAR(128) DEFAULT NULL COMMENT '条件分流规则编码',"
                    + "`request_key_path` LONGTEXT DEFAULT NULL COMMENT '请求唯一键路径或组合表达式JSON',"
                    + "`test_exclusive` TINYINT NOT NULL DEFAULT 1 COMMENT '测试组是否互斥',"
                    + "`status` TINYINT NOT NULL DEFAULT 1 COMMENT '状态',"
                    + "`create_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',"
                    + "`update_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',"
                    + "PRIMARY KEY (`id`),"
                    + "UNIQUE KEY `uk_experiment_code` (`experiment_code`),"
                    + "KEY `idx_experiment_project` (`project_id`),"
                    + "KEY `idx_experiment_status` (`status`)"
                    + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='分流实验定义表'");
        }
        ensureUtf8mb4Table("rule_experiment");
        ensureLongTextColumn("rule_experiment", "request_key_path", true, "请求唯一键路径或组合表达式JSON");
        addColumnIfMissing("rule_experiment", "routing_error_policy", "`routing_error_policy` VARCHAR(16) NOT NULL DEFAULT 'FALLBACK' COMMENT '生产分流异常策略：FALLBACK执行兜底组，PAUSE保留订单等待修复后恢复'");
        addColumnIfMissing("rule_experiment", "test_routing_mode",
                "`test_routing_mode` VARCHAR(32) NOT NULL DEFAULT 'CONDITION' COMMENT '测试组分流方式' AFTER `routing_mode`");
        addColumnIfMissing("rule_experiment", "input_validation_config",
                "`input_validation_config` JSON DEFAULT NULL COMMENT '实验输入字段校验绑定JSON' AFTER `request_key_path`");
        if (!tableExists("rule_experiment_group")) {
            jdbcTemplate.execute("CREATE TABLE `rule_experiment_group` ("
                    + "`id` BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',"
                    + "`experiment_id` BIGINT NOT NULL COMMENT '实验ID',"
                    + "`group_code` VARCHAR(128) NOT NULL COMMENT '组编码',"
                    + "`group_name` VARCHAR(128) NOT NULL COMMENT '组名称',"
                    + "`group_type` VARCHAR(32) NOT NULL COMMENT '组类型',"
                    + "`rule_code` VARCHAR(128) NOT NULL COMMENT '执行规则编码',"
                    + "`traffic_ratio` DECIMAL(8,4) NOT NULL DEFAULT 0.0000 COMMENT '比例分流权重',"
                    + "`condition_value` VARCHAR(128) DEFAULT NULL COMMENT '条件分流返回值',"
                    + "`condition_expression` LONGTEXT DEFAULT NULL COMMENT '条件分流命中表达式',"
                    + "`condition_config` LONGTEXT DEFAULT NULL COMMENT '可视化条件配置JSON',"
                    + "`invoke_external_source` TINYINT NOT NULL DEFAULT 0 COMMENT '测试组是否实际调用外数接口：0=否，1=是',"
                    + "`status` TINYINT NOT NULL DEFAULT 1 COMMENT '状态',"
                    + "`sort_order` INT NOT NULL DEFAULT 0 COMMENT '排序',"
                    + "`create_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',"
                    + "`update_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',"
                    + "PRIMARY KEY (`id`),"
                    + "UNIQUE KEY `uk_experiment_group_code` (`experiment_id`, `group_code`),"
                    + "KEY `idx_experiment_group_type` (`experiment_id`, `group_type`, `status`)"
                    + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='分流实验组表'");
        }
        ensureUtf8mb4Table("rule_experiment_group");
        ensureLongTextColumn("rule_experiment_group", "condition_expression", true, "条件分流命中表达式");
        ensureLongTextColumn("rule_experiment_group", "condition_config", true, "可视化条件配置JSON");
        addColumnIfMissing("rule_experiment_group", "version_mode", "`version_mode` VARCHAR(16) DEFAULT 'LATEST' COMMENT '规则调用版本策略'");
        addColumnIfMissing("rule_experiment_group", "version_binding_id", "`version_binding_id` BIGINT DEFAULT NULL COMMENT '规则业务版本绑定ID'");
        addColumnIfMissing("rule_experiment_group", "condition_config",
                "`condition_config` LONGTEXT DEFAULT NULL COMMENT '可视化条件配置JSON' AFTER `condition_expression`");
        if (!tableExists("rule_experiment_execution_log")) {
            jdbcTemplate.execute("CREATE TABLE `rule_experiment_execution_log` ("
                    + "`id` BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',"
                    + "`experiment_id` BIGINT NOT NULL COMMENT '实验ID',"
                    + "`experiment_code` VARCHAR(128) NOT NULL COMMENT '实验编码',"
                    + "`request_key` VARCHAR(128) DEFAULT NULL COMMENT '请求唯一键',"
                    + "`stage` VARCHAR(32) NOT NULL COMMENT '阶段',"
                    + "`group_id` BIGINT DEFAULT NULL COMMENT '实验组ID',"
                    + "`group_code` VARCHAR(128) DEFAULT NULL COMMENT '实验组编码',"
                    + "`group_name` VARCHAR(128) DEFAULT NULL COMMENT '实验组名称',"
                    + "`group_type` VARCHAR(32) DEFAULT NULL COMMENT '实验组类型',"
                    + "`rule_code` VARCHAR(128) DEFAULT NULL COMMENT '执行规则编码',"
                    + "`route_reason` VARCHAR(512) DEFAULT NULL COMMENT '分流原因',"
                    + "`success` TINYINT NOT NULL DEFAULT 1 COMMENT '执行结果',"
                    + "`input_params` LONGTEXT DEFAULT NULL COMMENT '分流实验组解析后的完整输入参数，JSON格式',"
                    + "`output_result` LONGTEXT DEFAULT NULL COMMENT '分流实验组的完整业务执行结果，JSON格式',"
                    + "`trace_info` LONGTEXT DEFAULT NULL COMMENT '执行轨迹',"
                    + "`error_message` VARCHAR(1024) DEFAULT NULL COMMENT '错误信息',"
                    + "`execute_time_ms` BIGINT DEFAULT NULL COMMENT '执行耗时',"
                    + "`create_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '执行时间',"
                    + "PRIMARY KEY (`id`),"
                    + "KEY `idx_exp_log_request` (`experiment_id`, `request_key`, `stage`),"
                    + "KEY `idx_exp_log_group` (`group_id`, `create_time`),"
                    + "KEY `idx_exp_log_create` (`create_time`)"
                    + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='分流实验执行明细表'");
        }
        ensureUtf8mb4Table("rule_experiment_execution_log");
    }

    /** 检查模块调用日志表。供 {@code ensureRuntimeSchema} 使用。 */
    private void ensureRuntimeCallLogTable() {
        if (!tableExists("rule_runtime_call_log")) {
            jdbcTemplate.execute("CREATE TABLE `rule_runtime_call_log` ("
                    + "`id` BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',"
                    + "`module_type` VARCHAR(32) NOT NULL COMMENT '模块类型：DATASOURCE/DATABASE/LIST/MODEL',"
                    + "`action_type` VARCHAR(64) NOT NULL COMMENT '动作类型：API_INVOKE/AUTH_TEST/QUERY/EXECUTE等',"
                    + "`project_id` BIGINT DEFAULT NULL COMMENT '项目ID',"
                    + "`project_code` VARCHAR(128) DEFAULT NULL COMMENT '项目编码',"
                    + "`datasource_id` BIGINT DEFAULT NULL COMMENT '外数数据源ID',"
                    + "`request_id` VARCHAR(128) DEFAULT NULL COMMENT '调用方请求ID',"
                    + "`target_ref_id` BIGINT DEFAULT NULL COMMENT '目标配置ID',"
                    + "`target_code` VARCHAR(128) DEFAULT NULL COMMENT '目标编码',"
                    + "`target_name` VARCHAR(128) DEFAULT NULL COMMENT '目标名称',"
                     + "`model_version` INT DEFAULT NULL COMMENT '模型业务执行版本',"
                     + "`model_digest` CHAR(64) DEFAULT NULL COMMENT '模型文件摘要',"
                     + "`configuration_digest` CHAR(64) DEFAULT NULL COMMENT '模型配置摘要',"
                     + "`configured_provider` VARCHAR(16) DEFAULT NULL COMMENT '模型配置设备',"
                     + "`effective_provider` VARCHAR(16) DEFAULT NULL COMMENT '模型实际设备',"
                     + "`execution_status` VARCHAR(32) DEFAULT NULL COMMENT '模型执行状态',"
                    + "`success` TINYINT NOT NULL DEFAULT 1 COMMENT '是否成功',"
                    + "`request_method` VARCHAR(16) DEFAULT NULL COMMENT '请求方法',"
                    + "`request_url` VARCHAR(1024) DEFAULT NULL COMMENT '请求地址',"
                    + "`request_headers` TEXT DEFAULT NULL COMMENT '请求头JSON（敏感值脱敏）',"
                    + "`request_params` LONGTEXT DEFAULT NULL COMMENT '请求入参JSON',"
                    + "`request_body` LONGTEXT DEFAULT NULL COMMENT '请求体JSON或文本',"
                    + "`trace_steps` LONGTEXT DEFAULT NULL COMMENT '外数调用阶段链路JSON，仅保存脱敏分析副本',"
                    + "`response_status` INT DEFAULT NULL COMMENT '响应状态码',"
                    + "`response_body` LONGTEXT DEFAULT NULL COMMENT '响应内容JSON或文本',"
                    + "`error_type` VARCHAR(128) DEFAULT NULL COMMENT '异常类型',"
                    + "`error_message` VARCHAR(2048) DEFAULT NULL COMMENT '错误信息',"
                    + "`cost_time_ms` BIGINT DEFAULT NULL COMMENT '耗时毫秒',"
                    + "`create_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '发生时间',"
                    + "PRIMARY KEY (`id`),"
                    + "KEY `idx_runtime_log_module_time` (`module_type`, `create_time`),"
                    + "KEY `idx_runtime_log_target_time` (`target_ref_id`, `create_time`),"
                    + "KEY `idx_runtime_log_success` (`success`, `create_time`)"
                    + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='运行时调用诊断日志表'");
        }
        addColumnIfMissing("rule_runtime_call_log", "request_success",
                "`request_success` TINYINT DEFAULT NULL COMMENT '按接口响应条件树判断的请求成功标记' AFTER `success`");
        addColumnIfMissing("rule_runtime_call_log", "model_version",
                "`model_version` INT DEFAULT NULL COMMENT '模型业务执行版本' AFTER `target_name`");
        addColumnIfMissing("rule_runtime_call_log", "model_digest",
                "`model_digest` CHAR(64) DEFAULT NULL COMMENT '模型文件摘要' AFTER `model_version`");
        addColumnIfMissing("rule_runtime_call_log", "configuration_digest",
                "`configuration_digest` CHAR(64) DEFAULT NULL COMMENT '模型配置摘要' AFTER `model_digest`");
        addColumnIfMissing("rule_runtime_call_log", "configured_provider",
                "`configured_provider` VARCHAR(16) DEFAULT NULL COMMENT '模型配置设备' AFTER `configuration_digest`");
        addColumnIfMissing("rule_runtime_call_log", "effective_provider",
                "`effective_provider` VARCHAR(16) DEFAULT NULL COMMENT '模型实际设备' AFTER `configured_provider`");
        addColumnIfMissing("rule_runtime_call_log", "execution_status",
                "`execution_status` VARCHAR(32) DEFAULT NULL COMMENT '模型执行状态' AFTER `effective_provider`");
        addColumnIfMissing("rule_runtime_call_log", "found",
                "`found` TINYINT DEFAULT NULL COMMENT '按计费条件树判断的查得标记' AFTER `request_success`");
        addColumnIfMissing("rule_runtime_call_log", "provider_request",
                "`provider_request` TINYINT DEFAULT NULL COMMENT '是否实际向外部供应商发起请求' AFTER `found`");
        addColumnIfMissing("rule_runtime_call_log", "cache_status",
                "`cache_status` VARCHAR(32) DEFAULT NULL COMMENT '缓存状态' AFTER `provider_request`");
        addColumnIfMissing("rule_runtime_call_log", "cache_key",
                "`cache_key` VARCHAR(160) DEFAULT NULL COMMENT '脱敏后的缓存键摘要' AFTER `cache_status`");
        addColumnIfMissing("rule_runtime_call_log", "datasource_id",
                "`datasource_id` BIGINT DEFAULT NULL COMMENT '外数数据源ID' AFTER `project_code`");
        addColumnIfMissing("rule_runtime_call_log", "request_id",
                "`request_id` VARCHAR(128) DEFAULT NULL COMMENT '调用方请求ID' AFTER `datasource_id`");
        addColumnIfMissing("rule_runtime_call_log", "call_id",
                "`call_id` CHAR(36) DEFAULT NULL COMMENT '一次逻辑外数调用ID，重试共用' AFTER `trace_id`");
        addColumnIfMissing("rule_runtime_call_log", "attempt_no",
                "`attempt_no` INT DEFAULT NULL COMMENT '本次实际上游请求序号' AFTER `cache_key`");
        addColumnIfMissing("rule_runtime_call_log", "circuit_state",
                "`circuit_state` VARCHAR(32) DEFAULT NULL COMMENT '熔断状态' AFTER `attempt_no`");
        addColumnIfMissing("rule_runtime_call_log", "token_cache_status",
                "`token_cache_status` VARCHAR(32) DEFAULT NULL COMMENT 'Token缓存状态' AFTER `circuit_state`");
        addColumnIfMissing("rule_runtime_call_log", "error_type",
                "`error_type` VARCHAR(128) DEFAULT NULL COMMENT '异常类型' AFTER `response_body`");
        addColumnIfMissing("rule_runtime_call_log", "raw_request_body",
                "`raw_request_body` LONGTEXT DEFAULT NULL COMMENT '原始请求体，仅受控接口返回' AFTER `request_body`");
        addColumnIfMissing("rule_runtime_call_log", "raw_request_metadata",
                "`raw_request_metadata` LONGTEXT DEFAULT NULL COMMENT '原始请求留存策略元数据JSON' AFTER `raw_request_body`");
        addColumnIfMissing("rule_runtime_call_log", "original_request_body",
                "`original_request_body` LONGTEXT DEFAULT NULL COMMENT '供应商实际收到的原始请求体，受控接口返回' AFTER `raw_request_metadata`");
        addColumnIfMissing("rule_runtime_call_log", "trace_steps",
                "`trace_steps` LONGTEXT DEFAULT NULL COMMENT '外数调用阶段链路JSON，仅保存脱敏分析副本' AFTER `original_request_body`");
        addColumnIfMissing("rule_runtime_call_log", "raw_response_body",
                "`raw_response_body` LONGTEXT DEFAULT NULL COMMENT '上游原始响应体，仅受控接口返回' AFTER `response_body`");
        addColumnIfMissing("rule_runtime_call_log", "raw_response_metadata",
                "`raw_response_metadata` LONGTEXT DEFAULT NULL COMMENT '原始响应留存策略元数据JSON' AFTER `raw_response_body`");
        addColumnIfMissing("rule_runtime_call_log", "original_response_body",
                "`original_response_body` LONGTEXT DEFAULT NULL COMMENT '供应商实际返回的原始响应体，受控接口返回' AFTER `raw_response_metadata`");
        if (!indexExists("rule_runtime_call_log", "idx_runtime_call_id")) {
            jdbcTemplate.execute("ALTER TABLE `rule_runtime_call_log` ADD KEY `idx_runtime_call_id` (`call_id`)");
        }
        ensureUtf8mb4Table("rule_runtime_call_log");
    }

    /** 检查分流实验引用规则的字段结构。供 {@code ensureRuntimeSchema} 使用。 */
    private void ensureExperimentRuleReferenceSchema() {
        if (!tableExists("rule_experiment_group")) return;
        addColumnIfMissing("rule_experiment_group", "rule_id",
                "`rule_id` BIGINT DEFAULT NULL COMMENT '执行规则定义ID' AFTER `group_type`");
        if (!indexExists("rule_experiment_group", "idx_experiment_group_rule")) {
            jdbcTemplate.execute("ALTER TABLE `rule_experiment_group` ADD KEY `idx_experiment_group_rule` (`rule_id`)");
        }
    }

    /** 核对执行追踪的存储结构。供 {@code ensureRuntimeSchema} 使用。 */
    private void ensureTraceSchema() {
        if (!tableExists("rule_trace_registry")) {
            jdbcTemplate.execute("CREATE TABLE `rule_trace_registry` ("
                    + "`trace_id` CHAR(36) NOT NULL COMMENT '全局唯一追踪 ID',"
                    + "`trace_type` CHAR(2) NOT NULL COMMENT '追踪类型：TB=决策表，TR=决策树，DF=决策流，RS=规则集，CT=交叉表，SC=评分卡，AC=复杂交叉表，AS=复杂评分卡，QL=脚本，AP=外数接口，DB=数据库，SF=远程文件，LS=名单，MD=模型，EX=实验',"
                    + "`scope_type` CHAR(1) NOT NULL COMMENT '追踪作用域：G=全局，P=项目级',"
                    + "`scope_code` CHAR(4) NOT NULL COMMENT '四位三十六进制作用域码；全局为 0000，项目级由项目标识编码',"
                    + "`project_id` BIGINT DEFAULT NULL COMMENT '项目ID',"
                    + "`resource_type` VARCHAR(32) NOT NULL COMMENT '追踪资源类型：RULE=规则，DATASOURCE=外数接口，DATABASE=数据库，SFTP=远程文件，LIST=名单，MODEL=模型，EXPERIMENT=实验',"
                    + "`resource_id` BIGINT DEFAULT NULL COMMENT '资源ID',"
                    + "`resource_code` VARCHAR(128) DEFAULT NULL COMMENT '资源编码快照',"
                    + "`parent_trace_id` CHAR(36) DEFAULT NULL COMMENT '父规则追踪 ID',"
                    + "`create_time` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',"
                    + "PRIMARY KEY (`trace_id`),"
                    + "KEY `idx_trace_parent` (`parent_trace_id`),"
                    + "KEY `idx_trace_resource` (`resource_type`, `resource_id`, `create_time`)"
                    + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='全局Trace编号注册表'");
        }
        ensureUtf8mb4Table("rule_trace_registry");
        if (tableExists("rule_project")) {
            addColumnIfMissing("rule_project", "trace_scope_code",
                    "`trace_scope_code` CHAR(4) DEFAULT NULL COMMENT 'Trace项目作用域码' AFTER `project_code`");
            backfillProjectTraceCodes();
            if (!indexExists("rule_project", "uk_project_trace_scope")) {
                jdbcTemplate.execute("ALTER TABLE `rule_project` ADD UNIQUE KEY `uk_project_trace_scope` (`trace_scope_code`)");
            }
        }
        addTraceColumns("rule_execution_log", false);
        addTraceColumns("rule_runtime_call_log", true);
        if (tableExists("rule_experiment_execution_log")) {
            addColumnIfMissing("rule_experiment_execution_log", "config_digest",
                    "`config_digest` CHAR(64) DEFAULT NULL COMMENT '实验配置摘要'");
            addIndexIfMissing("rule_experiment_execution_log", "idx_exp_log_replay",
                    "`experiment_id`, `group_id`, `request_key`, `config_digest`, `stage`");
            addColumnIfMissing("rule_experiment_execution_log", "experiment_trace_id",
                    "`experiment_trace_id` CHAR(36) DEFAULT NULL COMMENT '本次分流实验Trace ID' AFTER `experiment_code`");
            addColumnIfMissing("rule_experiment_execution_log", "child_trace_id",
                    "`child_trace_id` CHAR(36) DEFAULT NULL COMMENT '实际执行组规则Trace ID' AFTER `experiment_trace_id`");
            if (!indexExists("rule_experiment_execution_log", "idx_exp_trace")) {
                jdbcTemplate.execute("ALTER TABLE `rule_experiment_execution_log` ADD INDEX `idx_exp_trace` (`experiment_trace_id`, `child_trace_id`)");
            }
        }
    }

    /**
     * 添加执行追踪所需的字段。供 {@code ensureTraceSchema} 使用。
     *
     * @param table 目标表
     * @param runtimeCall 是否资源调用
     */
    private void addTraceColumns(String table, boolean runtimeCall) {
        if (!tableExists(table)) return;
        addColumnIfMissing(table, "trace_id",
                "`trace_id` CHAR(36) DEFAULT NULL COMMENT '全局唯一Trace ID' AFTER `id`");
        if (runtimeCall) {
            addColumnIfMissing(table, "rule_trace_id",
                    "`rule_trace_id` CHAR(36) DEFAULT NULL COMMENT '发起调用的规则Trace ID' AFTER `trace_id`");
        }
        String indexName = runtimeCall ? "idx_runtime_trace" : "idx_execution_trace";
        if (!indexExists(table, indexName)) {
            String columns = runtimeCall ? "`trace_id`, `rule_trace_id`" : "`trace_id`, `create_time`";
            jdbcTemplate.execute("ALTER TABLE `" + table + "` ADD INDEX `" + indexName + "` (" + columns + ")");
        }
    }

    /** 检查项目访问凭据及其授权关系。供 {@code ensureRuntimeSchema} 使用。 */
    private void ensureProjectAuthSchema() {
        if (!tableExists("rule_project_auth")) {
            jdbcTemplate.execute("CREATE TABLE `rule_project_auth` ("
                    + "`id` BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',"
                    + "`project_id` BIGINT NOT NULL COMMENT '所属项目ID',"
                    + "`auth_code` VARCHAR(128) NOT NULL COMMENT '鉴权配置编码',"
                    + "`auth_name` VARCHAR(128) NOT NULL COMMENT '鉴权配置名称',"
                    + "`auth_type` VARCHAR(32) NOT NULL COMMENT '鉴权类型',"
                    + "`lookup_key` CHAR(64) NOT NULL COMMENT '凭据定位摘要',"
                    + "`identifier_ciphertext` TEXT DEFAULT NULL COMMENT '凭据标识密文',"
                    + "`secret_ciphertext` TEXT NOT NULL COMMENT '凭据密文',"
                    + "`config_json` JSON DEFAULT NULL COMMENT '非敏感鉴权配置',"
                    + "`access_policy_json` JSON DEFAULT NULL COMMENT 'IP/Host、QPS、并发和总超时策略',"
                    + "`async_access_log_enabled` TINYINT NOT NULL DEFAULT 1 COMMENT '是否异步记录访问日志',"
                    + "`token_ttl_seconds` INT NOT NULL DEFAULT 7200 COMMENT '临时Token有效秒数',"
                    + "`token_grace_seconds` INT NOT NULL DEFAULT 600 COMMENT '临时Token宽限秒数',"
                    + "`status` TINYINT NOT NULL DEFAULT 1 COMMENT '状态：0-停用，1-启用',"
                    + "`create_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',"
                    + "`update_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',"
                    + "PRIMARY KEY (`id`),"
                    + "UNIQUE KEY `uk_project_auth_code` (`auth_code`),"
                    + "UNIQUE KEY `uk_project_auth_lookup` (`lookup_key`),"
                    + "KEY `idx_project_auth_project` (`project_id`, `status`),"
                    + "KEY `idx_project_auth_type` (`auth_type`, `status`)"
                    + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='项目鉴权配置表'");
        }
        if (!tableExists("rule_project_auth_token")) {
            jdbcTemplate.execute("CREATE TABLE `rule_project_auth_token` ("
                    + "`id` BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',"
                    + "`project_id` BIGINT NOT NULL COMMENT '所属项目ID',"
                    + "`auth_id` BIGINT NOT NULL COMMENT '来源鉴权配置ID',"
                    + "`token_code` VARCHAR(128) NOT NULL COMMENT 'Token展示编码',"
                    + "`lookup_key` CHAR(64) NOT NULL COMMENT 'Token定位摘要',"
                    + "`token_ciphertext` TEXT NOT NULL COMMENT 'Token密文',"
                    + "`issued_time` DATETIME NOT NULL COMMENT '签发时间',"
                    + "`expire_time` DATETIME NOT NULL COMMENT '正常到期时间',"
                    + "`grace_expire_time` DATETIME NOT NULL COMMENT '宽限截止时间',"
                    + "`last_used_time` DATETIME DEFAULT NULL COMMENT '最后使用时间',"
                    + "`revoked_time` DATETIME DEFAULT NULL COMMENT '撤销时间',"
                    + "`status` TINYINT NOT NULL DEFAULT 1 COMMENT '状态：0-撤销，1-有效',"
                    + "`create_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',"
                    + "`update_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',"
                    + "PRIMARY KEY (`id`),"
                    + "UNIQUE KEY `uk_project_auth_token_code` (`token_code`),"
                    + "UNIQUE KEY `uk_project_auth_token_lookup` (`lookup_key`),"
                    + "KEY `idx_project_auth_token_auth` (`auth_id`, `status`),"
                    + "KEY `idx_project_auth_token_project` (`project_id`, `status`)"
                    + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='项目临时访问Token表'");
        }
        if (!tableExists("rule_auth_access_log")) {
            jdbcTemplate.execute("CREATE TABLE `rule_auth_access_log` ("
                    + "`id` BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',"
                    + "`project_id` BIGINT DEFAULT NULL COMMENT '项目ID',"
                    + "`project_code` VARCHAR(128) DEFAULT NULL COMMENT '项目编码快照',"
                    + "`auth_id` BIGINT DEFAULT NULL COMMENT '鉴权配置ID',"
                    + "`auth_code` VARCHAR(128) DEFAULT NULL COMMENT '鉴权配置编码快照',"
                    + "`auth_type` VARCHAR(32) DEFAULT NULL COMMENT '鉴权类型快照',"
                    + "`token_id` BIGINT DEFAULT NULL COMMENT '临时Token ID',"
                    + "`token_code` VARCHAR(128) DEFAULT NULL COMMENT '临时Token编码快照',"
                    + "`auth_phase` VARCHAR(16) DEFAULT NULL COMMENT '鉴权阶段：DIRECT/VALID/GRACE',"
                    + "`request_method` VARCHAR(16) DEFAULT NULL COMMENT '请求方法',"
                    + "`request_uri` VARCHAR(1024) DEFAULT NULL COMMENT '请求路径',"
                    + "`request_id` VARCHAR(128) DEFAULT NULL COMMENT '请求ID',"
                    + "`client_ip` VARCHAR(64) DEFAULT NULL COMMENT '客户端IP',"
                    + "`success` TINYINT NOT NULL DEFAULT 1 COMMENT '是否成功',"
                    + "`failure_reason` VARCHAR(512) DEFAULT NULL COMMENT '失败原因',"
                    + "`create_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '发生时间',"
                    + "PRIMARY KEY (`id`),"
                    + "KEY `idx_auth_access_project_time` (`project_id`, `create_time`),"
                    + "KEY `idx_auth_access_auth_time` (`auth_id`, `create_time`),"
                    + "KEY `idx_auth_access_token_time` (`token_id`, `create_time`),"
                    + "KEY `idx_auth_access_success_time` (`success`, `create_time`)"
                    + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='项目鉴权访问日志表'");
        }

        addColumnIfMissing("rule_project_auth", "access_policy_json",
                "`access_policy_json` JSON DEFAULT NULL COMMENT 'IP/Host、QPS、并发和总超时策略' AFTER `config_json`");
        addColumnIfMissing("rule_project_auth", "async_access_log_enabled",
                "`async_access_log_enabled` TINYINT NOT NULL DEFAULT 1 COMMENT '是否异步记录访问日志' AFTER `access_policy_json`");

        addAuthAttributionColumns("rule_execution_log", "create_time", true);
        addAuthAttributionColumns("rule_billing_record", "occur_time", true);
        addColumnIfMissing("rule_billing_record", "root_trace_id",
                "`root_trace_id` CHAR(36) DEFAULT NULL COMMENT '规则根Trace ID' AFTER `target_ref_id`");
        addColumnIfMissing("rule_billing_record", "billing_dedup_key",
                "`billing_dedup_key` CHAR(64) DEFAULT NULL COMMENT '引擎计费幂等键摘要，仅根Trace计费记录使用' AFTER `root_trace_id`");
        addColumnIfMissing("rule_billing_record", "attempt_no",
                "`attempt_no` INT DEFAULT NULL COMMENT '逻辑执行恢复尝试次数'");
        addIndexIfMissing("rule_billing_record", "idx_billing_record_root_trace",
                "`root_trace_id`, `occur_time`");
        if (tableExists("rule_billing_record")
                && !indexExists("rule_billing_record", "uk_billing_record_dedup_key")) {
            jdbcTemplate.execute("ALTER TABLE `rule_billing_record` ADD UNIQUE KEY `uk_billing_record_dedup_key` (`billing_dedup_key`)");
        }
        addAuthAttributionColumns("rule_billing_summary", "summary_date", false);
        ensureBillingSummaryAuthUniqueKey();
        if (tableExists("rule_experiment_execution_log")) {
            addColumnIfMissing("rule_experiment_execution_log", "root_trace_id",
                    "`root_trace_id` CHAR(36) DEFAULT NULL COMMENT '外层规则根Trace ID' AFTER `experiment_trace_id`");
            addIndexIfMissing("rule_experiment_execution_log", "idx_exp_root_trace",
                    "`root_trace_id`, `create_time`");
        }
    }

    /** 检查控制台账户、角色与权限的关联表。供 {@code ensureRuntimeSchema} 使用。 */
    private void ensureConsoleRbacSchema() {
        ensureTablesFromSchema(CONSOLE_RBAC_TABLES);
        if (tableExists("console_user")) {
            addColumnIfMissing("console_user", "email",
                    "`email` VARCHAR(256) DEFAULT NULL COMMENT '注册及找回密码邮箱'");
            addColumnIfMissing("console_user", "email_verified_at",
                    "`email_verified_at` DATETIME DEFAULT NULL COMMENT '邮箱验证时间'");
            addColumnIfMissing("console_user", "registration_status",
                    "`registration_status` VARCHAR(16) NOT NULL DEFAULT 'ACTIVE' COMMENT '注册状态：PENDING/ACTIVE'");
            addColumnIfMissing("console_user", "registration_source",
                    "`registration_source` VARCHAR(16) NOT NULL DEFAULT 'ADMIN' COMMENT '账户来源：ADMIN/SELF_REGISTER'");
            backfillRegistration();
        }
    }

    /** 检查审批申请、事件和版本记录的表结构。供 {@code ensureRuntimeSchema} 使用。 */
    private void ensureGovernanceSchema() {
        ensureTablesFromSchema(GOVERNANCE_TABLES);
        addColumnIfMissing("governance_dependency_snapshot", "version_selection_json",
                "`version_selection_json` LONGTEXT DEFAULT NULL COMMENT '固定版本原始引用；NULL为最新版'");
        addIndexIfMissing("governance_approval_request", "idx_governance_request_resource",
                "`resource_type`, `resource_id`, `id`");
        addColumnIfMissing("governance_approval_request", "restore_mode",
                "`restore_mode` VARCHAR(16) DEFAULT NULL COMMENT '历史恢复方式 NEW/REUSE'");
        addColumnIfMissing("governance_approval_request", "publish_mode", "`publish_mode` VARCHAR(16) DEFAULT NULL COMMENT '发布方式：NEW=新建业务版本，OVERWRITE=覆盖指定业务版本'");
        addColumnIfMissing("governance_approval_request", "target_version_id", "`target_version_id` BIGINT DEFAULT NULL COMMENT '目标规则业务版本绑定标识，关联 rule_version_binding.id'");
        addColumnIfMissing("governance_approval_request", "expected_target_snapshot_id", "`expected_target_snapshot_id` BIGINT DEFAULT NULL COMMENT '预期目标版本的快照标识，用于检测并发覆盖'");
        addColumnIfMissing("governed_resource_version", "deleted", "`deleted` TINYINT NOT NULL DEFAULT 0 COMMENT '是否已逻辑删除：0=未删除，1=已删除'");
        addColumnIfMissing("rule_billing_record", "rule_id", "`rule_id` BIGINT DEFAULT NULL COMMENT '规则定义标识，关联 rule_definition.id'");
        addColumnIfMissing("rule_billing_record", "rule_version", "`rule_version` INT DEFAULT NULL COMMENT '执行时的规则业务版本号'");
        addColumnIfMissing("rule_billing_record", "revision_id", "`revision_id` BIGINT DEFAULT NULL COMMENT '规则修订标识，关联 rule_revision.id'");
        addColumnIfMissing("rule_billing_record", "artifact_digest", "`artifact_digest` VARCHAR(64) DEFAULT NULL COMMENT '决策制品的 SHA-256 摘要'");
        addColumnIfMissing("governed_resource_version", "business_version",
                "`business_version` INT DEFAULT NULL COMMENT '业务版本号，可复用；version_no为快照序号'");
        for (String table : List.of("rule_function_version", "rule_experiment_version")) {
            addColumnIfMissing(table, "business_version", "`business_version` INT DEFAULT NULL COMMENT '业务版本号'");
        }
    }

    /**
     * 根据统一结构文件补齐指定表。供 {@code ensureRuntimeSchema} 使用。
     *
     * @param tableNames 表名称
     */
    private void ensureTablesFromSchema(List<String> tableNames) {
        String schema;
        try {
            schema = readSchema();
        } catch (IOException e) {
            throw new IllegalStateException("无法读取控制台权限数据库结构", e);
        }
        for (String table : tableNames) {
            if (tableExists(table)) continue;
            Pattern pattern = Pattern.compile(
                    "CREATE TABLE IF NOT EXISTS\\s+`" + Pattern.quote(table) + "`[\\s\\S]*?;",
                    Pattern.CASE_INSENSITIVE);
            Matcher matcher = pattern.matcher(schema);
            if (!matcher.find()) {
                throw new IllegalStateException("schema.sql 缺少表定义: " + table);
            }
            String ddl = matcher.group().replaceFirst(
                    "(?i)CREATE TABLE IF NOT EXISTS", "CREATE TABLE");
            jdbcTemplate.execute(ddl);
        }
    }

    /** 检查规则对外接口契约列。供 {@code ensureRuntimeSchema} 使用。 */
    private void ensureOpenApiContractColumns() {
        if (tableExists("rule_definition_content")) {
            addColumnIfMissing("rule_definition_content", "open_api_config_json",
                    "`open_api_config_json` LONGTEXT DEFAULT NULL COMMENT '对外规则接口草稿配置JSON' AFTER `script_mode`");
        }
        if (tableExists("rule_definition_version")) {
            addColumnIfMissing("rule_definition_version", "open_api_config_json",
                    "`open_api_config_json` LONGTEXT DEFAULT NULL COMMENT '对外规则接口版本快照JSON' AFTER `compiled_type`");
        }
        if (tableExists("rule_published")) {
            addColumnIfMissing("rule_published", "open_api_config_json",
                    "`open_api_config_json` LONGTEXT DEFAULT NULL COMMENT '当前已发布对外规则接口配置JSON' AFTER `model_json`");
        }
    }

    /** 核对接口测试用例存储结构。供 {@code ensureRuntimeSchema} 使用。 */
    private void ensureApiDocScenarioSchema() {
        if (!tableExists("rule_api_doc_scenario")) {
            jdbcTemplate.execute("CREATE TABLE `rule_api_doc_scenario` ("
                    + "`id` BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',"
                    + "`definition_id` BIGINT NOT NULL COMMENT '规则定义ID',"
                    + "`scenario_name` VARCHAR(128) NOT NULL COMMENT '场景名称',"
                    + "`description` VARCHAR(512) DEFAULT NULL COMMENT '场景说明',"
                    + "`request_json` LONGTEXT NOT NULL COMMENT '完整请求报文',"
                    + "`response_json` LONGTEXT NOT NULL COMMENT '完整响应报文',"
                    + "`response_source` VARCHAR(16) NOT NULL DEFAULT 'MANUAL' COMMENT '响应来源：MANUAL=手工填写，EXECUTED=实际执行采集',"
                    + "`outer_code` INT DEFAULT NULL COMMENT '平台外层响应码',"
                    + "`business_code_path` VARCHAR(256) DEFAULT NULL COMMENT '内层业务码路径',"
                    + "`business_code` VARCHAR(256) DEFAULT NULL COMMENT '内层业务码展示值',"
                    + "`rule_version` INT NOT NULL COMMENT '保存时规则版本',"
                    + "`revision_id` BIGINT DEFAULT NULL COMMENT '测试场景绑定的规则修订ID',"
                    + "`artifact_digest` CHAR(64) DEFAULT NULL COMMENT '测试场景绑定的不可变制品摘要',"
                    + "`include_in_doc` TINYINT NOT NULL DEFAULT 0 COMMENT '是否纳入接口文档：0=否，1=是',"
                    + "`sort_order` INT NOT NULL DEFAULT 0 COMMENT '展示顺序',"
                    + "`status` TINYINT NOT NULL DEFAULT 1 COMMENT '状态：0-停用，1-启用',"
                    + "`create_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',"
                    + "`update_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',"
                    + "PRIMARY KEY (`id`),"
                    + "UNIQUE KEY `uk_api_doc_scenario_name` (`definition_id`, `scenario_name`),"
                    + "KEY `idx_api_doc_scenario_export` (`definition_id`, `status`, `include_in_doc`, `sort_order`),"
                    + "KEY `idx_api_doc_scenario_revision` (`definition_id`, `revision_id`)"
                    + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='规则 API 文档测试场景'");
            return;
        }
        ensureLongTextColumn("rule_api_doc_scenario", "request_json", "完整请求报文");
        ensureLongTextColumn("rule_api_doc_scenario", "response_json", "完整响应报文");
        addColumnIfMissing("rule_api_doc_scenario", "revision_id",
                "`revision_id` BIGINT DEFAULT NULL COMMENT '测试场景绑定的规则修订ID'");
        addColumnIfMissing("rule_api_doc_scenario", "artifact_digest",
                "`artifact_digest` CHAR(64) DEFAULT NULL COMMENT '测试场景绑定的不可变制品摘要'");
        if (!indexExists("rule_api_doc_scenario", "idx_api_doc_scenario_revision")) {
            jdbcTemplate.execute("ALTER TABLE `rule_api_doc_scenario` ADD KEY `idx_api_doc_scenario_revision` (`definition_id`, `revision_id`)");
        }
    }

    /**
     * 为记录补充调用身份归属字段。供 {@code ensureProjectAuthSchema} 使用。
     *
     * @param table 目标表
     * @param timeColumn 时间列
     * @param includeToken 是否包含令牌
     */
    private void addAuthAttributionColumns(String table, String timeColumn, boolean includeToken) {
        if (!tableExists(table)) return;
        addColumnIfMissing(table, "auth_id", "`auth_id` BIGINT DEFAULT NULL COMMENT '鉴权配置ID'");
        addColumnIfMissing(table, "auth_code", "`auth_code` VARCHAR(128) DEFAULT NULL COMMENT '鉴权配置编码快照'");
        addColumnIfMissing(table, "auth_type", "`auth_type` VARCHAR(32) DEFAULT NULL COMMENT '鉴权类型快照'");
        if (includeToken) {
            addColumnIfMissing(table, "token_id", "`token_id` BIGINT DEFAULT NULL COMMENT '临时Token ID'");
            addColumnIfMissing(table, "token_code", "`token_code` VARCHAR(128) DEFAULT NULL COMMENT '临时Token编码快照'");
            addColumnIfMissing(table, "auth_phase", "`auth_phase` VARCHAR(16) DEFAULT NULL COMMENT '鉴权阶段'");
        }
        String indexName = "idx_" + table.replace("rule_", "") + "_auth";
        if (!indexExists(table, indexName)) {
            String columns = includeToken
                    ? "`auth_id`, `token_id`, `" + timeColumn + "`"
                    : "`auth_id`, `" + timeColumn + "`";
            jdbcTemplate.execute("ALTER TABLE `" + table + "` ADD INDEX `" + indexName + "` (" + columns + ")");
        }
    }

    /** 核对计费汇总唯一索引是否包含鉴权账户维度。供 {@code ensureProjectAuthSchema} 使用。 */
    private void ensureBillingSummaryAuthUniqueKey() {
        String table = "rule_billing_summary";
        String index = "uk_billing_summary_key";
        if (!tableExists(table)) return;
        List<String> expected = Arrays.asList("actor_user_id", "summary_date", "project_id", "project_code", "billing_code",
                "billing_target", "target_ref_id", "auth_id", "currency");
        String definition = "ADD UNIQUE KEY `" + index
                + "` (`actor_user_id`, `summary_date`, `project_id`, `project_code`, `billing_code`, `billing_target`, `target_ref_id`, `auth_id`, `currency`)";
        if (!indexExists(table, index)) {
            jdbcTemplate.execute("ALTER TABLE `" + table + "` " + definition);
        } else if (!sameColumns(indexColumns(table, index), expected)) {
            jdbcTemplate.execute("ALTER TABLE `" + table + "` DROP INDEX `" + index + "`, " + definition);
        }
    }

    /** 核对外部数据库连接配置。供 {@code ensureRuntimeSchema} 使用。 */
    private void ensureDbDatasourceConnectionColumns() {
        String table = "rule_db_datasource";
        if (!tableExists(table)) return;
        addColumnIfMissing(table, "connection_mode",
                "`connection_mode` VARCHAR(32) NOT NULL DEFAULT 'DIRECT' COMMENT '连接方式：DIRECT-直连，SSH_TUNNEL-SSH隧道' AFTER `db_type`");
        addColumnIfMissing(table, "host",
                "`host` VARCHAR(256) DEFAULT NULL COMMENT '数据库主机（用于表单生成JDBC URL和SSH远端转发）' AFTER `connection_mode`");
        addColumnIfMissing(table, "port",
                "`port` INT DEFAULT NULL COMMENT '数据库端口' AFTER `host`");
        addColumnIfMissing(table, "database_name",
                "`database_name` VARCHAR(128) DEFAULT NULL COMMENT '数据库名/服务名' AFTER `port`");
        addColumnIfMissing(table, "jdbc_params",
                "`jdbc_params` VARCHAR(1024) DEFAULT NULL COMMENT 'JDBC扩展参数，不含前导问号' AFTER `database_name`");
        addColumnIfMissing(table, "ssh_host",
                "`ssh_host` VARCHAR(256) DEFAULT NULL COMMENT 'SSH堡垒机主机' AFTER `password`");
        addColumnIfMissing(table, "ssh_port",
                "`ssh_port` INT DEFAULT NULL COMMENT 'SSH堡垒机端口' AFTER `ssh_host`");
        addColumnIfMissing(table, "ssh_username",
                "`ssh_username` VARCHAR(128) DEFAULT NULL COMMENT 'SSH用户名' AFTER `ssh_port`");
        addColumnIfMissing(table, "ssh_password",
                "`ssh_password` VARCHAR(512) DEFAULT NULL COMMENT 'SSH密码' AFTER `ssh_username`");
        addColumnIfMissing(table, "ssh_private_key",
                "`ssh_private_key` TEXT DEFAULT NULL COMMENT 'SSH私钥内容' AFTER `ssh_password`");
        addColumnIfMissing(table, "ssh_passphrase",
                "`ssh_passphrase` VARCHAR(512) DEFAULT NULL COMMENT 'SSH私钥口令' AFTER `ssh_private_key`");
        addColumnIfMissing(table, "ssh_timeout_ms",
                "`ssh_timeout_ms` INT NOT NULL DEFAULT 10000 COMMENT 'SSH连接超时时间毫秒' AFTER `ssh_passphrase`");
    }

    /** 检查外数接口的缓存配置列。供 {@code ensureRuntimeSchema} 使用。 */
    private void ensureExternalApiCacheColumns() {
        String table = "rule_external_api_config";
        if (!tableExists(table)) return;
        addColumnIfMissing(table, "execution_config", "`execution_config` JSON DEFAULT NULL COMMENT '统一外数请求响应与多步链路配置'");
        addColumnIfMissing(table, "payload_capture_config",
                "`payload_capture_config` JSON DEFAULT NULL COMMENT '请求/响应诊断报文留存策略JSON' AFTER `request_script`");
        addColumnIfMissing(table, "response_cache_seconds",
                "`response_cache_seconds` INT NOT NULL DEFAULT 0 COMMENT '接口响应缓存秒数，0表示不缓存' AFTER `token_cache_seconds`");
        addColumnIfMissing(table, "response_cache_max_size",
                "`response_cache_max_size` INT NOT NULL DEFAULT 10000 COMMENT '响应缓存最大条数' AFTER `response_cache_seconds`");
        addColumnIfMissing(table, "response_cache_max_bytes",
                "`response_cache_max_bytes` INT NOT NULL DEFAULT 1048576 COMMENT '单条响应缓存最大字节数' AFTER `response_cache_max_size`");
        addColumnIfMissing(table, "response_cache_redis_enabled",
                "`response_cache_redis_enabled` TINYINT NOT NULL DEFAULT 0 COMMENT '是否启用Redis二级响应缓存' AFTER `response_cache_max_bytes`");
        addColumnIfMissing(table, "stale_cache_seconds",
                "`stale_cache_seconds` INT NOT NULL DEFAULT 0 COMMENT '允许使用过期缓存的秒数' AFTER `response_cache_redis_enabled`");
        addColumnIfMissing(table, "max_connections",
                "`max_connections` INT NOT NULL DEFAULT 100 COMMENT '该API最大连接数' AFTER `timeout_ms`");
        addColumnIfMissing(table, "async_timeout_ms",
                "`async_timeout_ms` INT NOT NULL DEFAULT 30000 COMMENT '异步提交后轮询/回调等待预算毫秒' AFTER `timeout_ms`");
        addColumnIfMissing(table, "max_connections_per_route",
                "`max_connections_per_route` INT NOT NULL DEFAULT 100 COMMENT '单路由最大连接数' AFTER `max_connections`");
        addColumnIfMissing(table, "connection_request_timeout_ms",
                "`connection_request_timeout_ms` INT NOT NULL DEFAULT 100 COMMENT '连接池取连接超时' AFTER `max_connections_per_route`");
        addColumnIfMissing(table, "connect_timeout_ms",
                "`connect_timeout_ms` INT NOT NULL DEFAULT 500 COMMENT '建立连接超时' AFTER `connection_request_timeout_ms`");
        addColumnIfMissing(table, "read_timeout_ms",
                "`read_timeout_ms` INT NOT NULL DEFAULT 3000 COMMENT '读取响应超时' AFTER `connect_timeout_ms`");
        addColumnIfMissing(table, "idle_connection_timeout_seconds",
                "`idle_connection_timeout_seconds` INT NOT NULL DEFAULT 30 COMMENT '空闲连接清理秒数' AFTER `read_timeout_ms`");
        addColumnIfMissing(table, "connection_ttl_seconds",
                "`connection_ttl_seconds` INT NOT NULL DEFAULT 300 COMMENT '连接最大存活秒数' AFTER `idle_connection_timeout_seconds`");
        addColumnIfMissing(table, "qps_limit",
                "`qps_limit` DECIMAL(18,6) DEFAULT NULL COMMENT 'API每秒请求数限制' AFTER `connection_ttl_seconds`");
        addColumnIfMissing(table, "burst_capacity",
                "`burst_capacity` INT DEFAULT NULL COMMENT 'API突发容量' AFTER `qps_limit`");
        addColumnIfMissing(table, "max_concurrent",
                "`max_concurrent` INT NOT NULL DEFAULT 50 COMMENT 'API最大并发数' AFTER `burst_capacity`");
        addColumnIfMissing(table, "concurrent_wait_timeout_ms",
                "`concurrent_wait_timeout_ms` INT NOT NULL DEFAULT 0 COMMENT '等待并发许可毫秒数' AFTER `max_concurrent`");
        addColumnIfMissing(table, "token_refresh_ahead_seconds",
                "`token_refresh_ahead_seconds` INT NOT NULL DEFAULT 60 COMMENT 'Token提前刷新秒数' AFTER `concurrent_wait_timeout_ms`");
        addColumnIfMissing(table, "token_refresh_on_unauthorized",
                "`token_refresh_on_unauthorized` TINYINT NOT NULL DEFAULT 1 COMMENT '401或403是否刷新Token' AFTER `token_refresh_ahead_seconds`");
        addColumnIfMissing(table, "token_failure_condition",
                "`token_failure_condition` JSON DEFAULT NULL COMMENT 'Token鉴权失败条件' AFTER `token_refresh_on_unauthorized`");
        addColumnIfMissing(table, "token_log_enabled",
                "`token_log_enabled` TINYINT NOT NULL DEFAULT 1 COMMENT '是否记录Token动作日志' AFTER `token_refresh_on_unauthorized`");
        addColumnIfMissing(table, "retry_non_idempotent",
                "`retry_non_idempotent` TINYINT NOT NULL DEFAULT 0 COMMENT '是否允许非幂等HTTP方法重试' AFTER `retry_count`");
        addColumnIfMissing(table, "retry_status_codes",
                "`retry_status_codes` VARCHAR(256) DEFAULT '502,503,504' COMMENT '允许重试HTTP状态码' AFTER `retry_interval_ms`");
        addColumnIfMissing(table, "retry_on_connection_error",
                "`retry_on_connection_error` TINYINT NOT NULL DEFAULT 1 COMMENT '连接异常是否重试' AFTER `retry_status_codes`");
        addColumnIfMissing(table, "retry_on_timeout",
                "`retry_on_timeout` TINYINT NOT NULL DEFAULT 0 COMMENT '超时是否重试' AFTER `retry_on_connection_error`");
        addColumnIfMissing(table, "retry_condition",
                "`retry_condition` JSON DEFAULT NULL COMMENT '业务响应重试条件树JSON' AFTER `retry_on_timeout`");
        addColumnIfMissing(table, "retry_backoff_multiplier",
                "`retry_backoff_multiplier` DECIMAL(10,4) NOT NULL DEFAULT 2 COMMENT '重试退避倍数' AFTER `retry_condition`");
        addColumnIfMissing(table, "retry_max_interval_ms",
                "`retry_max_interval_ms` INT NOT NULL DEFAULT 1000 COMMENT '最大重试间隔' AFTER `retry_backoff_multiplier`");
        addColumnIfMissing(table, "circuit_breaker_enabled",
                "`circuit_breaker_enabled` TINYINT NOT NULL DEFAULT 1 COMMENT '是否启用熔断' AFTER `retry_max_interval_ms`");
        addColumnIfMissing(table, "circuit_failure_rate",
                "`circuit_failure_rate` INT NOT NULL DEFAULT 50 COMMENT '熔断失败率' AFTER `circuit_breaker_enabled`");
        addColumnIfMissing(table, "circuit_min_calls",
                "`circuit_min_calls` INT NOT NULL DEFAULT 20 COMMENT '熔断最小调用数' AFTER `circuit_failure_rate`");
        addColumnIfMissing(table, "circuit_window_size",
                "`circuit_window_size` INT NOT NULL DEFAULT 50 COMMENT '熔断窗口大小' AFTER `circuit_min_calls`");
        addColumnIfMissing(table, "circuit_open_seconds",
                "`circuit_open_seconds` INT NOT NULL DEFAULT 10 COMMENT '熔断打开秒数' AFTER `circuit_window_size`");
        addColumnIfMissing(table, "circuit_half_open_calls",
                "`circuit_half_open_calls` INT NOT NULL DEFAULT 5 COMMENT '半开探测调用数' AFTER `circuit_open_seconds`");
        if (columnExists(table, "content_type")) {
            jdbcTemplate.execute("ALTER TABLE `" + table + "` MODIFY COLUMN `content_type` VARCHAR(128) DEFAULT NULL COMMENT '请求Content-Type，空表示不主动设置'");
        }
        addColumnIfMissing(table, "response_cache_seconds",
                "`response_cache_seconds` INT NOT NULL DEFAULT 0 COMMENT '接口响应缓存秒数，0表示不缓存' AFTER `token_cache_seconds`");
        addColumnIfMissing(table, "cache_key_config",
                "`cache_key_config` JSON DEFAULT NULL COMMENT '缓存键组件配置JSON，组件按顺序且必须全部有值' AFTER `response_cache_seconds`");
        addColumnIfMissing(table, "success_condition",
                "`success_condition` JSON DEFAULT NULL COMMENT '请求成功响应条件树JSON' AFTER `cache_key_config`");
        addColumnIfMissing(table, "exception_condition",
                "`exception_condition` JSON DEFAULT NULL COMMENT '接口异常响应条件树JSON' AFTER `success_condition`");
        addColumnIfMissing(table, "request_script",
                "`request_script` LONGTEXT DEFAULT NULL COMMENT '请求发送前QLExpress处理脚本' AFTER `body_template`");
        addColumnIfMissing(table, "response_script",
                "`response_script` LONGTEXT DEFAULT NULL COMMENT '响应映射前QLExpress处理脚本' AFTER `response_mapping`");
        addColumnIfMissing(table, "billing_condition",
                "`billing_condition` JSON DEFAULT NULL COMMENT '计费条件JSON，空表示正常计费' AFTER `billing_item_code`");
        addColumnIfMissing(table, "async_result_mode",
                "`async_result_mode` VARCHAR(32) DEFAULT NULL COMMENT '异步结果获取方式：POLL/CALLBACK' AFTER `fallback_value`");
        addColumnIfMissing(table, "async_poll_config",
                "`async_poll_config` JSON DEFAULT NULL COMMENT '异步轮询配置JSON' AFTER `async_result_mode`");
        addColumnIfMissing(table, "async_callback_config",
                "`async_callback_config` JSON DEFAULT NULL COMMENT '异步回调配置JSON' AFTER `async_poll_config`");
        addColumnIfMissing(table, "test_sample_params",
                "`test_sample_params` JSON DEFAULT NULL COMMENT 'API调用测试样例JSON' AFTER `description`");
    }

    /** 结构化外数配置保留 JSON 类型，便于按路径查询；脚本和纯文本请求体仍使用 LONGTEXT。 */
    private void ensureExternalApiJsonColumns() {
        ensureJsonColumn("rule_external_datasource", "auth_config", "默认鉴权配置JSON");
        String table = "rule_external_api_config";
        if (!tableExists(table)) return;
        for (String column : new String[]{
                "execution_config", "header_config", "query_config", "request_mapping", "response_mapping",
                "payload_capture_config", "auth_api_config", "cache_key_config",
                "success_condition", "exception_condition", "token_failure_condition", "retry_condition",
                "async_poll_config", "async_callback_config", "billing_condition",
                "fallback_value", "test_sample_params"}) {
            ensureJsonColumn(table, column, "外数配置JSON");
        }
    }

    /** 检查模型字段表中需要移除的历史外键。供 {@code ensureRuntimeSchema} 使用。 */
    private void ensureModelFieldForeignKeysRemoved() {
        dropForeignKeyIfExists("rule_model_input_field", "fk_input_var");
        dropForeignKeyIfExists("rule_model_output_field", "fk_output_var");
    }

    /** 核对模型执行设备与运行配置字段。供 {@code ensureRuntimeSchema} 使用。 */
    private void ensureModelRuntimeColumns() {
        String table = "rule_model";
        if (!tableExists(table)) return;
        addColumnIfMissing(table, "preload_on_startup",
                "`preload_on_startup` TINYINT NOT NULL DEFAULT 0 COMMENT '服务启动时预加载：0-否，1-是' AFTER `model_config`");
        addColumnIfMissing(table, "execution_timeout_ms",
                "`execution_timeout_ms` INT NOT NULL DEFAULT 120000 COMMENT '单次模型执行超时时间（毫秒）' AFTER `preload_on_startup`");
    }

    /** 检查模型作用域与项目归属是否一致。供 {@code ensureRuntimeSchema} 使用。 */
    private void ensureModelScopeConsistency() {
        if (!tableExists("rule_model")) return;
        jdbcTemplate.execute("UPDATE `rule_model` SET `project_id` = NULL, `project_code` = NULL, `project_name` = NULL "
                + "WHERE `scope` = 'GLOBAL' AND (`project_id` IS NOT NULL OR `project_code` IS NOT NULL "
                + "OR `project_name` IS NOT NULL)");
    }

    /** 核对模型编码在作用域内的唯一性约束。供 {@code ensureRuntimeSchema} 使用。 */
    private void ensureModelCodeScopeKey() {
        String table = "rule_model";
        if (!tableExists(table)) return;
        if (!columnExists(table, "model_code_scope_key")) {
            jdbcTemplate.execute("ALTER TABLE `rule_model` ADD COLUMN `model_code_scope_key` VARCHAR(256) "
                    + "GENERATED ALWAYS AS (IF(`scope` = 'GLOBAL', CONCAT('GLOBAL:', `model_code`), "
                    + "CONCAT('PROJECT:', COALESCE(`project_id`, 0), ':', `model_code`))) STORED "
                    + "COMMENT '模型编码作用域唯一键' AFTER `model_code`");
        }
        if (indexExists(table, "uk_model_code")) {
            jdbcTemplate.execute("ALTER TABLE `rule_model` DROP INDEX `uk_model_code`");
        }
        if (!indexExists(table, "uk_model_code_scope")) {
            jdbcTemplate.execute("ALTER TABLE `rule_model` ADD UNIQUE KEY `uk_model_code_scope` (`model_code_scope_key`)");
        }
    }

    /** 检查数据对象字段的唯一索引。供 {@code ensureRuntimeSchema} 使用。 */
    private void ensureDataObjectFieldUniqueKey() {
        String table = "rule_data_object_field";
        if (!tableExists(table)) return;
        List<String> expected = Arrays.asList("object_id", "parent_field_id", "var_code");
        if (indexExists(table, "uk_object_var_code")) {
            List<String> actual = indexColumns(table, "uk_object_var_code");
            if (!sameColumns(actual, expected)) {
                jdbcTemplate.execute("ALTER TABLE `" + table + "` DROP INDEX `uk_object_var_code`");
            }
        }
        if (!indexExists(table, "uk_object_var_code")) {
            jdbcTemplate.execute("ALTER TABLE `" + table + "` ADD UNIQUE KEY `uk_object_var_code` (`object_id`, `parent_field_id`, `var_code`)");
        }
    }

    /** 检查数据对象字段对其他资源的绑定结构。供 {@code ensureRuntimeSchema} 使用。 */
    private void ensureDataObjectFieldReferenceSchema() {
        String table = "rule_data_object_field";
        if (!tableExists(table)) return;
        addColumnIfMissing(table, "source_path", "`source_path` VARCHAR(512) DEFAULT NULL COMMENT '外数响应字段取值路径'");
        addColumnIfMissing(table, "source_config", "`source_config` LONGTEXT DEFAULT NULL COMMENT '对象子字段外数入参覆盖'");
        addColumnIfMissing(table, "ref_variable_id",
                "`ref_variable_id` BIGINT DEFAULT NULL COMMENT '字段值直接引用的变量ID' AFTER `ref_object_id`");
        addIndexIfMissing(table, "idx_ref_variable_id", "`ref_variable_id`");
    }

    /** 核对看板查询使用的索引。供 {@code ensureRuntimeSchema} 使用。 */
    private void ensureDashboardIndexes() {
        addIndexIfMissing("rule_execution_log",
                "idx_dashboard_execution_time_project",
                "`create_time`, `project_code`");
        addIndexIfMissing("rule_execution_log",
                "idx_dashboard_execution_rule_time",
                "`project_code`, `rule_code`, `create_time`");
        addIndexIfMissing("rule_runtime_call_log",
                "idx_dashboard_runtime_project_module_action_time",
                "`module_type`, `action_type`, `provider_request`, "
                        + "`create_time`, `project_code`");
        addIndexIfMissing("rule_definition",
                "idx_dashboard_definition_project_status_scope",
                "`project_id`, `status`, `scope`");
        addIndexIfMissing("rule_billing_record",
                "idx_dashboard_billing_rule_time",
                "`rule_code`, `occur_time`, `project_code`");
    }

    /**
     * 缺少索引时再执行创建。供 {@code ensureListIndexes} 使用。
     *
     * @param tableName 数据库表名
     * @param indexName 索引名称
     * @param columns 业务列定义
     */
    private void addIndexIfMissing(String tableName,
                                   String indexName,
                                   String columns) {
        if (tableExists(tableName) && !indexExists(tableName, indexName)) {
            jdbcTemplate.execute("ALTER TABLE `" + tableName
                    + "` ADD INDEX `" + indexName + "` (" + columns + ")");
        }
    }

    /**
     * 判断当前库是否存在指定表。供 {@code addTraceColumns} 使用。
     *
     * @param tableName 数据库表名
     * @return 当前库是否存在指定表
     */
    private boolean tableExists(String tableName) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ?",
                Integer.class, tableName);
        return count != null && count > 0;
    }

    /**
     * 检查表内是否已有指定列。供 {@code ensureJsonColumn} 使用。
     *
     * @param tableName 数据库表名
     * @param columnName 数据库列名
     * @return 表内是否已有指定列
     */
    private boolean columnExists(String tableName, String columnName) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? AND COLUMN_NAME = ?",
                Integer.class, tableName, columnName);
        return count != null && count > 0;
    }

    /**
     * 检查列的数据类型是否符合要求。供 {@code ensureJsonColumn} 使用。
     *
     * @param tableName 数据库表名
     * @param columnName 数据库列名
     * @param dataType 数据类型
     * @return 列的数据类型是否符合要求
     */
    private boolean columnHasDataType(String tableName, String columnName, String dataType) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS "
                        + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? AND COLUMN_NAME = ? AND DATA_TYPE = ?",
                Integer.class, tableName, columnName, dataType);
        return count != null && count > 0;
    }

    /**
     * 将历史文本列适配到长文本存储。供 {@code ensureExperimentTables} 使用。
     *
     * @param tableName 数据库表名
     * @param columnName 数据库列名
     * @param comment 操作说明
     */
    private void ensureLongTextColumn(String tableName, String columnName, String comment) {
        ensureLongTextColumn(tableName, columnName, false, comment);
    }

    /**
     * 将历史文本列适配到长文本存储。供 {@code ensureExperimentTables} 使用。
     *
     * @param tableName 数据库表名
     * @param columnName 数据库列名
     * @param nullable 是否可空
     * @param comment 操作说明
     */
    private void ensureLongTextColumn(String tableName, String columnName,
                                      boolean nullable, String comment) {
        if (columnExists(tableName, columnName)
                && !columnHasDataType(tableName, columnName, "longtext")) {
            jdbcTemplate.execute("ALTER TABLE `" + tableName + "` MODIFY COLUMN `" + columnName
                    + "` LONGTEXT " + (nullable ? "DEFAULT NULL" : "NOT NULL")
                    + " COMMENT '" + comment + "'");
        }
    }

    /**
     * 检查并补齐JSON列。供 {@code ensureExternalApiJsonColumns} 使用。
     *
     * @param tableName 数据库表名
     * @param columnName 数据库列名
     * @param comment 操作说明
     */
    private void ensureJsonColumn(String tableName, String columnName, String comment) {
        if (!columnExists(tableName, columnName) || columnHasDataType(tableName, columnName, "json")) return;
        Integer invalid = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM `" + tableName + "` WHERE `" + columnName
                        + "` IS NOT NULL AND JSON_VALID(`" + columnName + "`) = 0",
                Integer.class);
        if (invalid != null && invalid > 0) {
            log.warn("外数配置列 {}.{} 存在 {} 条非法 JSON，保留原列类型并跳过 JSON 转换",
                    tableName, columnName, invalid);
            return;
        }
        jdbcTemplate.execute("ALTER TABLE `" + tableName + "` MODIFY COLUMN `" + columnName
                + "` JSON DEFAULT NULL COMMENT '" + comment + "'");
    }

    /**
     * 缺少字段时再执行添加。供 {@code addTraceColumns} 使用。
     *
     * @param tableName 数据库表名
     * @param columnName 数据库列名
     * @param definition 当前规则定义
     */
    private void addColumnIfMissing(String tableName, String columnName, String definition) {
        if (!columnExists(tableName, columnName)) {
            jdbcTemplate.execute("ALTER TABLE `" + tableName + "` ADD COLUMN " + definition);
        }
    }

    /**
     * 检查表的字符集是否为utf8mb4。供 {@code ensureListTables} 使用。
     *
     * @param tableName 数据库表名
     */
    private void ensureUtf8mb4Table(String tableName) {
        Integer needsConversion = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM information_schema.tables t
                WHERE t.table_schema=DATABASE() AND t.table_name=? AND (t.table_collation<>'utf8mb4_unicode_ci'
                    OR EXISTS (SELECT 1 FROM information_schema.columns c WHERE c.table_schema=t.table_schema
                        AND c.table_name=t.table_name AND c.collation_name<>'utf8mb4_unicode_ci' AND c.data_type<>'json'))
                """, Integer.class, tableName);
        if (Integer.valueOf(1).equals(needsConversion))
            jdbcTemplate.execute("ALTER TABLE `" + tableName + "` CONVERT TO CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci");
    }

    /**
     * 判断目标索引是否存在。供 {@code indexColumns} 使用。
     *
     * @param tableName 数据库表名
     * @param indexName 索引名称
     * @return 目标索引是否存在
     */
    private boolean indexExists(String tableName, String indexName) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM INFORMATION_SCHEMA.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? AND INDEX_NAME = ?",
                Integer.class, tableName, indexName);
        return count != null && count > 0;
    }

    /**
     * 按索引内顺序读取各列。供 {@code ensureRuleSetStatisticsSchema} 使用。
     *
     * @param tableName 数据库表名
     * @param indexName 索引名称
     * @return 索引列列表
     */
    private List<String> indexColumns(String tableName, String indexName) {
        if (!indexExists(tableName, indexName)) return Collections.emptyList();
        return jdbcTemplate.queryForList(
                "SELECT COLUMN_NAME FROM INFORMATION_SCHEMA.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? AND INDEX_NAME = ? ORDER BY SEQ_IN_INDEX",
                String.class, tableName, indexName);
    }

    /**
     * 比较索引列名及排列顺序。供 {@code ensureRuleSetStatisticsSchema} 使用。
     *
     * @param actual 实际值
     * @param expected 预期值
     * @return 满足条件时返回 true，否则返回 false
     */
    private boolean sameColumns(List<String> actual, List<String> expected) {
        if (actual == null || actual.size() != expected.size()) return false;
        for (int i = 0; i < expected.size(); i++) {
            if (!expected.get(i).equalsIgnoreCase(actual.get(i))) return false;
        }
        return true;
    }

    /**
     * 仅在历史外键存在时解除约束。供 {@code ensureModelFieldForeignKeysRemoved} 使用。
     *
     * @param tableName 数据库表名
     * @param constraintName 约束名称
     */
    private void dropForeignKeyIfExists(String tableName, String constraintName) {
        if (!tableExists(tableName)) return;
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLE_CONSTRAINTS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? AND CONSTRAINT_NAME = ? AND CONSTRAINT_TYPE = 'FOREIGN KEY'",
                Integer.class, tableName, constraintName);
        if (count != null && count > 0) {
            jdbcTemplate.execute("ALTER TABLE `" + tableName + "` DROP FOREIGN KEY `" + constraintName + "`");
        }
    }

}
