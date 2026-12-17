package com.hengshucredit.rule.server.billing;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.hengshucredit.rule.model.ApiResponse;
import com.hengshucredit.rule.server.security.ConsoleAccessDeniedException;
import com.hengshucredit.rule.server.security.RequirePermission;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 处理账户定价与计费策略相关的HTTP请求，接口统一以 {@code /api/rule/billing/control} 为前缀。 */
@RestController
@RequestMapping("/api/rule/billing/control")
@RequirePermission("billing:view")
public class BillingControlController {
    private final JdbcTemplate jdbc;
    private final BillingProducts products;
    private final BillingEngine engine;
    private final BillingAccess access;

    /**
     * 初始化计费策略所需的协作组件。
     *
     * @param jdbc 在指定数据源上执行SQL的模板
     * @param products 产品
     * @param engine 引擎
     * @param access 访问
     */
    public BillingControlController(JdbcTemplate jdbc, BillingProducts products, BillingEngine engine, BillingAccess access) {
        this.jdbc=jdbc;
        this.products=products;
        this.engine=engine;
        this.access=access;
    }

    /**
     * 返回当前账户可管理的计费产品、账户及方案目录。通过 {@code GET /api/rule/billing/control/catalog} 调用。
     *
     * @return 包含{@code projects}、{@code accounts}、{@code products}、{@code plans}等字段的响应
     * @throws IllegalStateException 未知的账单配置类别
     */
    @GetMapping("/catalog")
    public ApiResponse<Map<String,Object>> catalog() {
        var projects = jdbc.queryForList("SELECT id,project_code AS code,project_name AS name FROM rule_project WHERE status=1 ORDER BY id")
                .stream().filter(p->access.can("billing:view", ((Number)p.get("id")).longValue())).toList();
        Map<Long,JSONObject> accounts=new LinkedHashMap<>();
        jdbc.query("""
                SELECT a.id,COALESCE(a.project_id,0),a.auth_code,a.auth_name,a.institution_id,
                  a.project_access_mode,CASE WHEN a.institution_id IS NOT NULL AND COALESCE(i.status,0)<>1
                    OR a.project_id IS NOT NULL AND COALESCE(p.status,0)<>1 THEN 0 ELSE a.status END
                FROM rule_project_auth a LEFT JOIN rule_auth_institution i ON i.id=a.institution_id
                LEFT JOIN rule_project p ON p.id=a.project_id ORDER BY a.id
                """,rs->{
            long project=rs.getLong(2);
            if (!access.canViewAccount(project)) return;
            var a=new JSONObject();
            a.put("id",rs.getLong(1));
            a.put("projectId",project);
            a.put("code",rs.getString(3));
            a.put("name",rs.getString(4));
            a.put("institutionId",rs.getObject(5));
            a.put("allProjects","ALL".equals(rs.getString(6)));
            a.put("status",rs.getInt(7));
            a.put("accessProjectIds",new ArrayList<Long>());
            accounts.put(rs.getLong(1),a);
        });
        Map<Long,List<Long>> grants=new LinkedHashMap<>();
        jdbc.query("SELECT auth_id,project_id FROM rule_auth_project_grant",rs->{
            if(accounts.containsKey(rs.getLong(1))&&access.can("billing:view",rs.getLong(2)))
                grants.computeIfAbsent(rs.getLong(1),ignored->new ArrayList<>()).add(rs.getLong(2));
        });
        grants.forEach((id,ids)->accounts.get(id).put("accessProjectIds",ids));
        List<JSONObject> plans=new ArrayList<>(),policies=new ArrayList<>(),funds=new ArrayList<>();
        jdbc.query("SELECT id,project_id,kind,auth_id,version_no,config_json FROM rule_billing_policy WHERE kind<>'FUND' ORDER BY id",rs->{
            long project=rs.getLong(2);
            if(!access.can("billing:view",project))return;
            Long auth=rs.getObject(4,Long.class);
            if(auth!=null&&!accounts.containsKey(auth))return;
            var d=JSON.parseObject(rs.getString(6));
            long id=rs.getLong(1);
            d.put("version",rs.getInt(5));
            d.put("id",id);
            switch(rs.getString(3)){
                case "PLAN" -> plans.add(d);
                case "POLICY" -> policies.add(d);
                case "ACCOUNT" -> {
                    var a=accounts.get(auth);
                    a.put("configId",id);
                    for(String field:List.of("version","restricted","stop","warn","grants","recipients","cc"))
                        if(d.containsKey(field))a.put(field,d.get(field));
                }
                default -> throw new IllegalStateException("未知的账单配置类别");
            }
        });
        return ApiResponse.ok(Map.of("projects",projects,"accounts",accounts.values(),"products",products.catalog(access),
                "plans",plans,"policies",policies,"funds",funds));
    }

    /**
     * 在受理前试算请求命中的策略和预计费用。通过 {@code POST /api/rule/billing/control/preview} 调用。
     *
     * @param input 请求体，供本次处理读取的输入字段
     * @return 封装业务结果和状态的接口响应
     * @throws ConsoleAccessDeniedException 该账户或产品不可用
     */
    @PostMapping("/preview")
    public ApiResponse<Map<String,Object>> preview(@RequestBody JSONObject input) {
        long project=input.getLongValue("projectId");
        String type=input.getString("productType");
        long auth=input.getLongValue("authId");
        if(input.get("projectId")==null || project<0 || auth<=0 ||
                !access.can("RULE".equals(type)?"rule:view":"experiment:view",project))
            throw new ConsoleAccessDeniedException("该账户或产品不可用");
        access.requireRead(project);
        access.requireRecipients(auth);
        access.requireWallet(auth);
        String channel = input.getString("channel");
        if (channel == null) channel = "EXPERIMENT".equals(type) ? "EXPERIMENT" : "SYNC";
        var reason = ProductAccess.unavailable(jdbc,ProductAccess.credential(jdbc,auth),project,type,input.getLongValue("apiId"),channel);
        if (reason != null) return ApiResponse.ok(Map.of("blocked",true,"status","BLOCKED","reason",reason,
                "fee",java.math.BigDecimal.ZERO,"warnings",List.of()));
        return ApiResponse.ok(engine.preview(input));
    }
}
