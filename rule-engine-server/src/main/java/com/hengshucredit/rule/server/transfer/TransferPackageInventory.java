package com.hengshucredit.rule.server.transfer;

import com.hengshucredit.rule.server.security.ConsoleProjectAccess;

import java.util.*;

/** 包内资源证据。只提取标识与显示名称，不复制配置、附件、引用值或名单样例。 */
final class TransferPackageInventory {
    private final List<Map<String,Object>> entries = new ArrayList<>();

    /**
     * 去除上传文件名中的目录并清理展示文本。
     *
     * @param supplied 上传方提供的名称或路径
     * @return 可用于回执的文件名
     */
    static String fileName(String supplied) {
        if (supplied == null) return null;
        String leaf = supplied.replace('\\','/');
        return text(leaf.substring(leaf.lastIndexOf('/') + 1));
    }

    /**
     * 只允许字符串或数字进入清单，移除控制字符并按码点限制长度。
     *
     * @param value 待检查的字段值
     * @return 至多 255 个码点的文本，空白或不支持的值为 null
     */
    private static String text(Object value) {
        if (!(value instanceof String) && !(value instanceof Number)) return null;
        String result = value.toString().replaceAll("[\\p{Cntrl}\\p{Cf}]", "").strip();
        return result.isEmpty() ? null : result.substring(0,result.offsetByCodePoints(0,Math.min(255,result.codePointCount(0,result.length()))));
    }

    /**
     * 记录原包资源、归属项目和权限模块，避免把旧规则版本的运行时别名重复计入清单。
     *
     * @param member 所属项目合集成员标识
     * @param bundle 迁移资源清单、起点与警告
     */
    void capture(String member, TransferBundle bundle) {
        var index = TransferSelection.index(bundle.resources());
        var aliases = new HashMap<String,String>();
        for (var item : bundle.resources()) {
            if (item.latestResourceKey() != null && item.configuration().get("_transferSourceRuleBinding") instanceof Number binding)
                aliases.put("RULE_VERSION:" + binding,item.key());
        }
        for (var item : bundle.resources()) {
            if (item.latestResourceKey() != null) continue; // 旧包的运行时别名不重复计为原始条目。
            var type = TransferKey.parse(item.key()).type();
            var data = item.configuration();
            var owner = item;
            if (type == TransferResourceType.EXTERNAL_API) owner = index.get("EXTERNAL_DATASOURCE:" + data.get("datasourceId"));
            if (type == TransferResourceType.RULE_VERSION) owner = index.get("RULE:" + data.get("definitionId"));
            if (owner != null && owner.latestResourceKey() != null) owner = index.get(owner.latestResourceKey());
            Object projectId = type == TransferResourceType.PROJECT ? TransferKey.parse(item.key()).id()
                    : owner == null ? null : owner.configuration().get("projectId");
            var project = index.get("PROJECT:" + projectId);
            var row = new LinkedHashMap<String,Object>();
            row.put("member",member);
            row.put("key",item.key());
            row.put("resourceType",type.name());
            row.put("resourceCode",text(data.get(type.codeField)));
            row.put("resourceName",text(data.get(type.nameField)));
            if (aliases.containsKey(item.key())) row.put("alias",aliases.get(item.key()));
            if (projectId != null) row.put("owner",projectId.toString());
            if (project != null) row.put("sourceProject",text(project.configuration().get("projectCode")));
            row.put("global",owner != null && "GLOBAL".equals(owner.configuration().get("scope")));
            row.put("module",type == TransferResourceType.VARIABLE && "CONSTANT".equals(data.get("varSource")) ? "constant" : type.permissionModule);
            entries.add(row);
        }
    }

    /**
     * 把原包条目与审批明细关联，补入是否选中、目标范围和内置来源标记。
     *
     * @param set 是否按合集成员隔离资源键
     * @param options 目标范围、逐项策略和显式绑定等导入选项
     * @param reviewed 预检确认的资源明细
     * @return 用于后续按权限过滤的原始清单
     */
    List<Map<String,Object>> bind(boolean set, TransferImportOptions options, List<?> reviewed) {
        var choices = new HashMap<String,List<Map<?,?>>>();
        for (Object raw : reviewed) {
            if (!(raw instanceof Map<?,?> row)) continue;
            String member = set ? Objects.toString(row.get("member"),"") : "";
            choices.computeIfAbsent(member + "|" + row.get("key"),unused -> new ArrayList<>()).add(row);
        }
        for (var entry : entries) {
            String member = String.valueOf(entry.get("member"));
            var selected = new ArrayList<>(choices.getOrDefault(member + "|" + entry.get("key"),List.of()));
            if (entry.containsKey("alias")) selected.addAll(choices.getOrDefault(member + "|" + entry.remove("alias"),List.of()));
            selected.removeIf(row -> "SKIP".equals(row.get("selectedAction")) || Boolean.FALSE.equals(row.get("selected")));
            entry.put("selected",!selected.isEmpty());
            boolean split = Set.of("constant","variable","object","function","validation").contains(entry.get("module"));
            if (split && !selected.isEmpty() && selected.stream().allMatch(row -> Boolean.TRUE.equals(row.get("builtIn"))))
                entry.put("module","builtin-" + entry.get("module"));
            else if (split && selected.isEmpty() && Boolean.TRUE.equals(entry.get("global"))) entry.put("unknownOrigin",true);
            var targets = new LinkedHashSet<Long>();
            for (var row : selected) {
                Object target = row.get("destinationProjectId");
                if (target != null) targets.add(Long.valueOf(target.toString()));
                else targets.add(target(entry,options,Objects.toString(row.get("member"),member)));
            }
            if (targets.isEmpty()) targets.add(target(entry,options,member));
            entry.put("targets",new ArrayList<>(targets));
            if (!set && entry.get("sourceProject") != null) entry.put("member",entry.get("sourceProject"));
            entry.remove("sourceProject");
            entry.remove("owner");
        }
        return entries;
    }

    // 无目标的未选项目不能通过源环境的数字 ID 推断本地项目授权。
    /**
     * 综合项目去向、成员映射及显式绑定判断单项清单的目标。
     *
     * @param entry 原包清单中的资源条目
     * @param options 目标范围、逐项策略和显式绑定等导入选项
     * @param member 所属项目合集成员标识
     * @return 目标项目主键，全局为零，新建为负一，跳过或未确定时可为空
     */
    private static Long target(Map<String,Object> entry, TransferImportOptions options, String member) {
        boolean global = Boolean.TRUE.equals(entry.get("global"));
        if ("GLOBAL".equals(options.normalizedScope())) return 0L;
        var decisions = options.decisions();
        var source = member.isEmpty() ? Objects.toString(entry.get("sourceProject"),"") : member;
        var destination = decisions == null ? null : global ? decisions.global() : decisions.projects().get(source);
        if (destination != null) return switch (destination.mode()) {
            case "EXISTING" -> destination.projectId();
            case "GLOBAL" -> 0L;
            case "NEW" -> -1L;
            default -> null;
        };
        if (options.setTargets().containsKey(source)) return options.setTargets().get(source);
        if (options.projectBindings()!=null && entry.get("owner") != null
                && options.projectBindings().containsKey(entry.get("owner"))) return options.projectBindings().get(entry.get("owner"));
        if (options.targetProjectId()!=null) return options.targetProjectId();
        if (global) return 0L;
        return Boolean.TRUE.equals(options.createProject()) || !member.isEmpty() ? -1L : null;
    }

    /**
     * 对所有目标范围重新核查可见性，受限条目仅保留选中和受限标记。
     *
     * @param entries 原包清单
     * @param scope 当前账户的项目权限范围
     * @return 按当前账号过滤后的清单
     */
    static List<Map<String,Object>> visible(List<?> entries, ConsoleProjectAccess.Scope scope) {
        var result = new ArrayList<Map<String,Object>>();
        for (var raw : entries) {
            if (!(raw instanceof Map<?,?> entry)) throw new IllegalStateException("迁移包资源清单损坏");
            String module = Objects.toString(entry.get("module"),"");
            var targets = (List<?>) entry.get("targets");
            boolean visible = scope != null && targets != null && !targets.isEmpty()
                    && targets.stream().allMatch(target -> canView(scope,module,target))
                    && (!Boolean.TRUE.equals(entry.get("unknownOrigin")) || scope.globalCan("builtin-" + module + ":view"));
            var row = new LinkedHashMap<String,Object>();
            row.put("selected",Boolean.TRUE.equals(entry.get("selected")));
            if (visible) for (var key : List.of("member","key","resourceType","resourceCode","resourceName")) row.put(key,entry.get(key));
            else row.put("restricted",true);
            result.add(row);
        }
        return result;
    }

    /**
     * 按目标身份分别检查全局、已有项目或新建项目的模块查看权限。
     *
     * @param scope 当前项目权限范围
     * @param module 资源所属模块
     * @param target 目标项目身份或新建标记
     * @return 当前账户可查看该目标时为 true
     */
    private static boolean canView(ConsoleProjectAccess.Scope scope, String module, Object target) {
        String code = module + ":view";
        if (module.isEmpty()) return false;
        if (target == null) return scope.allProjectPermission(code) && scope.globalCan(code);
        long project = Long.parseLong(target.toString());
        return project < 0 ? scope.allowsNewProjectAction(code) : scope.can(code,project);
    }
}
