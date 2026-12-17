package com.hengshucredit.rule.server.security;

import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.core.conditions.AbstractWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.extension.plugins.inner.InnerInterceptor;
import org.apache.ibatis.executor.Executor;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.mapping.SqlCommandType;
import org.apache.ibatis.reflection.SystemMetaObject;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import java.util.Collection;
import java.util.Map;

/** 在 MyBatis 写入前检查实体、原记录和父资源的真实归属，防止依赖请求自报的作用域或内置来源。 */
@Component
public class ConsoleDataWriteInterceptor implements InnerInterceptor {
    private final ConsoleProjectAccess access;
    private final ConsoleDataPermissionHandler policy;
    private final JdbcTemplate jdbc;

    /**
     * 组合请求范围、行级策略和用于核验原记录的数据库访问工具。
     *
     * @param access 当前项目权限上下文
     * @param policy 生成写入限制的行级策略
     * @param jdbc 读取持久化归属的 JDBC 工具
     */
    public ConsoleDataWriteInterceptor(ConsoleProjectAccess access, ConsoleDataPermissionHandler policy, JdbcTemplate jdbc) {
        this.access = access; this.policy = policy; this.jdbc = jdbc;
    }

    /**
     * 在执行写操作前检查控制台提交的实体参数，后台无控制台范围时按原流程执行。
     *
     * @param executor 当前 MyBatis 执行器
     * @param statement 带 SQL 操作类型的映射语句
     * @param parameter 待检查的实体或参数容器
     */
    @Override public void beforeUpdate(Executor executor, MappedStatement statement, Object parameter) {
        if (statement.getId().contains(".mapper.Console") || access.current() == null) return;
        inspect(parameter, statement.getSqlCommandType());
    }

    /**
     * 递归检查参数集合，新增受保护资源时重置内置标记，更新时核对原记录、目标范围及父资源。
     *
     * @param value 待检查的实体、映射或集合
     * @param command 本次数据库命令类型
     */
    private void inspect(Object value, SqlCommandType command) {
        if (value == null) return;
        if (value instanceof Map<?, ?> map) {
            map.values().stream().distinct().forEach(item -> inspect(item, command));
            return;
        }
        if (value instanceof Collection<?> list) { list.forEach(item -> inspect(item, command)); return; }
        if (value instanceof AbstractWrapper<?, ?, ?>) return;
        TableName annotation = value.getClass().getAnnotation(TableName.class);
        if (annotation == null || annotation.value().startsWith("console_")) return;
        String table = annotation.value();
        var meta = SystemMetaObject.forObject(value);
        if (command == SqlCommandType.INSERT && java.util.Set.of("rule_variable","rule_function","rule_data_object").contains(table))
            meta.setValue("builtIn",false);
        Object id = meta.hasGetter("id") ? meta.getValue("id") : null;
        if (command != SqlCommandType.INSERT && id != null) requireRow(table, id);
        String module = ConsoleDataPermissionHandler.moduleForTable(table);
        Long project = "rule_project".equals(table) ? number(id) : number(meta.hasGetter("projectId") ? meta.getValue("projectId") : null);
        if (module != null) {
            Object resourceScope = meta.hasGetter("scope") ? meta.getValue("scope") : null;
            if (command != SqlCommandType.INSERT && id != null && !"rule_project".equals(table) && (resourceScope == null || project == null)) {
                var stored = jdbc.queryForMap("SELECT scope, project_id FROM " + table + " WHERE id = ?", id);
                if (resourceScope == null) resourceScope = stored.get("scope");
                if (project == null) project = number(stored.get("project_id"));
            }
            boolean global = "GLOBAL".equals(resourceScope);
            if (global) access.requireGlobalEditable();
            var modules = java.util.List.of(module);
            if (!BuiltinPermissionCatalog.baseModules(table).isEmpty()) {
                String type = switch (table) {
                    case "rule_variable" -> "VARIABLE";
                    case "rule_data_object" -> "DATA_OBJECT";
                    case "rule_data_object_field" -> "DATA_FIELD";
                    case "rule_field_validation" -> "FIELD_VALIDATION";
                    case "rule_function" -> "FUNCTION";
                    default -> throw new IllegalArgumentException("未知内置资源类型");
                };
                var draft = new com.alibaba.fastjson.JSONObject();
                for (String key : java.util.List.of("varSource", "objectId")) {
                    if (meta.hasGetter(key)) draft.put(key, meta.getValue(key));
                }
                modules = BuiltinPermissionCatalog.rowModules(jdbc, type, number(id), draft);
            }
            for (String target : modules) {
                String action = ConsoleDataPermissionHandler.actionPermission(target);
                if ("rule_project".equals(table) && command == SqlCommandType.INSERT) {
                    if (!access.current().allProjectPermission("project:create")) throw new ConsoleAccessDeniedException("新建项目需要全部项目的新增权限");
                } else {
                    access.requirePermission(action, global ? null : project);
                }
            }
        }
        if ("decision_artifact".equals(table) && command == SqlCommandType.INSERT && (number(meta.getValue("definitionId")) == null || number(meta.getValue("definitionId")) <= 0)) {
            access.requirePermission("rule:upload", null);
        }
        if (meta.hasGetter("scope") && meta.getValue("scope") != null) {
            String scope = String.valueOf(meta.getValue("scope"));
            Long projectId = number(meta.hasGetter("projectId") ? meta.getValue("projectId") : null);
            if (!"GLOBAL".equals(scope) && !"PROJECT".equals(scope)) throw new IllegalArgumentException("资源范围必须为 GLOBAL 或 PROJECT");
            access.requireScope(scope, projectId);
            if ("GLOBAL".equals(scope) && projectId != null && projectId > 0) throw new IllegalArgumentException("全局资源不能指定所属项目");
        } else if (meta.hasGetter("projectId")) {
            Long projectId = number(meta.getValue("projectId"));
            if (projectId != null && projectId > 0) access.requireProject(projectId);
        }
        String parent = switch (table) {
            case "rule_definition_input_field", "rule_definition_output_field", "rule_definition_content", "rule_definition_version", "rule_revision",
                 "rule_version_binding", "rule_api_doc_scenario", "rule_regression_evidence", "rule_regression_evidence_latest", "rule_published", "decision_artifact" -> "definitionId:rule_definition";
            case "rule_model_input_field", "rule_model_output_field", "rule_model_version" -> "modelId:rule_model";
            case "rule_data_object_field" -> "objectId:rule_data_object";
            case "rule_data_object_field_option" -> "fieldId:rule_data_object_field";
            case "rule_variable_option" -> "variableId:rule_variable";
            case "rule_function_version" -> "functionId:rule_function";
            case "rule_external_api_config", "rule_external_api_trial" -> "datasourceId:rule_external_datasource";
            case "rule_list_record", "rule_list_record_log", "rule_list_change_batch" -> "listId:rule_list_library";
            case "rule_list_change_item" -> "batchId:rule_list_change_batch";
            case "rule_experiment_group", "rule_experiment_version" -> "experimentId:rule_experiment";
            case "artifact_deployment" -> "targetDefinitionId:rule_definition";
            case "artifact_resource_binding" -> "deploymentId:artifact_deployment";
            default -> null;
        };
        if (parent != null) {
            String[] parts = parent.split(":");
            Long parentId = number(meta.getValue(parts[0]));
            if (parentId != null && parentId > 0) requireRow(parts[1], parentId);
        }
    }

    /**
     * 使用当前写权限条件查询目标行，记录缺失或没有权限时统一拒绝。
     *
     * @param table 代码提供的资源表名
     * @param id 待操作的记录主键
     */
    public void requireRow(String table, Object id) {
        if (access.current() == null) return;
        if (!table.matches("[a-z_]+")) throw new IllegalArgumentException("无效资源类型");
        Long count = jdbc.queryForObject("SELECT COUNT(*) FROM " + table + " sec_target WHERE sec_target.id = ? AND ("
                + policy.forMutation(() -> policy.predicate(table, "sec_target")) + ")", Long.class, id);
        if (count == null || count == 0) throw new ConsoleAccessDeniedException("资源不存在或未获项目/内容访问权限");
    }

    /**
     * 在直接持久化前对实体应用与 UPDATE 相同的范围校验。
     *
     * @param entity 准备保存的业务实体
     */
    public void validateEntity(Object entity) { if (access.current() != null) inspect(entity, SqlCommandType.UPDATE); }

    /**
     * 从实体字段读取可用于关联检查的数字主键。
     *
     * @param value 原始属性值
     * @return 数值对应的长整数，其他类型返回 null
     */
    private Long number(Object value) { return value instanceof Number number ? number.longValue() : null; }
}
