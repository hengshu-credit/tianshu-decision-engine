package com.hengshucredit.rule.server.security;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** 在缓存、异步任务及审批边界按真实资源归属鉴权。通过数据库和父级资源核对项目，避免信任调用方自报的项目。 */
@Service
public class ConsoleResourceAccess {
    private final ConsoleProjectAccess access;
    private final ConsoleDataPermissionHandler policy;
    private final JdbcTemplate jdbc;
    /**
     * 绑定范围权限、SQL 行过滤与权威归属查询组件。
     *
     * @param access 当前项目权限上下文
     * @param policy 业务表行级过滤策略
     * @param jdbc 按主键读取实际归属的 JDBC 工具
     */
    public ConsoleResourceAccess(ConsoleProjectAccess access, ConsoleDataPermissionHandler policy, JdbcTemplate jdbc) {
        this.access = access; this.policy = policy; this.jdbc = jdbc;
    }

    /**
     * 定位资源真实项目及模块后检查动作权限，变量写操作另查数据库中的系统常量标记。
     *
     * @param type 待操作的业务资源类型
     * @param id 已保存业务资源的主键
     * @param action 申请执行的业务动作
     */
    public void require(String type, Long id, String action) {
        if (access.current() == null) return;
        Long projectId = projectForResource(type, id);
        checkModules(type, id, null, action, projectId);
        if (java.util.Set.of("edit", "delete", "submit", "approve", "upload").contains(action)
                && "rule_variable".equals(ConsoleDataPermissionHandler.resourceTable(type))) {
            com.hengshucredit.rule.server.service.SystemConstantPolicy.requireMutableFlag(
                    jdbc.queryForObject("SELECT system_constant FROM rule_variable WHERE id = ?", Boolean.class, id));
        }
    }

    /**
     * 要求资源模块可见，并在同一目标范围检查对应操作或跨模块的额外权限。
     *
     * @param type 待操作的业务资源类型
     * @param id 已保存业务资源的主键
     * @param permission 目标操作的完整权限编码
     */
    public void requirePermission(String type, Long id, String permission) {
        if (access.current() == null) return;
        Long projectId = projectForResource(type, id);
        var modules = BuiltinPermissionCatalog.rowModules(jdbc, type, id, null);
        String requested = permission.substring(0, permission.indexOf(':'));
        String action = permission.substring(permission.indexOf(':') + 1);
        boolean resourceAction = requested.equals(ConsoleAccessGuard.resourceModule(type)) || modules.contains(requested)
                || requested.startsWith("builtin-") || ("VARIABLE".equals(type) && ("variable".equals(requested) || "constant".equals(requested)));
        for (String module : modules) {
            access.requirePermission(module + ":view", projectId);
            if (resourceAction) access.requirePermission(module + ":" + action, projectId);
        }
        if (!resourceAction) access.requirePermission(permission, projectId);
    }

    /**
     * 资源导出及成包后的下载均需通过目标范围的迁移导出、模块查看与下载权限。
     *
     * @param type 待操作的业务资源类型
     * @param id 已保存业务资源的主键
     */
    public void requireExport(String type, Long id) {
        if (access.current() == null) return;
        Long projectId = projectForResource(type, id);
        access.requirePermission("transfer:export", projectId);
        for (String module : BuiltinPermissionCatalog.rowModules(jdbc, type, id, null)) {
            access.requirePermission(module + ":view", projectId);
            access.requirePermission(module + ":download", projectId);
        }
    }

    /**
     * 依据导入目标和候选配置解析涉及的普通或内置模块。
     *
     * @param type 待操作的业务资源类型
     * @param targetId 目标环境资源主键，新建时可为空
     * @param draft 导入前待应用的资源内容
     * @return 迁移时需要逐项核验的模块集合
     */
    public java.util.List<String> importModules(String type, Long targetId, JSONObject draft) {
        return BuiltinPermissionCatalog.rowModules(jdbc, type, targetId, draft);
    }

    /**
     * 先按可见范围查询审批单，再核对申请所属项目及实际资源的审批操作。
     *
     * @param id 待处理的治理申请主键
     * @param permission 目标操作的完整权限编码
     */
    public void requireGovernancePermission(Long id, String permission) {
        if (access.current() == null) return;
        var rows = jdbc.queryForList("SELECT project_id, resource_type, resource_id, draft_snapshot_json FROM governance_approval_request sec_request WHERE id = ? AND ("
                + policy.predicate("governance_approval_request", "sec_request") + ")", id);
        if (rows.isEmpty()) throw new ConsoleAccessDeniedException("审批单不存在或无访问权限");
        var row = rows.get(0);
        Long project = number(row.get("project_id"));
        access.requirePermission(permission, project);
        checkModules(String.valueOf(row.get("resource_type")), number(row.get("resource_id")),
                JSON.parseObject((String) row.get("draft_snapshot_json")), permission.substring(permission.indexOf(':') + 1), project);
    }

    /**
     * 结合真实来源和候选内容检查业务模块、特殊代码权限及迁移权限，记录已获准的写动作。
     *
     * @param type 待操作的业务资源类型
     * @param id 已保存业务资源的主键
     * @param snapshot 可能改变资源类别的草稿快照
     * @param action 申请执行的业务动作
     * @param projectId 已解析的实际目标项目
     */
    public void checkModules(String type, Long id, JSONObject snapshot, String action, Long projectId) {
        if ("TRANSFER_PLAN".equals(type)) {
            if (access.current()!=null && !access.current().can("view".equals(action) ? "transfer:view" : "transfer:import"))
                throw new ConsoleAccessDeniedException("迁移审批需要离线迁移权限");
            return;
        }
        if (access.current() == null) return;
        if ("BILLING_POLICY".equals(type) && snapshot != null && "ACCOUNT".equals(snapshot.getString("kind"))
                && Long.valueOf(0).equals(projectId)) {
            com.hengshucredit.rule.server.billing.ProductAccess.requireAccountAction(jdbc,access,snapshot,action);
        }
        // 机构默认策略会影响该凭据的多个项目。按服务端当前动作判断，复核人不必兼有制单权限。
        if ("BILLING_POLICY".equals(type) && snapshot != null && "POLICY".equals(snapshot.getString("kind"))
                && snapshot.getIntValue("scope") == 2 && Long.valueOf(0).equals(projectId)) {
            access.requireUnrestrictedPermissions("billing:" + action);
        }
        for (String module : BuiltinPermissionCatalog.rowModules(jdbc, type, id, snapshot)) {
            if ("PYTHON_ENVIRONMENT".equals(type) && !"view".equals(action)) access.requirePermission("model:python-code", 0L);
            access.requirePermission(module + ":view", projectId);
            access.requirePermission(module + ":" + action, projectId);
            if (!"view".equals(action)) ConsoleDataPermissionHandler.authorizeDraftAction(module, action);
        }
    }

    /**
     * 按资源类型查询可见的原始记录，接口、名单批次和版本记录继续沿父资源追溯。
     *
     * @param type 待操作的业务资源类型
     * @param id 已保存业务资源的主键
     * @return 实际项目主键，全局资源返回 0，不可见或不存在时拒绝
     */
    public Long projectForResource(String type, Long id) {
        String table = ConsoleDataPermissionHandler.resourceTable(type);
        if (id == null || id <= 0) throw new IllegalArgumentException("资源ID不能为空");
        String columns = switch (table) {
            case "rule_system_setting" -> "0 AS project_id, 'GLOBAL' AS scope";
            case "rule_project" -> "id AS project_id";
            case "rule_external_api_config" -> "datasource_id";
            case "rule_list_change_batch" -> "list_id";
            case "rule_model_version" -> "model_id";
            case "rule_version_binding" -> "definition_id";
            case "rule_definition_ref", "rule_experiment" -> "project_id";
            default -> "project_id, scope";
        };
        var rows = jdbc.queryForList("SELECT " + columns + " FROM " + table + " sec_owner WHERE sec_owner.id = ? AND ("
                + policy.predicate(table, "sec_owner") + ")", id);
        if (rows.isEmpty()) throw new ConsoleAccessDeniedException("资源不存在或未获项目/内容访问权限");
        var row = rows.get(0);
        if (table.equals("rule_external_api_config")) return projectForResource("EXTERNAL_DATASOURCE", number(row.get("datasource_id")));
        if (table.equals("rule_list_change_batch")) return projectForResource("LIST_LIBRARY", number(row.get("list_id")));
        if (table.equals("rule_model_version")) return projectForResource("MODEL", number(row.get("model_id")));
        if (table.equals("rule_version_binding")) return projectForResource("RULE", number(row.get("definition_id")));
        if ("GLOBAL".equals(row.get("scope"))) return 0L;
        return number(row.get("project_id"));
    }

    /**
     * 根据是否已有主键选择新增或编辑权限，解析草稿拟生效范围。
     *
     * @param type 待操作的业务资源类型
     * @param resourceId 业务资源主键
     * @param json 候选配置的快照 JSON
     * @return 通过授权检查的目标项目主键
     */
    public Long draftProject(String type, Long resourceId, String json) {
        return draftProject(type, resourceId, json, resourceId == null || resourceId <= 0 ? "create" : "edit");
    }

    /**
     * 同时复核原资源和草稿目标。外数接口与名单批次沿父资源取项目，新项目使用单独的创建检查。
     *
     * @param type 待操作的业务资源类型
     * @param resourceId 业务资源主键
     * @param json 候选配置的快照 JSON
     * @param action 申请执行的业务动作
     * @return 本次草稿归属项目，未分配主键的新项目可为空
     */
    public Long draftProject(String type, Long resourceId, String json, String action) {
        JSONObject snapshot = JSON.parseObject(json);
        if (snapshot == null) throw new IllegalArgumentException("资源配置不能为空");
        if ("TRANSFER_PLAN".equals(type)) return snapshot.getLong("projectId");
        Long projectId;
        if ("PROJECT".equals(type)) projectId = resourceId != null && resourceId > 0 ? resourceId : null;
        else if ("EXTERNAL_API".equals(type)) projectId = projectForResource("EXTERNAL_DATASOURCE", snapshot.getLong("datasourceId"));
        else if ("LIST_RECORD_BATCH".equals(type)) projectId = projectForResource("LIST_LIBRARY", snapshot.getLong("listId"));
        else if ("GLOBAL".equals(snapshot.getString("scope"))) projectId = 0L;
        else projectId = snapshot.getLong("projectId");
        if (access.current() != null) {
            if (resourceId != null && resourceId > 0) require(type, resourceId, action);
            if (!("PROJECT".equals(type) && (resourceId == null || resourceId <= 0))) {
                if (projectId != null && projectId > 0) access.requireProject(projectId);
                checkModules(type, resourceId, snapshot, action, projectId);
            } else {
                authorizeProjectCreation();
            }
        }
        return projectId;
    }

    /** 新建项目时要求全部项目范围的新增权限，避免用某一项目的局部授权扩展范围。 */
    public void authorizeProjectCreation() {
        var scope = access.current();
        if (scope == null) return;
        if (!scope.allProjectPermission("project:create")) throw new ConsoleAccessDeniedException("新建项目需要全部项目的新增权限");
        access.requireNewProjectPermission("project:create");
        ConsoleDataPermissionHandler.authorizeDraftAction("project", "create");
    }

    /**
     * 从数据库元信息中读取数字关联主键。
     *
     * @param value 待判断的列值
     * @return 数字对应的长整数，非数字为空
     */
    private Long number(Object value) { return value instanceof Number number ? number.longValue() : null; }
}
