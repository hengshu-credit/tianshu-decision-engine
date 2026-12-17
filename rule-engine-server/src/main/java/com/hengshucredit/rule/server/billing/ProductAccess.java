package com.hengshucredit.rule.server.billing;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.hengshucredit.rule.model.PlatformCode;
import com.hengshucredit.rule.model.PlatformException;
import com.hengshucredit.rule.server.auth.GlobalProjectGrant;
import com.hengshucredit.rule.server.openapi.OpenApiContractCodec;
import com.hengshucredit.rule.server.security.ConsoleAccessDeniedException;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** 统一核对审批、试算和正式受理时使用的凭据范围、发布产品及调用渠道。 */
public final class ProductAccess {
    /** 只提供产品访问校验方法，无需创建实例。 */
    private ProductAccess() {}

    /**
     * 保存当前长期凭据的归属和授权。判断可否调用产品时还要检查启用状态与实际发布内容。
     *
     * @param project 项目级凭据所属项目，机构凭据为空
     * @param institution 机构主键，项目级凭据为空
     * @param active 凭据及关联机构是否处于有效状态
     * @param grant 机构获授权的项目范围
     */
    public record Credential(Long project, Long institution, boolean active, GlobalProjectGrant grant) {
        /**
         * 判断目标项目是否在当前授权内。项目凭据只访问自身所属的有效项目，机构凭据按授权清单判断。
         *
         * @param target 目标项目主键
         * @return 当前凭据是否覆盖指定项目
         */
        public boolean allows(long target) {
            return institution == null ? project != null && project > 0 && project == target
                    : project == null && grant.allows(target);
        }

        /**
         * 在项目范围检查之外，阻止机构凭据通过项目关联间接取得全局规则。
         *
         * @param target 目标项目主键
         * @param linked 是否通过项目关联使用全局规则
         * @return 是否允许使用该项目下的目标资源
         */
        public boolean covers(long target, boolean linked) {
            return allows(target) && !(linked && institution != null);
        }
    }

    /**
     * 在接单或审批事务中对凭据行加共享锁，避免资金处理期间被并发删除。
     *
     * @param jdbc 与当前事务关联的数据库访问模板
     * @param auth 长期凭据主键
     */
    public static void lock(JdbcTemplate jdbc, long auth) {
        if (jdbc.queryForList("SELECT id FROM rule_project_auth WHERE id=? FOR SHARE",Long.class,auth).isEmpty())
            throw new PlatformException(PlatformCode.PRODUCT_UNAUTHORIZED,"鉴权账户已不存在");
    }

    /**
     * 读取长期凭据和所属机构时得到的身份信息，后续按授权模式补齐具体项目。
     *
     * @param project 所属项目主键
     * @param institution 所属机构主键
     * @param active 凭据和机构的状态检查结果
     * @param mode 数据库保存的项目授权模式
     */
    private record Identity(Long project, Long institution, boolean active, String mode) {}

    /**
     * 读取长期凭据与所属机构状态。仅在指定项目模式下查询授权明细。
     *
     * @param jdbc 读取凭据和授权清单的数据库访问模板
     * @param auth 长期凭据主键
     * @return 本次访问的身份和授权范围，凭据不存在时返回 null
     */
    public static Credential credential(JdbcTemplate jdbc, long auth) {
        var rows = jdbc.query("""
                SELECT a.project_id,a.institution_id,a.status,a.project_access_mode,i.status
                FROM rule_project_auth a LEFT JOIN rule_auth_institution i ON i.id=a.institution_id WHERE a.id=?
                """, (rs,n) -> new Identity(rs.getObject(1,Long.class),rs.getObject(2,Long.class),
                rs.getInt(3)==1 && (rs.getObject(2)==null || rs.getInt(5)==1), rs.getString(4)), auth);
        if (rows.isEmpty()) return null;
        var row = rows.get(0);
        var mode = row.institution() == null ? GlobalProjectGrant.Mode.GLOBAL_ONLY : GlobalProjectGrant.parse(row.mode());
        Set<Long> ids = mode == GlobalProjectGrant.Mode.SELECTED
                ? Set.copyOf(jdbc.queryForList("SELECT project_id FROM rule_auth_project_grant WHERE auth_id=?",Long.class,auth))
                : Set.of();
        return new Credential(row.project(),row.institution(),row.active(),
                new GlobalProjectGrant(mode, ids));
    }

    /**
     * 检查已发布的规则能否通过开放接口访问，无效配置按未启用处理。
     *
     * @param config 发布时保存的开放接口配置原文
     * @return 是否已启用开放接口
     */
    public static boolean openEnabled(String config) {
        try { return OpenApiContractCodec.parse(config).isEnabled(); }
        catch (IllegalArgumentException invalid) { return false; }
    }

    /**
     * 判断产品类型与调用渠道是否匹配。规则可使用同步入口或已启用的开放接口，实验只能从实验入口调用。
     *
     * @param type RULE 或 EXPERIMENT
     * @param channel SYNC、OPEN 或 EXPERIMENT
     * @param open 规则是否已经启用开放接口
     * @return 指定产品能否通过此渠道调用
     */
    public static boolean channelAllowed(String type, String channel, boolean open) {
        return "RULE".equals(type) ? "SYNC".equals(channel) || open && "OPEN".equals(channel)
                : "EXPERIMENT".equals(type) && "EXPERIMENT".equals(channel);
    }

    /**
     * 试算和接单共用的准入检查。核对调用身份、产品归属、启用状态和入口。
     *
     * @param jdbc 访问项目与发布数据的数据库模板
     * @param caller 经核实的长期凭据及其授权
     * @param project 实际执行项目主键，全局范围为零
     * @param type RULE 或 EXPERIMENT
     * @param product 规则定义或实验主键
     * @param channel 实际进入服务的渠道
     * @return 拒绝原因，允许访问时返回 null
     */
    public static String unavailable(JdbcTemplate jdbc, Credential caller, long project, String type, long product, String channel) {
        if (caller == null || !caller.active()) return "凭据或所属机构已停用";
        if (!caller.allows(project)) return "凭据未获该项目授权";
        if (project > 0 && jdbc.queryForList("SELECT id FROM rule_project WHERE id=? AND status=1", Long.class,project).isEmpty())
            return "所属项目已停用";
        if (!channelAllowed(type,channel,true)) return "产品与调用入口不匹配";
        if ("EXPERIMENT".equals(type)) {
            return jdbc.queryForList("SELECT id FROM rule_experiment WHERE id=? AND status=1 AND COALESCE(project_id,0)=?",
                    Long.class,product,project).isEmpty() ? "实验未启用或不属于目标项目" : null;
        }
        var result = jdbc.query("""
                SELECT d.scope,COALESCE(d.project_id,0),p.open_api_config_json,
                       EXISTS(SELECT 1 FROM rule_definition_ref r WHERE r.definition_id=d.id AND r.project_id=?)
                FROM rule_definition d JOIN rule_published p ON p.definition_id=d.id AND p.status=1 WHERE d.id=?
                """, (rs,n) -> {
            long owner = rs.getLong(2);
            boolean global = owner == 0 && "GLOBAL".equals(rs.getString(1));
            boolean linked = global && project > 0 && rs.getBoolean(4);
            boolean local = owner > 0 && owner == project && "PROJECT".equals(rs.getString(1));
            if (!(local || global && project == 0 || linked) || !caller.covers(project,linked)) return "规则不属于目标项目";
            return "OPEN".equals(channel) && !openEnabled(rs.getString(3)) ? "规则未启用开放接口" : "";
        },project,product);
        if (result.size() != 1) return "规则未发布或发布记录不唯一";
        return result.get(0).isEmpty() ? null : result.get(0);
    }

    /**
     * 校验机构计费操作的项目权限。修改限制时同时检查新旧授权，避免移除项目后跳过原范围的权限核对。
     *
     * @param jdbc 读取凭据和原计费策略的数据库模板
     * @param projects 当前控制台身份及项目权限
     * @param draft 包含 authId 和拟变更授权的账户配置
     * @param action 计费模块的操作名，如 edit
     */
    public static void requireAccountAction(JdbcTemplate jdbc, ConsoleProjectAccess projects, JSONObject draft, String action) {
        if (projects.current() == null || "view".equals(action)) return;
        long auth = draft.getLongValue("authId");
        var caller = credential(jdbc,auth);
        if (caller == null || caller.institution() == null) throw new ConsoleAccessDeniedException("机构凭据不存在");
        var previous = jdbc.queryForList("SELECT config_json FROM rule_billing_policy WHERE kind='ACCOUNT' AND auth_id=?",String.class,auth);
        var old = previous.isEmpty() ? new JSONObject() : JSON.parseObject(previous.get(0));
        boolean changed = old.getBooleanValue("restricted") != draft.getBooleanValue("restricted")
                || draft.getBooleanValue("restricted") && !java.util.Objects.equals(old.getJSONArray("grants"),draft.getJSONArray("grants"));
        String code = "billing:" + action;
        if (caller.grant().mode() == GlobalProjectGrant.Mode.ALL) {
            projects.requireUnrestrictedPermissions(code);
            if (changed) projects.requireUnrestrictedPermissions("project-auth:grant");
        } else {
            var affected = new LinkedHashSet<>(caller.grant().projectIds());
            for (var config : List.of(old,draft)) {
                var grants = config.getJSONArray("grants");
                if (grants != null) for (int i=0;i<grants.size();i++) {
                    long id = grants.getJSONObject(i).getLongValue("projectId");
                    if (id > 0) affected.add(id);
                }
            }
            for (long id : affected) {
                projects.requirePermission(code,id);
                if (changed) projects.requirePermission("project-auth:grant",id);
            }
        }
    }

    /**
     * 对凭据行加排他锁后检查依赖。已产生账务记录或仍有在途订单时只能停用，不能物理删除。
     *
     * @param jdbc 当前删除事务的数据库模板
     * @param auth 待删除的长期凭据主键
     */
    public static void requireDeletable(JdbcTemplate jdbc, long auth) {
        if (jdbc.queryForList("SELECT id FROM rule_project_auth WHERE id=? FOR UPDATE",Long.class,auth).isEmpty())
            throw new IllegalArgumentException("凭据不存在或已变更");
        for (String table : List.of("policy","wallet","entry","order","record","summary","alert","rejection","hour")) {
            if (!jdbc.queryForList("SELECT 1 FROM rule_billing_" + table + " WHERE auth_id=? LIMIT 1",Integer.class,auth).isEmpty())
                throw new IllegalArgumentException("凭据已关联计费配置或财务记录，请停用保留历史对账资料");
        }
        for (String table : List.of("rule_execution_state","rule_experiment_execution_state")) {
            if (!jdbc.queryForList("SELECT 1 FROM " + table + " WHERE status NOT IN ('SUCCEEDED','FAILED_FINAL')"
                    + " AND JSON_UNQUOTE(JSON_EXTRACT(dispatch_json,'$.authId'))=? LIMIT 1",Integer.class,Long.toString(auth)).isEmpty())
                throw new IllegalArgumentException("凭据有在途订单，请先停用并核实订单状态");
        }
    }
}
