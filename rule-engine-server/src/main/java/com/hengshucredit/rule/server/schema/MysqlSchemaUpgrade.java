package com.hengshucredit.rule.server.schema;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static com.hengshucredit.rule.server.schema.MysqlTableDefinition.id;
import static com.hengshucredit.rule.server.schema.MysqlTableDefinition.keyword;

/**
 * 在持有升级锁的同一 MySQL 会话中，比对随包 schema.sql 声明的表、字段、索引及外键，应用可无损执行的变更后再次核验。
 */
public final class MysqlSchemaUpgrade {
    private static final Logger log = LoggerFactory.getLogger(MysqlSchemaUpgrade.class);
    private static final Pattern TABLE = Pattern.compile("(?is)^CREATE\\s+TABLE\\b.*");
    private static final Pattern SIZED = Pattern.compile("(varchar|varbinary|decimal)\\((\\d+)(?:,(\\d+))?\\)( unsigned)?");
    private static final String IDENT = "(?:`(?:``|[^`])+`|[a-zA-Z_][a-zA-Z0-9_$]*)";
    private static final Pattern FK = Pattern.compile("(?is)^CONSTRAINT\\s+" + IDENT
            + "\\s+FOREIGN\\s+KEY\\s*\\(([^()]*)\\)\\s+REFERENCES\\s+(" + IDENT + ")\\s*\\(([^()]*)\\)(.*)$");
    private static final Pattern RULE = Pattern.compile("(?i)\\s+ON\\s+(DELETE|UPDATE)\\s+(RESTRICT|NO\\s+ACTION|SET\\s+NULL|CASCADE)");
    private static final Set<String> LEGACY_API_JSON = Set.of("execution_config", "header_config", "query_config", "request_mapping",
            "response_mapping", "payload_capture_config", "auth_api_config", "cache_key_config", "success_condition", "exception_condition",
            "token_failure_condition", "retry_condition", "async_poll_config", "async_callback_config", "billing_condition", "fallback_value", "test_sample_params");
    private final Connection connection;
    private final String reference = "ts_schema_ref_" + UUID.randomUUID().toString().replace("-", "");
    private final Map<String, Contract> contracts = new LinkedHashMap<>();
    private final List<String> setup = new ArrayList<>(), finish = new ArrayList<>();
    private final List<Change> changes = new ArrayList<>(), constraints = new ArrayList<>();
    private String step = "读取更新包";
    private int applied;

    /**
     * 表字段在 MySQL 中的实际定义，结合建表语句和完整列信息判断变更是否无损。
     *
     * @param type 列类型及精度
     * @param collation 字符列排序规则
     * @param nullable 是否允许空值
     * @param initial 列默认值
     * @param extra 生成列、自增和自动更新时间等附加属性
     * @param ddl 数据库规范化的列定义片段
     */
    private record Column(String type, String collation, boolean nullable, String initial, String extra, String ddl) {
        /**
         * 根据 MySQL 列属性识别虚拟与存储生成列。
         *
         * @return 列由表达式生成时为 true
         */
        boolean generated() { return extra.contains("VIRTUAL GENERATED") || extra.contains("STORED GENERATED"); }
        /**
         * 从规范列定义中提取生成表达式，供升级前核对。
         *
         * @return 生成表达式及其声明，普通列为空串
         */
        String expression() {
            if (!generated()) return "";
            int start = keyword(ddl, "GENERATED");
            int end = keyword(ddl, extra.contains("STORED GENERATED") ? "STORED" : "VIRTUAL");
            return ddl.substring(start, end);
        }
        /**
         * 使用 MySQL 返回的建表定义及排序规则判断两列是否一致。
         *
         * @param other 待对照的列描述
         * @return 列定义与排序规则均相同时为 true
         */
        boolean equivalent(Column other) {
            // SHOW CREATE is canonical for both temporary and persistent tables. SHOW FULL COLUMNS
            // represents empty Extra and expression defaults differently for temporary tables.
            return ddl.equals(other.ddl) && Objects.equals(collation, other.collation);
        }
        /**
         * 提取自动升级不得改写的列属性，排除允许更新的默认值和自动时间戳。
         *
         * @return 需保持一致的列附加属性
         */
        String fixedAttributes() {
            // Defaults and ON UPDATE timestamps are schema-managed. Do not silently change identity,
            // visibility, storage or generation semantics.
            return "NULL".equals(extra) ? "" : extra.replace("DEFAULT_GENERATED", "").replaceAll("(?i)on update CURRENT_TIMESTAMP(?:\\(\\d*\\))?", "").trim();
        }
    }
    /**
     * 用当前数据库解析目标建表语句后形成的比对依据，供首次规划和变更复核重复使用。
     *
     * @param ddl 目标建表结构
     * @param storage 声明的存储与编码设置
     * @param comment 经数据库解析的表注释
     * @param columns 按名称索引的目标字段定义
     * @param indexes 按索引名定位的目标索引定义
     */
    private record Contract(MysqlTableDefinition ddl, MysqlTableDefinition.Storage storage, String comment,
                            Map<String, Column> columns, Map<String, String> indexes) { }
    /**
     * 当前库中同名对象的表级信息，用于识别视图冲突及存储设置变化。
     *
     * @param type 对象类别，如基本表或视图
     * @param engine 存储引擎
     * @param collation 表排序规则
     * @param comment 实际表注释
     * @param partitioned 是否启用分区
     */
    private record TableInfo(String type, String engine, String collation, String comment, boolean partitioned) { }
    /**
     * 已通过兼容性检查、计划在当前库执行的一次结构操作。
     *
     * @param object 目标表、列或约束名称
     * @param action 写入升级日志的变更说明
     * @param sql 实际执行的结构语句
     */
    private record Change(String object, String action, String sql) { }

    /**
     * 绑定已取得结构升级锁的数据库会话，每次升级创建独立实例。
     *
     * @param connection 本次升级及临时表比对共用的物理连接
     */
    public MysqlSchemaUpgrade(Connection connection) { this.connection = connection; }

    /**
     * 每个实例执行一次。用临时表规范目标定义，先升级表和索引再补外键，复核通过后初始化常量与视图。调用方持锁至数据初始化及提交完成。
     *
     * @param schema 随服务打包的完整 schema.sql 文本
     * @return 已实际应用的结构变更数
     * @throws SQLException 读取或应用数据库结构时发生 SQL 错误
     */
    public int run(String schema) throws SQLException {
        long start = System.nanoTime();
        String fingerprint;
        try {
            fingerprint = HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(schema.replace("\r\n", "\n").getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
        log.info("[SchemaUpgrade] 开始 database={} schemaSha256={}", connection.getCatalog(), fingerprint);
        try {
            Map<String, MysqlTableDefinition> tables = new LinkedHashMap<>();
            for (String sql : MysqlTableDefinition.statements(schema)) {
                if (TABLE.matcher(sql).matches()) {
                    var table = MysqlTableDefinition.parse(sql);
                    if (tables.putIfAbsent(table.name, table) != null) throw blocked(table.name, "schema 重复定义表");
                } else if (sql.matches("(?is)^SET\\s+(?:NAMES|CHARACTER_SET_CONNECTION)\\s+.*")) setup.add(sql);
                else if (sql.matches("(?is)^(?:INSERT|SET|PREPARE|EXECUTE|DEALLOCATE|CREATE OR REPLACE (?:SQL SECURITY INVOKER )?VIEW)\\s+.*"))
                    finish.add(sql);
                else throw blocked("schema.sql", "不支持的语句；表结构请写入 CREATE TABLE，数据迁移请使用版本脚本");
            }
            if (tables.isEmpty()) throw blocked("schema.sql", "没有表定义");
            for (String sql : setup) execute(sql);
            requireSafeSession();
            Map<String, TableInfo> live = tableInfo();
            for (var table : tables.values()) {
                step = "核对 " + table.name;
                var actual = live.get(table.name);
                if (actual != null && !"BASE TABLE".equals(actual.type)) throw blocked(table.name, "同名对象不是基本表");
                // Let the installed MySQL version normalize defaults, generated expressions, index prefixes
                // and collation, without creating a reference database or permanent comparison tables.
                String options = table.options;
                var storage = table.storage();
                if (actual != null && storage.collation() == null && matchesCharset(storage.charset(), actual.collation)) {
                    options += " COLLATE=" + actual.collation;
                }
                execute(table.create(reference, true, options));
                try {
                    var normalized = showDefinition(reference);
                    contracts.put(table.name, new Contract(table, storage, stringValue(storage.commentLiteral()),
                            columns(reference, normalized), normalized.indexes));
                } finally { execute("DROP TEMPORARY TABLE " + id(reference)); }
                if (contracts.size() % 25 == 0)
                    log.info("[SchemaUpgrade] 读取目标结构 {}/{} tables", contracts.size(), tables.size());
            }
            plan(live);
            int planned = changes.size() + constraints.size();
            log.info("[SchemaUpgrade] 比对完成 tables={} planned={}", tables.size(), planned);
            for (var change : changes) apply(change);
            for (var change : constraints) apply(change);
            if (planned > 0) {
                changes.clear(); constraints.clear();
                plan(tableInfo());
                if (!changes.isEmpty() || !constraints.isEmpty())
                    throw blocked("复核", "仍有未收敛的结构差异: " + (!changes.isEmpty() ? changes : constraints).get(0).object);
            }
            step = "初始化系统常量和视图";
            for (String sql : finish) execute(sql);
            log.info("[SchemaUpgrade] 结构就绪 database={} tables={} applied={} elapsedMs={}",
                    connection.getCatalog(), tables.size(), applied, elapsed(start));
            return applied;
        } catch (SQLException e) {
            // MySQL may put business values in "Duplicate entry" and conversion errors. Keep
            // the failing operation and vendor diagnostics in the startup exception, not the row.
            String reason = switch (e.getErrorCode()) {
                case 1062 -> "唯一键存在重复值";
                case 1451, 1452 -> "外键引用不完整或存在冲突";
                case 1044, 1142 -> "当前库权限不足（含 CREATE TEMPORARY TABLES）";
                case 1205, 1213 -> "数据库锁超时或死锁";
                default -> "请核对该对象的 DDL、数据与数据库权限";
            };
            String detail = step + ": " + reason + " (SQLState=" + e.getSQLState() + ", MySQL=" + e.getErrorCode() + ")";
            log.error("[SchemaUpgrade] 升级失败，停止启动 applied={} elapsedMs={} 原因={}", applied, elapsed(start), detail);
            throw new SQLException(detail, e.getSQLState(), e.getErrorCode());
        } catch (RuntimeException e) {
            log.error("[SchemaUpgrade] 升级失败，停止启动 step={} applied={} elapsedMs={} 原因={}", step, applied, elapsed(start), e.getMessage());
            throw e;
        }
    }

    /**
     * 确认当前会话启用严格模式、外键及唯一性检查，并使用受支持的引号与转义规则。
     *
     * @throws SQLException 读取或应用数据库结构时发生 SQL 错误
     */
    private void requireSafeSession() throws SQLException {
        try (var s = connection.createStatement(); var r = s.executeQuery("SELECT @@session.foreign_key_checks, @@session.unique_checks, @@session.sql_mode")) {
            r.next();
            String mode = r.getString(3);
            if (!r.getBoolean(1) || !r.getBoolean(2) || !(mode.contains("STRICT_TRANS_TABLES") || mode.contains("STRICT_ALL_TABLES"))
                    || mode.contains("NO_BACKSLASH_ESCAPES") || mode.contains("ANSI_QUOTES"))
                throw blocked("MySQL 会话", "需要严格 SQL 模式、外键和唯一性检查，以及标准 MySQL 引号与转义规则");
        }
    }

    /**
     * 按目标定义生成可无损应用的 DDL 计划，将外键延后处理，存在可能丢失数据的差异时中止。
     *
     * @param live 本轮从当前库读取的表级元数据
     * @throws SQLException 读取或应用数据库结构时发生 SQL 错误
     */
    private void plan(Map<String, TableInfo> live) throws SQLException {
        for (var contract : contracts.values()) {
            var target = contract.ddl;
            String table = target.name;
            step = "比对 " + table;
            var info = live.get(table);
            if (info == null) {
                changes.add(new Change(table, "建表", target.create(table, false, target.options)));
                target.foreignKeys.forEach((key, ddl) -> addForeign(table, key, ddl));
                continue;
            }
            String collate = contract.storage.collation();
            if (!info.engine.equalsIgnoreCase(contract.storage.engine()) || !matchesCharset(contract.storage.charset(), info.collation)
                    || collate != null && !collate.equalsIgnoreCase(info.collation)) throw blocked(table, "存储引擎、字符集或表排序规则不同");
            MysqlPartitionContract.verify(connection, target, info.partitioned);
            var actual = showDefinition(table);
            var existing = columns(table, actual);
            List<String> clauses = new ArrayList<>(), labels = new ArrayList<>();
            for (var entry : contract.columns.entrySet()) {
                String name = entry.getKey();
                var wanted = entry.getValue();
                var current = existing.get(name);
                boolean legacyRow = table.equals("rule_list_change_item") && name.equals("source_row") && existing.containsKey("row_number");
                if (legacyRow && current != null) throw blocked(table + "." + name, "新旧行号列同时存在，需确认数据归属");
                if (legacyRow) current = existing.get("row_number");
                String operation;
                if (current == null) {
                    if (!wanted.nullable && wanted.initial == null && !wanted.generated() && hasRows(table, null))
                        throw blocked(table + "." + name, "非空表新增必填列没有默认值，需要先回填");
                    operation = "ADD COLUMN ";
                } else {
                    if (!legacyRow && current.equivalent(wanted)) continue;
                    boolean compatibleType = (canWiden(current.type, wanted.type) && Objects.equals(current.collation, wanted.collation))
                            || compatibleLegacyPayload(table, name, current.type, wanted.type);
                    if (!compatibleType || !current.fixedAttributes().equals(wanted.fixedAttributes()) || !current.expression().equals(wanted.expression()))
                        throw blocked(table + "." + name, "列类型、排序规则、生成表达式或特殊属性不能无损转换 (" + current.type + " -> " + wanted.type + ")");
                    if (current.nullable && !wanted.nullable && hasRows(table, legacyRow ? "row_number" : name))
                        throw blocked(table + "." + name, "存在 NULL，需要先回填再改为必填");
                    operation = legacyRow ? "CHANGE COLUMN `row_number` " : "MODIFY COLUMN ";
                }
                clauses.add(operation + target.columns.get(name));
                labels.add(operation.trim() + " " + name);
            }
            for (var entry : contract.indexes.entrySet()) {
                String name = entry.getKey(), ddl = entry.getValue(), before = actual.indexes.get(name);
                if (ddl.equals(before)) continue;
                if (before != null) {
                    if ("PRIMARY".equals(name) || isUnique(before) != isUnique(ddl))
                        throw blocked(table + "." + name, "主键或索引唯一性变化");
                    clauses.add("DROP INDEX " + id(name));
                }
                clauses.add("ADD " + target.indexes.get(name));
                labels.add((before == null ? "新增索引 " : "替换索引 ") + name);
            }
            // Only these exact legacy constraints are retired: model I/O now uses ref_type,
            // and model_code uniqueness is scoped to a project. Leave operator-added keys alone.
            if (table.equals("rule_model") && contract.indexes.containsKey("uk_model_code_scope")
                    && !contract.indexes.containsKey("uk_model_code")
                    && "UNIQUE KEY `uk_model_code` (`model_code`)".equals(actual.indexes.get("uk_model_code"))) {
                clauses.add("DROP INDEX `uk_model_code`"); labels.add("移除历史全局模型编码索引");
            }
            String obsolete = switch (table) {
                case "rule_model_input_field" -> "fk_input_var";
                case "rule_model_output_field" -> "fk_output_var";
                default -> "";
            };
            if (actual.foreignKeys.containsKey(obsolete) && !target.foreignKeys.containsKey(obsolete)
                    && foreignForm(actual.foreignKeys.get(obsolete)).equals(new Foreign(List.of("var_id"), "rule_variable", List.of("id"), "SET NULL", "RESTRICT"))) {
                clauses.add("DROP FOREIGN KEY " + id(obsolete)); labels.add("移除历史变量单类型外键 " + obsolete);
            }
            if (!contract.comment.equals(info.comment)) {
                clauses.add("COMMENT=" + contract.storage.commentLiteral()); labels.add("更新表注释");
            }
            if (!clauses.isEmpty()) changes.add(new Change(table, String.join("; ", labels),
                    "ALTER TABLE " + id(table) + " " + String.join(", ", clauses)));
            for (var entry : target.foreignKeys.entrySet()) {
                String key = entry.getKey(), before = actual.foreignKeys.get(key);
                if (before == null) {
                    var wanted = foreignForm(entry.getValue());
                    for (var existingKey : actual.foreignKeys.entrySet()) {
                        if (!target.foreignKeys.containsKey(existingKey.getKey())
                                && foreignForm(existingKey.getValue()).columns.equals(wanted.columns))
                            throw blocked(table + "." + key, "相同列已有不同名称的外键 " + existingKey.getKey() + "，需核对引用语义");
                    }
                    addForeign(table, key, entry.getValue());
                }
                else if (!foreignForm(before).equals(foreignForm(entry.getValue())))
                    throw blocked(table + "." + key, "同名外键的引用目标或更新/删除规则不同");
            }
        }
    }

    /**
     * 用于比较约束语义的外键定义，保持复合键两端列的相同顺序。
     *
     * @param columns 当前表的外键列
     * @param parent 被引用的父表
     * @param referencedColumns 父表中依次对应的列
     * @param onDelete 删除父记录时的动作
     * @param onUpdate 更新父键时的动作
     */
    private record Foreign(List<String> columns, String parent, List<String> referencedColumns, String onDelete, String onUpdate) { }

    /**
     * 提取外键两端字段、引用表与删除和更新动作，把 NO ACTION 按 RESTRICT 比对。
     *
     * @param value 具名外键 DDL 片段
     * @return 可用于语义比较的外键定义
     */
    private static Foreign foreignForm(String value) {
        var fk = FK.matcher(value);
        if (!fk.matches()) throw blocked("外键", "不支持跨库或未命名的约束");
        String delete = "RESTRICT", update = "RESTRICT", suffix = fk.group(4).stripTrailing();
        var rule = RULE.matcher(suffix);
        for (int at = 0; at < suffix.length(); at = rule.end()) {
            if (!rule.region(at, suffix.length()).lookingAt()) throw blocked("外键", "不支持的引用动作");
            String action = rule.group(2).toUpperCase(Locale.ROOT).replaceAll("\\s+", " ").replace("NO ACTION", "RESTRICT");
            if ("DELETE".equalsIgnoreCase(rule.group(1))) delete = action; else update = action;
        }
        return new Foreign(keyColumns(fk.group(1)), MysqlTableDefinition.unquote(fk.group(2)), keyColumns(fk.group(3)), delete, update);
    }
    /**
     * 将组合外键的列清单拆成保序标识符。
     *
     * @param names 逗号分隔的列名
     * @return 去除反引号后的字段名列表
     */
    private static List<String> keyColumns(String names) {
        return java.util.Arrays.stream(names.split(",")).map(String::trim).map(MysqlTableDefinition::unquote).toList();
    }
    /**
     * 识别主键或唯一索引，防止自动替换时改变唯一性。
     *
     * @param ddl 规范化的索引定义
     * @return 定义包含唯一性约束时为 true
     */
    private static boolean isUnique(String ddl) { return ddl.startsWith("UNIQUE ") || ddl.startsWith("PRIMARY "); }

    /**
     * 将缺失外键加入第二阶段变更计划，等待被引用表和索引先就绪。
     *
     * @param table 所属表名
     * @param key 外键约束名
     * @param ddl 完整外键子句
     */
    private void addForeign(String table, String key, String ddl) {
        constraints.add(new Change(table + "." + key, "新增外键", "ALTER TABLE " + id(table) + " ADD " + ddl));
    }
    /**
     * 执行单个计划项，记录变更对象和耗时，成功后才递增计数。
     *
     * @param change 已完成兼容性核对的 DDL 变更
     * @throws SQLException 读取或应用数据库结构时发生 SQL 错误
     */
    private void apply(Change change) throws SQLException {
        step = change.object + " " + change.action;
        long begin = System.nanoTime();
        log.info("[SchemaUpgrade] 执行 object={} action={}", change.object, change.action);
        execute(change.sql);
        applied++;
        log.info("[SchemaUpgrade] 成功 object={} elapsedMs={}", change.object, elapsed(begin));
    }

    /**
     * 仅允许类型不变或可无损扩展，精度和整数位容量均不得缩小。
     *
     * @param from 当前数据库类型
     * @param to 目标类型
     * @return 现有列可安全扩展到目标类型时为 true
     */
    static boolean canWiden(String from, String to) {
        if (from.equals(to)) return true;
        var a = SIZED.matcher(from); var b = SIZED.matcher(to);
        if (a.matches() && b.matches() && a.group(1).equals(b.group(1)) && Objects.equals(a.group(4), b.group(4))) {
            int x = Integer.parseInt(a.group(2)), y = Integer.parseInt(b.group(2));
            int xs = a.group(3) == null ? 0 : Integer.parseInt(a.group(3)), ys = b.group(3) == null ? 0 : Integer.parseInt(b.group(3));
            return ys >= xs && y - ys >= x - xs;
        }
        if (from.endsWith(" unsigned") != to.endsWith(" unsigned")) return false;
        String first = from.replace(" unsigned", ""), last = to.replace(" unsigned", "");
        for (var family : List.of(List.of("tinyint", "smallint", "mediumint", "int", "bigint"),
                List.of("tinytext", "text", "mediumtext", "longtext"), List.of("tinyblob", "blob", "mediumblob", "longblob")))
            if (family.contains(first) && family.indexOf(last) > family.indexOf(first)) return true;
        return from.startsWith("varchar(") && (to.equals("mediumtext") || to.equals("longtext"));
    }

    /**
     * 读取当前会话可见的规范建表语句，用于比对正式表或临时参照表。
     *
     * @param name 待查看的表名
     * @return 解析后的表结构
     * @throws SQLException 读取或应用数据库结构时发生 SQL 错误
     */
    private MysqlTableDefinition showDefinition(String name) throws SQLException {
        try (var s = connection.createStatement(); var r = s.executeQuery("SHOW CREATE TABLE " + id(name))) {
            r.next(); return MysqlTableDefinition.parse(r.getString(2), true);
        }
    }
    /**
     * 用完整列元数据补充建表定义，跳过未显式声明的函数索引内部虚拟列。
     *
     * @param table 待查询表名
     * @param defs 当前表的规范建表定义
     * @return 按列名索引的可比较字段信息
     * @throws SQLException 读取或应用数据库结构时发生 SQL 错误
     */
    private Map<String, Column> columns(String table, MysqlTableDefinition defs) throws SQLException {
        Map<String, Column> out = new LinkedHashMap<>();
        try (var s = connection.createStatement(); var r = s.executeQuery("SHOW FULL COLUMNS FROM " + id(table))) {
            while (r.next()) {
                String name = r.getString("Field");
                // MySQL 的临时表把函数索引的内部生成列也列在 SHOW FULL COLUMNS 中。
                // SHOW CREATE 已将它表述为索引；显式声明的用户列继续按原定义核对。
                if (!defs.columns.containsKey(name) && name.startsWith("!hidden!")
                        && "VIRTUAL GENERATED".equals(r.getString("Extra"))) continue;
                out.put(name, new Column(r.getString("Type"), r.getString("Collation"), "YES".equals(r.getString("Null")),
                        r.getString("Default"), Objects.toString(r.getString("Extra"), ""), defs.columns.get(name)));
            }
        }
        return out;
    }
    /**
     * 查询当前连接库中的表、视图、存储引擎及分区信息。
     *
     * @return 以表名为键的实际结构信息
     * @throws SQLException 读取或应用数据库结构时发生 SQL 错误
     */
    private Map<String, TableInfo> tableInfo() throws SQLException {
        Map<String, TableInfo> out = new LinkedHashMap<>();
        try (var s = connection.createStatement(); var r = s.executeQuery("SELECT table_name,table_type,engine,table_collation,table_comment,create_options FROM information_schema.tables WHERE table_schema=DATABASE()")) {
            while (r.next()) out.put(r.getString(1), new TableInfo(r.getString(2), r.getString(3), r.getString(4), r.getString(5),
                    Objects.toString(r.getString(6), "").contains("partitioned")));
        }
        return out;
    }
    /**
     * 检查表中是否已有记录，或待改为非空的字段是否仍含空值。
     *
     * @param table 待检查表名
     * @param nullColumn 要检查空值的列名，null 时仅检查表是否非空
     * @return 存在符合条件的行时为 true
     * @throws SQLException 读取或应用数据库结构时发生 SQL 错误
     */
    private boolean hasRows(String table, String nullColumn) throws SQLException {
        try (var s = connection.createStatement(); var r = s.executeQuery("SELECT 1 FROM " + id(table)
                + (nullColumn == null ? "" : " WHERE " + id(nullColumn) + " IS NULL") + " LIMIT 1")) { return r.next(); }
    }
    /**
     * 仅允许约定的历史 JSON 与文本转换，文本转 JSON 前逐项检查已有数据合法性。
     *
     * @param table 历史业务表名
     * @param column 待转换字段名
     * @param from 当前类型
     * @param to 目标类型
     * @return 命中兼容情形且允许转换时为 true
     * @throws SQLException 读取或应用数据库结构时发生 SQL 错误
     */
    private boolean compatibleLegacyPayload(String table, String column, String from, String to) throws SQLException {
        if (table.equals("rule_api_doc_scenario") && Set.of("request_json", "response_json").contains(column))
            return "json".equals(from) && "longtext".equals(to);
        if (!"json".equals(to) || !(from.endsWith("text") || from.startsWith("varchar("))
                || !(table.equals("rule_external_api_config") && LEGACY_API_JSON.contains(column)
                || table.equals("rule_external_datasource") && column.equals("auth_config"))) return false;
        try (var s = connection.createStatement(); var r = s.executeQuery("SELECT 1 FROM " + id(table)
                + " WHERE " + id(column) + " IS NOT NULL AND NOT JSON_VALID(" + id(column) + ") LIMIT 1")) {
            if (r.next()) throw blocked(table + "." + column, "历史外数配置含非法 JSON，原值未修改");
        }
        return true;
    }
    /**
     * 使用当前 MySQL 会话解释表注释字面量，按实际文本比较。
     *
     * @param literal 从目标表定义提取的字符串字面量
     * @return 数据库解析后的注释
     * @throws SQLException 读取或应用数据库结构时发生 SQL 错误
     */
    private String stringValue(String literal) throws SQLException {
        try (var s = connection.createStatement(); var r = s.executeQuery("SELECT " + literal)) { r.next(); return r.getString(1); }
    }
    /**
     * 判断表排序规则是否属于声明的字符集。
     *
     * @param charset 声明的字符集
     * @param collation 实际排序规则
     * @return 排序规则以对应字符集前缀开始时为 true
     */
    private static boolean matchesCharset(String charset, String collation) {
        return collation != null && collation.toLowerCase(Locale.ROOT).startsWith(charset.toLowerCase(Locale.ROOT) + "_");
    }
    /**
     * 为无法无损自动处理的差异生成启动阻断提示。
     *
     * @param object 发生冲突的表、列或约束
     * @param reason 阻止自动处理的原因
     * @return 含对象、原因和处理建议的异常
     */
    static IllegalStateException blocked(String object, String reason) {
        return new IllegalStateException(object + ": " + reason + "；请在维护窗口备份并执行适用的显式迁移，再重启");
    }
    /**
     * 用当前升级连接执行已识别的初始化或结构语句。
     *
     * @param sql 已通过结构解析或由计划生成的 SQL
     * @throws SQLException 读取或应用数据库结构时发生 SQL 错误
     */
    private void execute(String sql) throws SQLException { try (var s = connection.createStatement()) { s.execute(sql); } }
    /**
     * 计算结构升级或单次 DDL 的耗时。
     *
     * @param start 由 System.nanoTime 取得的起始值
     * @return 经过的毫秒数
     */
    private static long elapsed(long start) { return (System.nanoTime() - start) / 1_000_000; }
}
