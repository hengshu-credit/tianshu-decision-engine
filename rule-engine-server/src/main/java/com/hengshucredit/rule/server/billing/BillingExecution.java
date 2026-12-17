package com.hengshucredit.rule.server.billing;

import com.alibaba.fastjson.JSON;
import com.hengshucredit.rule.model.PlatformException;
import com.hengshucredit.rule.model.dto.RuleExperimentExecuteRequest;
import com.hengshucredit.rule.model.dto.RuleExperimentExecuteResult;
import com.hengshucredit.rule.model.dto.RuleResult;
import com.hengshucredit.rule.model.entity.RulePublished;
import com.hengshucredit.rule.server.service.ExecutionDispatch;
import com.hengshucredit.rule.server.service.HttpExecutionReceipts;
import com.hengshucredit.rule.server.service.RuleExecutionStateService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.List;
import java.util.Map;

/** 只在根业务订单的登记与租约终结事务内改动额度。 */
@Service
public class BillingExecution {
    private final BillingEngine engine;
    private final BillingProducts products;
    private final JdbcTemplate jdbc;

    /**
     * 初始化计费执行记录所需的协作组件。
     *
     * @param engine 引擎
     * @param products 产品
     * @param jdbc 在指定数据源上执行SQL的模板
     */
    public BillingExecution(BillingEngine engine, BillingProducts products, JdbcTemplate jdbc) {
        this.engine=engine;
        this.products=products;
        this.jdbc=jdbc;
    }

    /**
     * 取得对账使用的请求流水号。供 {@code key} 使用。
     *
     * @param fallback 未取得有效值时的备用值
     * @return 对账使用的请求流水号
     * @throws IllegalArgumentException 业务请求编号长度不能超过128且不允许控制字符
     */
    private static String requestNo(String fallback) {
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes a) {
            String value=a.getRequest().getHeader("X-Billing-Request-No");
            if(value!=null&&!value.isBlank()){
                if(value.length()>128 || value.chars().anyMatch(Character::isISOControl))
                    throw new IllegalArgumentException("业务请求编号长度不能超过128且不允许控制字符");
                return value;
            }
        }
        return fallback!=null && fallback.length()<=256 ? fallback : null;
    }

    /**
     * 保留现有传输幂等。显式重查使用同一业务编号与新传输键生成独立执行实例。
     *
     * @param key 查找或写入时使用的键
     * @param dispatch 分发
     * @param project 当前项目记录
     * @param type 用于选择处理分支的类型
     * @param product 产品
     * @return 用于区分计费执行记录的键
     */
    public String key(String key, ExecutionDispatch dispatch, long project, String type, long product) {
        if(dispatch==null || !(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes a))return key;
        String header=a.getRequest().getHeader(HttpExecutionReceipts.HEADER);
        if(header==null||requestNo(null)==null||!engine.hasPolicy(dispatch.authId(),project,type,product))return key;
        return HttpExecutionReceipts.digest(List.of("BILLING_ATTEMPT",key,requestNo(null),header));
    }

    /**
     * 在登记根规则请求时准备客户计费信息。调用入口见 {@code RuleIdempotencyService.enqueue}。
     *
     * @param trace 当前追踪信息
     * @param d 执行分发
     * @param project 当前项目记录
     * @param rule 已发布的规则脚本和版本信息
     * @param params 本次调用的业务参数，键为字段原名
     */
    public void admitRule(String trace, ExecutionDispatch d,long project,RulePublished rule,Map<String,Object> params) {
        if (d==null) return;
        Long id=rule.getDefinitionId();
        requireActive(d,project,"RULE",id,d.openContract() ? "OPEN" : "SYNC");
        engine.admitResolved(trace, d.authId(), project, "RULE", id, d.openContract() ? "OPEN" : "SYNC",
                () -> products.published(rule), params, requestNo(null));
    }

    /**
     * 登记实验根订单对应的额度和价格。调用入口见 {@code RuleExperimentExecutionStateService.enqueue}。
     *
     * @param trace 当前追踪信息
     * @param d 执行分发
     * @param project 当前项目记录
     * @param id 分流实验主键
     * @param request 分流实验的业务输入和调用选项
     */
    public void admitExperiment(String trace, ExecutionDispatch d, long project, long id, RuleExperimentExecuteRequest request) {
        if (d == null) return;
        requireActive(d,project,"EXPERIMENT",id,"EXPERIMENT");
        engine.admitResolved(trace, d.authId(), project, "EXPERIMENT", id, "EXPERIMENT",
                () -> "FIXED".equals(request.getVersionMode()) ? products.fixedExperiment(id,request.getVersionId())
                        : products.resolve("EXPERIMENT", id),
                request.getParams(), requestNo(request.getRequestKey()));
    }

    /**
     * 接单前锁定长期凭据并复核产品归属与调用入口。没有长期凭据的内部请求不走此检查。
     *
     * @param dispatch 接单时保留的身份与执行配置
     * @param project 实际执行的项目主键
     * @param type 产品类型，规则或分流实验
     * @param id 对应产品的资源主键
     * @param channel 请求使用的调用渠道
     */
    private void requireActive(ExecutionDispatch dispatch, long project, String type, long id, String channel) {
        if (dispatch.authId() == null || dispatch.authId() <= 0) return;
        ProductAccess.lock(jdbc,dispatch.authId());
        var caller = ProductAccess.credential(jdbc,dispatch.authId());
        String reason = ProductAccess.unavailable(jdbc,caller,project,type,id,channel);
        if (reason != null || !java.util.Objects.equals(caller.institution(),dispatch.institutionId()))
            throw new PlatformException(com.hengshucredit.rule.model.PlatformCode.PRODUCT_UNAUTHORIZED,
                    reason == null ? "调用方机构已变更" : reason);
    }

    /**
     * 检查所选调用渠道能否使用该产品。调用入口见 {@code RuleIdempotencyService.enqueue}。
     *
     * @param d 执行分发
     * @param project 当前项目记录
     * @param type 用于选择处理分支的类型
     * @param id 目标记录主键
     */
    public void checkChannel(ExecutionDispatch d, long project,String type,long id) {
        engine.checkAccess(d.authId(), project, type, id, d.openContract()?"OPEN":"SYNC");
    }

    /**
     * 校验账户对规则产品的调用权限。调用入口见 {@code permitted}。
     *
     * @param state 状态
     */
    public void checkRule(RuleExecutionStateService.State state) {
        if(state==null)return;
        if(state.parentExperimentTrace()!=null){
            checkExperiment(state.parentExperimentTrace());
            return;
        }
        var dispatch=state.dispatch();
        if(dispatch!=null)engine.checkAccess(dispatch.authId(),state.projectId(),"RULE",state.definitionId(),
                dispatch.openContract()?"OPEN":"SYNC");
    }

    /**
     * 检查实验产品调用权限。调用入口见 {@code checkRule}。
     *
     * @param trace 当前追踪信息
     */
    public void checkExperiment(String trace) {
        jdbc.query("SELECT project_id,experiment_id,dispatch_json FROM rule_experiment_execution_state WHERE experiment_trace_id=?",
                rs->{
                    var dispatch=JSON.parseObject(rs.getString(3),ExecutionDispatch.class);
                    if(dispatch!=null)engine.checkAccess(dispatch.authId(),rs.getLong(1),"EXPERIMENT",rs.getLong(2),"EXPERIMENT");
                },trace);
    }

    /**
     * 判断指定规则是否在允许调用的范围内。调用入口见 {@code ExecutionQueue.recoverRule}。
     *
     * @param state 状态
     * @return 指定规则是否在允许调用的范围内
     */
    public boolean permitted(RuleExecutionStateService.State state) {
        try { checkRule(state); return true; }
        catch(PlatformException denied){return false;}
    }
    /**
     * 判断当前账户能否执行该分流实验。调用入口见 {@code ExecutionQueue.recoverExperiment}。
     *
     * @param trace 当前追踪信息
     * @return 满足条件时返回 true，否则返回 false
     */
    public boolean permittedExperiment(String trace) {
        try {checkExperiment(trace);return true;}
        catch(PlatformException denied){return false;}
    }
    /**
     * 计算客户端同步规则的可见范围。调用入口见 {@code ClientExecutionLogIngestionService.ingest}。
     *
     * @param authId 鉴权账户主键
     * @param projectId 业务所属项目的主键
     * @return 计费同步作用域
     */
    public BillingSyncScope syncScope(Long authId, Long projectId) {
        return BillingSyncScope.load(jdbc, authId, projectId);
    }

    /**
     * 判断当前调用是否纳入客户计费。调用入口见 {@code replacesLegacy}。
     *
     * @param trace 当前追踪信息
     * @return 当前调用是否纳入客户计费
     */
    public boolean managed(String trace){
        return trace!=null&&!jdbc.queryForList("SELECT 1 FROM rule_billing_order WHERE trace_id=?", Integer.class,trace).isEmpty();
    }

    /**
     * 判断本次结算是否取代历史计费路径。调用入口见 {@code RuleBillingService.buildEngineExecutionRecords}。
     *
     * @param trace 当前追踪信息
     * @return 本次结算是否取代历史计费路径
     */
    public boolean replacesLegacy(String trace){
        if(trace==null||trace.isBlank())return false;
        if(managed(trace))return true;
        return !jdbc.queryForList("""
                SELECT 1 FROM rule_execution_state child JOIN rule_billing_order b ON
                b.trace_id=JSON_UNQUOTE(JSON_EXTRACT(child.dispatch_json,'$.parentExperimentTrace'))
                WHERE child.root_trace_id=? AND b.product_type='EXPERIMENT' LIMIT 1
                """,Integer.class,trace).isEmpty();
    }

    /**
     * 按规则根订单的执行结局完成结算。调用入口见 {@code RuleIdempotencyService.completeStored}。
     *
     * @param state 状态
     * @param result 引擎执行结果及诊断
     */
    public void settleRule(RuleExecutionStateService.State state,RuleResult result) {
        var output=result.isSuccess()? BillingProducts.values(
                products.ruleFields(state.definitionId(),state.currentRevisionId()).outputs(),result.getResult(),true):Map.<String,Object>of();
        engine.settle(state.rootTraceId(),result.isSuccess(),output);
    }

    /**
     * 按实验根订单的执行结局完成结算。调用入口见 {@code RuleExperimentExecutionStateService.complete}。
     *
     * @param trace 当前追踪信息
     * @param result 分流实验执行结果
     */
    public void settleExperiment(String trace, RuleExperimentExecuteResult result) {
        var group=result.getProductionGroup();
        var output=group!=null && group.getRuleId()!=null && group.isSuccess()
                ?BillingProducts.values(products.ruleFields(group.getRuleId(),group.getRevisionId()).outputs(),group.getResult(),true)
                :Map.<String,Object>of();
        engine.settle(trace,result.isSuccess(),output);
    }

    /** 已由执行队列确认从未被领取的终止单可以释放。运行结果未知、暂停和可重试状态均不自动释放。 */
    @Scheduled(initialDelay=30000,fixedDelay=30000)
    public void releaseStopped(){
        var stopped=jdbc.queryForList("""
            SELECT b.trace_id FROM rule_billing_order b
            LEFT JOIN rule_execution_state r ON r.root_trace_id=b.trace_id
            LEFT JOIN rule_experiment_execution_state e ON e.experiment_trace_id=b.trace_id
            WHERE b.status='PENDING' AND b.report_pending=1
            AND ((r.status='FAILED_FINAL' AND r.attempt_no=0) OR (e.status='FAILED_FINAL' AND e.attempt_no=0))
            LIMIT 64
            """,String.class);
        for(String trace:stopped)engine.cancelBeforeStart(trace);
    }
}
