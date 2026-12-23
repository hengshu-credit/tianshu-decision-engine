package com.hengshucredit.rule.server.governance;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.billing.BillingAccess;
import com.hengshucredit.rule.server.billing.BillingBindings;
import com.hengshucredit.rule.server.billing.BillingEngine;
import com.hengshucredit.rule.server.billing.BillingProducts;
import com.hengshucredit.rule.server.billing.ProductAccess;
import com.hengshucredit.rule.server.consolelogin.ConsoleMailService;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/** 仅已批准的投影参与计费。充值单不可更新、删除、覆盖或恢复。 */
@Component
public final class BillingPolicyAdapter implements GovernedResourceAdapter {
    private final JdbcTemplate jdbc;
    private final BillingAccess access;
    private final ConsoleProjectAccess projects;
    private final BillingProducts products;
    private final BillingEngine engine;
    private final BillingBindings bindings;
    @jakarta.annotation.Resource private com.hengshucredit.rule.server.publish.RulePushService push;

    /**
     * 装配客户计费审批所需的权限、产品、计价和资金服务。
     *
     * @param jdbc 账单配置数据库访问入口
     * @param access 账户和凭据权限校验
     * @param projects 控制台项目权限校验
     * @param products 可计费产品查询
     * @param engine 充值入账引擎
     * @param bindings 计价方案绑定校验
     */
    public BillingPolicyAdapter(JdbcTemplate jdbc, BillingAccess access, ConsoleProjectAccess projects,
                                BillingProducts products, BillingEngine engine, BillingBindings bindings) {
        this.bindings = bindings;
        this.jdbc = jdbc;
        this.access = access;
        this.projects = projects;
        this.products = products;
        this.engine = engine;
    }

    /**
     * 标识账户、方案、策略和充值单共用的审批类型。
     *
     * @return 客户计费类型码 BILLING_POLICY
     */
    @Override public String resourceType() { return GovernanceResourceTypes.BILLING_POLICY; }

    /**
     * 查询计费策略前核对所属项目权限，账户配置额外检查收件人访问权限。
     *
     * @param id 计费策略表主键
     * @return 供审批比对和应用的配置快照
     */
    @Override public ResourceSnapshot loadEffective(Long id) {
        var row = jdbc.queryForMap("SELECT project_id,config_json FROM rule_billing_policy WHERE id=?", id);
        projects.requirePermission("billing:view", ((Number)row.get("project_id")).longValue());
        var json = JSON.parseObject(row.get("config_json").toString());
        if ("ACCOUNT".equals(json.getString("kind"))) access.requireRecipients(json.getLongValue("authId"));
        json.put("id",id);
        return snapshot(json);
    }

    /**
     * 将客户计费业务数据序列化为生效快照。
     *
     * @param data 已确认权限范围的计费字段
     * @return 供审批比对和应用的配置快照
     */
    private static ResourceSnapshot snapshot(JSONObject data) {
        return new ResourceSnapshot(CanonicalJson.write(data),"ACTIVE",null,null);
    }

    /**
     * 根据配置种类核对项目和账户归属，移除版本及不适用的绑定字段。
     *
     * @param draft 待处理的资源草稿快照
     * @return 供审批比对和应用的配置快照
     */
    @Override public ResourceSnapshot normalizeDraft(ResourceSnapshot draft) {
        JSONObject data = new JSONObject(CanonicalJson.readMap(draft.snapshotJson()));
        String kind = data.getString("kind");
        check(kind != null && Set.of("ACCOUNT","POLICY","FUND","PLAN").contains(kind),"未知账单配置类型");
        check(data.getLong("projectId")!=null && data.getLongValue("projectId")>=0,"请选择配置项目");
        data.put("projectId",data.getLong("projectId"));
        data.remove("version");
        if (!"POLICY".equals(kind)) data.remove("scope");
        if ("PLAN".equals(kind)) data.remove("authId");
        if ("POLICY".equals(kind) && data.getLong("authId") != null) {
            access.requireRecipients(data.getLongValue("authId"));
        }
        if ("ACCOUNT".equals(kind) || "FUND".equals(kind)) {
            Long auth = data.getLong("authId");
            check(auth!=null && auth>0 && access.owner(auth)==data.getLongValue("projectId"),"账户归属不匹配");
            access.requireAccount(auth,"FUND".equals(kind));
        }
        return snapshot(data);
    }

    /**
     * 默认按更新动作检查计费策略。
     *
     * @param draft 待处理的资源草稿快照
     * @return 预检问题列表，通过时为空
     */
    @Override public List<GovernanceIssue> validate(ResourceSnapshot draft) { return validate(draft,"UPDATE"); }

    /**
     * 执行账单配置预检，将参数、日期和 JSON 异常转为审批问题。
     *
     * @param draft 待处理的资源草稿快照
     * @param action 本次申请的生命周期动作
     * @return 预检问题列表，通过时为空
     */
    @Override public List<GovernanceIssue> validate(ResourceSnapshot draft,String action) {
        try {
            verify(JSON.parseObject(draft.snapshotJson()),action);
            return List.of();
        } catch (IllegalArgumentException | java.time.DateTimeException | com.alibaba.fastjson.JSONException ex) {
            return List.of(GovernanceIssue.error("BILLING_POLICY_INVALID",ex.getMessage(),resourceType(),null,"$"));
        }
    }

    /**
     * 在计费条件不成立时中止当前预检。
     *
     * @param pass 必须成立的业务条件
     * @param error 失败时展示的业务提示
     */
    private static void check(boolean pass,String error) {
        if(!pass) throw new IllegalArgumentException(error);
    }
    /**
     * 校验计费文本字段的必填和长度限制。
     *
     * @param value 计费配置对象
     * @param key 配置字段名
     * @param limit 允许的最大字符数
     * @return 校验通过的原始文本
     */
    private static String required(JSONObject value,String key,int limit) {
        String text=value.getString(key);
        check(text!=null && !text.isBlank() && text.length()<=limit,"字段 "+key+" 不能为空或超过 "+limit+" 字符");
        return text;
    }
    /**
     * 检查必填选项是否为支持的业务取值。
     *
     * @param value 计费配置对象
     * @param key 配置字段名
     * @param options 允许的配置值
     */
    private static void option(JSONObject value,String key,String... options) {
        check(List.of(options).contains(required(value,key,32)),"不支持的字段值 "+key);
    }
    /**
     * 检查金额符号、整数位和小数位，最多十二位整数及六位小数。
     *
     * @param o 价格或资金配置
     * @param key 配置字段名
     * @param zero 是否允许零金额
     * @return 通过检查的十进制金额
     */
    private static BigDecimal price(JSONObject o,String key,boolean zero) {
        BigDecimal v=o.getBigDecimal(key);
        check(v!=null && v.signum()>=(zero?0:1) && v.scale()<=6 && v.precision()-v.scale()<=12,"金额无效或超过六位小数："+key);
        return v;
    }
    /**
     * 校验账期或折扣期必须含两个日期且结束不早于开始。
     *
     * @param a 两个 ISO 日期文本组成的数组
     * @return 依次为开始和结束日期
     */
    private static LocalDate[] dates(JSONArray a) {
        check(a!=null && a.size()==2,"请设置完整起止日期");
        LocalDate start=LocalDate.parse(a.getString(0)),end=LocalDate.parse(a.getString(1));
        check(!end.isBefore(start),"结束日期早于开始日期");
        return new LocalDate[]{start,end};
    }
    /**
     * 确认计费字段引用由类型及正数 ID 组成。
     *
     * @param key 冒号分隔的资源类型和字段 ID
     */
    private static void reference(String key) {
        check(key!=null && key.matches("[A-Z_]+:[1-9][0-9]{0,18}"),"请按类型与字段 ID 选择计费字段");
    }
    /**
     * 检查次数或人数为不超过十二位的整数。
     *
     * @param o 包含数量限制的配置
     * @param key 配置字段名
     * @param zero 是否允许零值
     */
    private static void positive(JSONObject o,String key,boolean zero) {
        String raw=o.getString(key);
        check(raw!=null && raw.matches("[0-9]{1,12}") && (zero || Long.parseLong(raw)>0),"无效的次数或人数："+key);
    }

    /**
     * 核对项目可用性并按方案、账户、策略或充值单分别校验，拒绝不支持的生命周期动作。
     *
     * @param d 待审批的账单配置
     * @param action 本次申请的生命周期动作
     */
    private void verify(JSONObject d,String action) {
        check(Set.of("CREATE","UPDATE","RESTORE").contains(action),"账单配置仅支持新增、修改和恢复新版本");
        required(d,"name",128);
        required(d,"code",128);
        long project=d.getLongValue("projectId");
        check(project>=0 && (project==0 || !jdbc.queryForList("SELECT id FROM rule_project WHERE id=? AND status=1", Long.class,project).isEmpty()),"所属项目不可用");
        switch(d.getString("kind")){
            case "PLAN" -> {
                validatePlan(d);
                if (!"CREATE".equals(action) && d.getLong("id") != null) bindings.validatePlan(d.getLongValue("id"), d);
            }
            case "ACCOUNT" -> {
                long auth=d.getLongValue("authId");
                access.requireAccount(auth,false);
                check(access.owner(auth)==project,"凭据归属有误");
                check(d.get("restricted") instanceof Boolean && d.get("stop") instanceof Boolean,"请明确授权和余额不足处理方式");
                price(d,"warn",true);
                JSONArray grants=d.getJSONArray("grants");
                check(grants!=null && grants.size()<=2000,"授权清单无效");
                var caller = ProductAccess.credential(jdbc,auth);
                Set<String> selected = new HashSet<>();
                for(int i=0;i<grants.size();i++) {
                    var grant=grants.getJSONObject(i);
                    long owner=grant.getLongValue("projectId");
                    check(grant.getLong("projectId")!=null && caller != null && caller.allows(owner),"不能超出凭据的项目授权");
                    checkProduct(grant,owner);
                    JSONArray channels=grant.getJSONArray("channels");
                    String type = grant.getString("productType");
                    long id = grant.getLongValue("apiId");
                    check(selected.add(owner + "/" + type + "/" + id),"同一产品请合并选择授权入口");
                    check(channels!=null && !channels.isEmpty(),"请明确授权的接口入口");
                    for (int j=0;j<channels.size();j++) {
                        String reason = ProductAccess.unavailable(jdbc,caller,owner,type,id,channels.getString(j));
                        check(reason == null,reason);
                    }
                }
                validateRecipients(d);
            }
            case "POLICY" -> validatePolicy(d,project);
            case "FUND" -> validateFund(d,project,action);
            default -> throw new IllegalArgumentException("未知配置");
        }
    }

    /**
     * 检查收件和抄送地址的格式与总数，跨组忽略大小写去重校验。
     *
     * @param d 包含 recipients 和 cc 的账户配置
     */
    static void validateRecipients(JSONObject d) {
        var recipients = d.getJSONArray("recipients");
        var copies = d.getJSONArray("cc");
        check(copies == null || copies.isEmpty() || recipients != null && !recipients.isEmpty(), "填写抄送时须至少有一位收件人");
        Set<String> seen = new HashSet<>();
        for (var group : new JSONArray[]{recipients, copies}) {
            if (group == null) continue;
            check(group.size() + seen.size() <= 50, "收件人与抄送合计最多 50 位");
            for (int i = 0; i < group.size(); i++) {
                String raw = group.getString(i);
                check(raw != null && raw.length() <= 320 && !raw.matches("(?s).*[\\r\\n].*"), "无效的收件地址");
                String email = raw.replaceFirst("^[^<>@]*<([^<>]+)>$","$1").strip();
                check(ConsoleMailService.validBillRecipient(email) && seen.add(email.toLowerCase(java.util.Locale.ROOT)),
                        "收件人或抄送地址重复或无效");
            }
        }
    }

    /**
     * 限定充值单只能新增，核对资金权限、金额及专款绑定的预充值方案。
     *
     * @param d 充值单配置
     * @param project 资金归属项目主键
     * @param action 本次申请的生命周期动作
     */
    private void validateFund(JSONObject d, long project, String action) {
        check("CREATE".equals(action),"已入账的充值单不能修改或恢复");
        long auth=d.getLongValue("authId");
        check(access.owner(auth)==project,"资金归属项目不匹配");
        access.requireAccount(auth,true);
        price(d,"sum",false);
        required(d,"ref",128);
        if(d.getLongValue("planId")>0) {
            long plan=d.getLongValue("planId");
            check(!jdbc.queryForList("SELECT id FROM rule_billing_policy WHERE kind='PLAN' AND id=? AND project_id IN (0,?)",Long.class,plan,project).isEmpty(),"充值方案不可用");
            check(bindings.supportsPrepayment(auth,project,plan), "专款须绑定该账户实际可用的预充值方案");
        }
    }

    /**
     * 核对规则或实验的查看权限、发布状态和项目归属。
     *
     * @param d 包含产品类型与接口 ID 的配置
     * @param project 目标项目主键
     */
    private void checkProduct(JSONObject d,long project) {
        option(d,"productType","RULE","EXPERIMENT");
        String type=d.getString("productType");
        projects.requirePermission("RULE".equals(type)?"rule:view":"experiment:view",project);
        check(products.valid(project,type,d.getLongValue("apiId")),"产品未发布或不属于目标项目");
    }

    /**
     * 校验计价标准、优惠、阶梯和阶段价，限制档位上限与重叠日期。
     *
     * @param d 计价方案配置
     */
    private static void validatePlan(JSONObject d) {
        option(d,"method","fixed","tiered","period");
        option(d,"standard","query","hit","api");
        option(d,"first","none","calls","hits","people");
        if("api".equals(d.getString("standard"))) reference(d.getString("apiKey"));
        if(d.getString("hitKey")!=null && !d.getString("hitKey").isBlank()) reference(d.getString("hitKey"));
        if(!"none".equals(d.getString("first"))){
            positive(d,"limit",false);
            price(d,"firstPrice",true);
            if("people".equals(d.getString("first"))) reference(d.getString("identity"));
        }
        if(d.getBooleanValue("timed")) {
            dates(d.getJSONArray("discountDates"));
            price(d,"timedPrice",true);
        }
        JSONArray tiers=d.getJSONArray("tiers");
        boolean tiered="tiered".equals(d.getString("method"));
        if(tiered) option(d,"basis","calls","paid");
        check(tiers!=null && !tiers.isEmpty() && tiers.size()<=100 && (tiered || tiers.size()==1),"计价档位不正确");
        long last=0;
        for(int i=0;i<tiers.size();i++){
            var t=tiers.getJSONObject(i);
            price(t,"price",false);
            if(i==tiers.size()-1)check(t.get("end")==null,"尾档须无上限");
            else {
                positive(t,"end",false);
                check(t.getLongValue("end")>last,"阶梯上限须逐档递增");
                last=t.getLongValue("end");
            }
        }
        if("period".equals(d.getString("method"))){
            var stages=d.getJSONArray("stages");
            check(stages!=null&&!stages.isEmpty()&&stages.size()<=100,"请配置价格阶段");
            List<LocalDate[]> ranges=new ArrayList<>();
            for(int i=0;i<stages.size();i++){
                var t=stages.getJSONObject(i);
                price(t,"price",false);
                LocalDate[] range=dates(t.getJSONArray("dates"));
                for(var old:ranges)check(range[1].isBefore(old[0])||range[0].isAfter(old[1]),"定价时间重叠");
                ranges.add(range);
            }
        }
    }

    /**
     * 按策略范围校验账户、产品、结算方式、配额和价格，并复核方案绑定。
     *
     * @param d 客户计费策略
     * @param project 策略作用项目主键
     */
    private void validatePolicy(JSONObject d,long project){
        check(d.getInteger("scope")!=null,"请选择作用范围");
        int scope=d.getIntValue("scope");
        check(scope>=0&&scope<=4,"错误的策略范围");
        boolean product=scope==0||scope==3;
        if(product)checkProduct(d,project);
        else check(d.getLong("apiId")==null,"共享范围不能指定具体接口");
        if(scope<=2){
            long auth=d.getLongValue("authId");
            access.requireRecipients(auth);
            check(scope==2?access.owner(auth)==project:access.allowed(auth,project),"账户与策略项目不匹配");
            if (product) {
                String type = d.getString("productType");
                String reason = ProductAccess.unavailable(jdbc,ProductAccess.credential(jdbc,auth),project,type,
                        d.getLongValue("apiId"), "RULE".equals(type) ? "SYNC" : "EXPERIMENT");
                check(reason == null, reason);
            }
        } else check(d.getLong("authId")==null,"共享范围不能绑定单个账户");
        option(d,"settlement","inherit","prepaid","postpaid");
        option(d,"priceMode","custom","percent","list");
        check(d.get("enabled") instanceof Boolean && d.get("hard") instanceof Boolean,"策略状态与超限处理不能为空");
        if(d.getJSONArray("period")!=null&&!d.getJSONArray("period").isEmpty())dates(d.getJSONArray("period"));
        if("custom".equals(d.getString("priceMode")))price(d,"contractPrice",false);
        if("percent".equals(d.getString("priceMode"))) {
            positive(d,"percent",false);
            check(d.getIntValue("percent")<=100,"折扣比例不能超过100");
        }
        if(d.get("people")!=null)reference(d.getString("personKey"));
        for(String key:List.of("calls","paid","people"))if(d.get(key)!=null)positive(d,key,true);
        Long plan=d.getLong("planId");
        if(plan!=null){
            var plans = jdbc.queryForList("SELECT config_json FROM rule_billing_policy WHERE id=? AND kind='PLAN' AND project_id IN (0,?)",String.class,plan,project);
            check(!plans.isEmpty(), "请选择全局或当前项目的计价方案");
            bindings.validatePolicy(d, JSON.parseObject(plans.get(0)));
        } else {
            check("list".equals(d.getString("priceMode")),"请为专属价格绑定计价方案");
            bindings.validatePolicy(d, null);
        }
    }

    /**
     * 提取客户策略和充值单中明确指定的计价方案依赖。
     *
     * @param draft 待处理的资源草稿快照
     * @return 带引用路径和目标主键的依赖列表
     */
    @Override public List<ResourceDependencyRef> collectDependencies(ResourceSnapshot draft) {
        var d=JSON.parseObject(draft.snapshotJson());
        Long plan=d.getLong("planId");
        if (plan==null || plan<=0 || !Set.of("POLICY","FUND").contains(d.getString("kind"))) return List.of();
        return List.of(new ResourceDependencyRef(resourceType(),plan,resourceType(),"$.planId","PRICED_BY",true));
    }

    /**
     * 比较审批前后的客户计费配置。
     *
     * @param left 变更前的快照
     * @param right 变更后的快照
     * @return 按配置路径列出的变化
     */
    @Override public ResourceDiff diff(ResourceSnapshot left,ResourceSnapshot right){return JsonResourceDiff.compare(left,right);}

    /**
     * 复核身份后写入新版本。充值要求另一名操作人复核并入账，账户和策略变化在提交后通知客户端。
     *
     * @param context 审批动作、目标版本和待应用快照
     * @return 实际写入的主键、版本及生效状态
     */
    @Override public AppliedResource apply(ApprovalApplyContext context) {
        check(!context.reuseVersion()&&!context.draftWrite(),"计价配置须审批发布为新版本");
        JSONObject d=JSON.parseObject(context.snapshot().snapshotJson());
        if (context.isolatedPublication()) {
            check(context.requestId()!=null && context.resourceId()!=null && context.resourceId().equals(d.getLong("id"))
                    && !"FUND".equals(d.getString("kind")), "只有既有计价配置可审批发布独立版本");
        }
        if (!"PLAN".equals(d.getString("kind")) && d.getLong("authId") != null)
            ProductAccess.lock(jdbc,d.getLongValue("authId"));
        verify(d,context.action());
        long project=d.getLongValue("projectId");
        if (project == 0 && "ACCOUNT".equals(d.getString("kind")))
            ProductAccess.requireAccountAction(jdbc,projects,d,"approve");
        String kind=d.getString("kind");
        boolean policy="POLICY".equals(kind);
        Long auth="PLAN".equals(kind)?null:d.getLong("authId");
        Long product=policy?d.getLong("apiId"):null;
        String type=product==null?null:d.getString("productType");
        Integer level=policy?d.getInteger("scope"):null;
        if (Integer.valueOf(2).equals(level) && project == 0) projects.requireUnrestrictedPermissions("billing:approve");
        String target=switch(kind){
            case "ACCOUNT" -> "A/"+auth;
            case "POLICY" -> level+"/"+project+"/"+auth+"/"+type+"/"+product;
            case "FUND" -> "F/"+d.getString("ref");
            default -> null;
        };
        Long id=context.resourceId();
        if("FUND".equals(kind)){
            Long actor=projects.current()==null?null:projects.current().userId();
            var applicant=jdbc.queryForObject("SELECT actor_user_id FROM governance_approval_request WHERE id=?",Long.class,context.requestId());
            check(actor!=null&&applicant!=null&&!actor.equals(applicant),"充值须由另一名具备资金权限的操作人复核");
        }
        if(id!=null){
            var old=jdbc.queryForMap("SELECT kind,project_id,target_key FROM rule_billing_policy WHERE id=? FOR UPDATE",id);
            check(kind.equals(old.get("kind")) && project==((Number)old.get("project_id")).longValue()
                    && Objects.equals(old.get("target_key"),target),"不得修改已生效配置的类型、归属或绑定对象");
        }
        if ("PLAN".equals(kind) && id != null && !Objects.equals(id,d.getLong("id"))) bindings.validatePlan(id,d);
        // 完成权限、身份和依赖核对后，仅由治理层保存配置快照。余额、授权和计费缓存保持原状。
        if (context.isolatedPublication()) return new AppliedResource(id, context.nextVersionNo(), "ACTIVE", null);
        d.remove("id");
        d.remove("version");
        String json=CanonicalJson.write(d);
        if(context.insertRoot()){
            var holder=new org.springframework.jdbc.support.GeneratedKeyHolder();
            jdbc.update(connection->{
                var ps=connection.prepareStatement("""
                    INSERT INTO rule_billing_policy (kind,scope,project_id,auth_id,product_type,product_id,scope_level,code,name,target_key,config_json,version_no)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
                    """,java.sql.Statement.RETURN_GENERATED_KEYS);
                Object[] args={kind,project==0?"GLOBAL":"PROJECT",project,auth,type,product,level,d.getString("code"),d.getString("name"),target,json,context.nextVersionNo()};
                for(int i=0;i<args.length;i++)ps.setObject(i+1,args[i]);
                return ps;
            },holder);
            id=Objects.requireNonNull(holder.getKey()).longValue();
        }else{
            check(id!=null && jdbc.update("UPDATE rule_billing_policy SET code=?,name=?,config_json=?,version_no=? WHERE id=?",
                    d.getString("code"),d.getString("name"),json,context.nextVersionNo(),id)==1,"生效配置不存在");
        }
        if("FUND".equals(kind))engine.credit(id,d);
        if ("ACCOUNT".equals(kind) || policy) {
            var message = new com.hengshucredit.rule.model.dto.RulePushMessage();
            message.setOperationId("billing-"+context.requestId());
            message.setAction("BILLING_REFRESH");
            message.setScope(project==0?"GLOBAL":"PROJECT");
            if (project>0) message.setProjectCode(jdbc.queryForObject("SELECT project_code FROM rule_project WHERE id=?",String.class,project));
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization(){
                        /**
                         * 事务提交后发送计费刷新通知，使客户端重新确认访问范围。
                         */
                        @Override public void afterCommit(){push.push(message);}
                    });
        }
        return new AppliedResource(id,context.nextVersionNo(),"ACTIVE",null);
    }
}
