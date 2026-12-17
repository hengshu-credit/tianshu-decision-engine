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

/** 同一个长期凭据在授权审批、计价试算和正式受理时使用相同的项目、产品及入口规则。 */
public final class ProductAccess {
    private ProductAccess() {}

    public record Credential(Long project, Long institution, boolean active, GlobalProjectGrant grant) {
        public boolean allows(long target) {
            return institution == null ? project != null && project > 0 && project == target
                    : project == null && grant.allows(target);
        }

        public boolean covers(long target, boolean linked) {
            return allows(target) && !(linked && institution != null);
        }
    }

    /** 接单与审批在同一事务中持有共享锁，避免凭据删除和财务入账交错。 */
    public static void lock(JdbcTemplate jdbc, long auth) {
        if (jdbc.queryForList("SELECT id FROM rule_project_auth WHERE id=? FOR SHARE",Long.class,auth).isEmpty())
            throw new PlatformException(PlatformCode.PRODUCT_UNAUTHORIZED,"鉴权账户已不存在");
    }

    private record Identity(Long project, Long institution, boolean active, String mode) {}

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

    public static boolean openEnabled(String config) {
        try { return OpenApiContractCodec.parse(config).isEnabled(); }
        catch (IllegalArgumentException invalid) { return false; }
    }

    public static boolean channelAllowed(String type, String channel, boolean open) {
        return "RULE".equals(type) ? "SYNC".equals(channel) || open && "OPEN".equals(channel)
                : "EXPERIMENT".equals(type) && "EXPERIMENT".equals(channel);
    }

    /** 返回试算和接单共用的拒绝原因。机构使用定义归属，项目凭据可以使用本项目关联的全局规则。 */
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

    /** 机构共享账户的动作覆盖其真实项目范围。清单收缩及取消限制时也复核原清单，不能仅遍历新值。 */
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

    /** 仅允许物理删除没有资金、合同、历史账单或在途订单的凭据。 */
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
