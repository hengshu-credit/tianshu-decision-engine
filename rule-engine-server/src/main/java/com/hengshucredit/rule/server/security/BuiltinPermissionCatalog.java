package com.hengshucredit.rule.server.security;

import com.alibaba.fastjson.JSONObject;
import com.hengshucredit.rule.server.service.BuiltinFieldValidationCatalog;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** 根据数据库持久化来源区分内置与普通业务资源权限，对象子字段继承真实父对象的授权范围。 */
public final class BuiltinPermissionCatalog {
    /** 仅通过静态方法构造目录并判断资源所属模块。 */
    private BuiltinPermissionCatalog() {}

    private static final Map<String,String> LABELS = Map.ofEntries(
            Map.entry("view","查看"), Map.entry("create","新增"), Map.entry("edit","编辑"),
            Map.entry("delete","删除"), Map.entry("upload","上传"), Map.entry("download","下载"),
            Map.entry("submit","提交审批"), Map.entry("approve","审批"), Map.entry("test","测试连接"),
            Map.entry("logs","查看查询日志"));
    private static final String GOVERNED = "view create edit delete download upload submit approve";
    private static final String SEEDED = "view edit delete download upload submit approve";
    /**
     * 将内置资源的查看及各业务动作权限加入控制台目录。
     *
     * @param list 接收新增权限定义的可变目录
     */
    static void addTo(List<ConsolePermissionCodes.PermissionDefinition> list) {
        group(list, "variable", "业务变量", "/variable", 110, GOVERNED);
        group(list, "builtin-variable", "内置变量", "/variable", 120, SEEDED);
        group(list, "object", "业务数据对象", "/variable", 130, GOVERNED);
        group(list, "builtin-object", "内置数据对象", "/variable", 140, SEEDED);
        group(list, "constant", "业务常量", "/variable", 150, GOVERNED);
        group(list, "builtin-constant", "内置常量", "/variable", 160, SEEDED);
        group(list, "validation", "业务字段校验", "/variable", 170, GOVERNED);
        group(list, "builtin-validation", "内置字段校验", "/variable", 180, "view download");
        group(list, "mock", "业务 MOCK 规则", "/variable", 190, "view create edit delete");
        group(list, "builtin-mock", "内置 MOCK 规则", "/variable", 195, "view edit");
        group(list, "sftp", "外部 SFTP 数据源", "/sftp", 410, GOVERNED + " test logs");
        group(list, "sftp-file", "外部 SFTP 文件", "/sftp", 428, "edit delete");
        group(list, "builtin-sftp", "内置 SFTP", "/sftp", 420, "view test logs download upload");
        list.add(new ConsolePermissionCodes.PermissionDefinition("system:sftp-accounts", "管理上传账户与登录凭据", "内置 SFTP", "ACTION", null, 425));
        list.add(new ConsolePermissionCodes.PermissionDefinition("system:sftp-policy", "管理 SFTP 防护策略", "内置 SFTP", "ACTION", null, 426));
        list.add(new ConsolePermissionCodes.PermissionDefinition("system:sftp-unblock", "查看和解除 SFTP 封禁", "内置 SFTP", "ACTION", null, 427));
        group(list, "function", "业务函数", "/function", 500, GOVERNED);
        group(list, "builtin-function", "内置函数", "/function", 510, SEEDED);
        list.add(new ConsolePermissionCodes.PermissionDefinition("function:native", "配置原生函数（需全局管理员）", "业务函数", "ACTION", null, 519));
        list.add(new ConsolePermissionCodes.PermissionDefinition("model:python-code", "管理可信 Python 代码与环境（需全局管理员）", "模型管理", "ACTION", null, 520));
    }
    /**
     * 为同一模块逐项注册权限，查看动作关联菜单，其余动作按操作登记。
     *
     * @param list 目标目录
     * @param module 模块权限前缀
     * @param name 权限组名称
     * @param path 菜单路径
     * @param order 组内排序起点
     * @param actions 以空格分隔的动作编码
     */
    private static void group(List<ConsolePermissionCodes.PermissionDefinition> list, String module, String name,
                              String path, int order, String actions) {
        for (String action : actions.split(" ")) {
            boolean view = "view".equals(action);
            list.add(new ConsolePermissionCodes.PermissionDefinition(module + ":" + action, LABELS.get(action) + name,
                    name, view ? "MENU" : "ACTION", view ? path : null, order++));
        }
    }

    /**
     * 查找需要区分内置和业务来源的基础模块。
     *
     * @param table 由代码指定的资源表名
     * @return 可能适用的模块清单，无来源区分时为空
     */
    static List<String> baseModules(String table) {
        return switch (table) {
            case "rule_variable" -> List.of("variable","constant");
            case "rule_data_object", "rule_data_object_field" -> List.of("object");
            case "rule_function" -> List.of("function");
            case "rule_field_validation" -> List.of("validation");
            default -> List.of();
        };
    }

    /**
     * 为共用数据表的不同资源类别生成类型筛选。
     *
     * @param module 对应资源的普通业务模块
     * @param alias 当前表在查询中的固定别名
     * @return 区分普通变量与常量等类别的 SQL 条件
     */
    static String typeCondition(String module, String alias) {
        return switch (module) {
            case "variable" -> alias + ".var_source <> 'CONSTANT'";
            case "constant" -> alias + ".var_source = 'CONSTANT'";
            default -> "1 = 1";
        };
    }

    /**
     * 按资源表和持久化标记生成来源判定表达式。
     *
     * @param table 由代码指定的资源表名
     * @param a 经过确认的 SQL 别名
     * @return SQL 表达式，1 表示内置，0 表示业务，历史全局来源不明时为 NULL 且需两组权限
     */
    static String originSql(String table, String a) {
        if ("rule_field_validation".equals(table)) {
            String codes = BuiltinFieldValidationCatalog.reservedCodes().stream().sorted()
                    .map(value -> "'" + value + "'").collect(Collectors.joining(","));
            return "CASE WHEN " + a + ".scope='GLOBAL' AND " + a + ".project_id=0 AND " + a
                    + ".validation_code IN (" + codes + ") THEN 1 ELSE 0 END";
        }
        String system = "rule_variable".equals(table) ? "WHEN " + a + ".system_constant=1 THEN 1 " : "";
        return "CASE " + system + "WHEN " + a + ".built_in IS NOT NULL THEN " + a + ".built_in WHEN "
                + a + ".scope='PROJECT' THEN 0 ELSE NULL END";
    }

    /**
     * 按实际资源及草稿变更确定须检查的模块，子字段追溯到父对象，变量与常量转换需覆盖变更前后类型。
     *
     * @param jdbc 查询真实来源和父对象的 JDBC 工具
     * @param type 资源类型
     * @param id 已存目标主键，新建时可为空
     * @param draft 用于核对类型和目标范围的候选配置
     * @return 需逐项授权的模块列表，目标归属无效时拒绝
     */
    public static List<String> rowModules(JdbcTemplate jdbc, String type, Long id, JSONObject draft) {
        String ordinary = ConsoleAccessGuard.resourceModule(type);
        if (!Set.of("variable","constant","object","function","validation").contains(ordinary)) return List.of(ordinary);
        boolean field = Set.of("DATA_FIELD","DATA_OBJECT_FIELD").contains(type);
        String table = ConsoleDataPermissionHandler.resourceTable(type);
        if (id == null || id <= 0) {
            if (field && draft != null && draft.getLong("objectId") != null)
                return rowModules(jdbc,"DATA_OBJECT",draft.getLong("objectId"),null);
            return List.of("variable".equals(ordinary) && draft != null && "CONSTANT".equals(draft.getString("varSource"))
                    ? "constant" : ordinary);
        }
        String from = table + " r";
        if (field) {
            Long parent = jdbc.queryForObject("SELECT object_id FROM rule_data_object_field WHERE id=?", Long.class,id);
            if (parent == null || parent == 0) return List.of("object");
            return rowModules(jdbc,"DATA_OBJECT",parent,draft);
        }
        boolean variable = "rule_variable".equals(table);
        var rows = jdbc.queryForList("SELECT " + originSql(table,"r") + " AS origin"
                + (variable ? ",r.var_source" : "") + " FROM " + from + " WHERE r.id=?", id);
        if (rows.isEmpty()) throw new ConsoleAccessDeniedException("资源不存在或无法确认所属资源");
        var row = rows.get(0);
        if (variable) ordinary = "CONSTANT".equals(row.get("var_source")) ? "constant" : "variable";
        Object origin = row.get("origin");
        boolean builtin = "1".equals(String.valueOf(origin)) || Boolean.TRUE.equals(origin);
        if ((builtin || origin == null) && draft != null && ("PROJECT".equals(draft.getString("scope"))
                || draft.getLongValue("projectId") > 0)) throw new ConsoleAccessDeniedException("内置或来源未确认的全局资源不能迁移到项目");
        var required = new java.util.LinkedHashSet<String>();
        addOrigin(required,ordinary,origin,builtin);
        if (variable && draft != null && draft.containsKey("varSource"))
            addOrigin(required,"CONSTANT".equals(draft.getString("varSource")) ? "constant" : "variable",origin,builtin);
        return List.copyOf(required);
    }

    /**
     * 将必须检查的普通或内置模块加入集合，来源未知时两种均须满足。
     *
     * @param required 待累积的模块集合
     * @param module 基础模块名称
     * @param origin 持久化来源标记，旧数据可为空
     * @param builtin 是否已确认内置
     */
    private static void addOrigin(Set<String> required, String module, Object origin, boolean builtin) {
        if (!builtin) required.add(module);
        if (builtin || origin == null) required.add("builtin-" + module);
    }

    /**
     * 对迁移中已锁定的目标函数使用与治理授权一致的来源规则。
     *
     * @param target 已从目标库读取并锁定的函数
     * @return 应核验的函数模块，历史全局来源未知时包含两种模块
     */
    public static Set<String> functionModules(com.hengshucredit.rule.model.entity.RuleFunction target) {
        var modules = new java.util.LinkedHashSet<String>();
        Boolean origin = target.getBuiltIn();
        if (origin == null && "PROJECT".equals(target.getScope())) origin = false;
        addOrigin(modules, "function", origin, Boolean.TRUE.equals(origin));
        return modules;
    }
}
