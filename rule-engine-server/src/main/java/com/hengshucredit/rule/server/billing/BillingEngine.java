package com.hengshucredit.rule.server.billing;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.hengshucredit.rule.model.PlatformCode;
import com.hengshucredit.rule.model.PlatformException;
import com.hengshucredit.rule.server.billing.BillingContracts.Match;
import com.hengshucredit.rule.server.billing.BillingContracts.Target;
import com.hengshucredit.rule.server.billing.BillingPricing.Outcome;
import com.hengshucredit.rule.server.billing.BillingPricing.Price;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.function.Supplier;

import static java.math.BigDecimal.ZERO;

/** 只在正式根订单首次受理和确认终态时调用。签约价格和额度所属月一经受理不再重新解析。 */
@Service
public class BillingEngine {
    private final JdbcTemplate jdbc;
    private final BillingContracts contracts;
    private final BillingUsage usage;
    private final BillingLedger ledger;
    private final BillingRejections rejections;

    /**
     * 初始化客户计费所需的协作组件。
     *
     * @param jdbc 在指定数据源上执行SQL的模板
     * @param contracts 契约
     * @param usage 用量
     * @param ledger 台账
     * @param rejections 拒绝记录
     */
    public BillingEngine(JdbcTemplate jdbc, BillingContracts contracts, BillingUsage usage,
                         BillingLedger ledger, BillingRejections rejections) {
        this.jdbc = jdbc;
        this.contracts = contracts;
        this.usage = usage;
        this.ledger = ledger;
        this.rejections = rejections;
    }

    /**
     * 判断目标产品是否受客户计费控制。调用入口见 {@code identified}。
     *
     * @param projectId 业务所属项目的主键
     * @param productType 产品类型
     * @param productId 计费产品主键
     * @return 目标产品是否受客户计费控制
     */
    public boolean controlled(long projectId, String productType, long productId) {
        return contracts.controlled(projectId, productType, productId);
    }

    /**
     * 检查该账户与产品是否已有调用策略。调用入口见 {@code BillingExecution.key}。
     *
     * @param auth 调用身份或鉴权配置
     * @param project 当前项目记录
     * @param type 用于选择处理分支的类型
     * @param product 产品
     * @return 该账户与产品是否已有调用策略
     */
    public boolean hasPolicy(Long auth, long project, String type, long product) {
        return auth != null && auth > 0 && !contracts.match(new Target(auth, project, type, product, null), false).rules().isEmpty();
    }

    /**
     * 检查配置在当前时间点是否生效。
     *
     * @return 配置在当前时间点是否生效
     */
    public boolean active() {
        return !jdbc.queryForList("SELECT 1 FROM rule_billing_policy WHERE kind IN ('ACCOUNT','POLICY') LIMIT 1",
                Integer.class).isEmpty();
    }

    /**
     * 在接单前核验调用权限。调用入口见 {@code BillingExecution.checkRule}。
     *
     * @param authId 鉴权账户主键
     * @param projectId 业务所属项目的主键
     * @param productType 产品类型
     * @param productId 计费产品主键
     * @param channel 通道
     */
    public void checkAccess(Long authId, long projectId, String productType, long productId, String channel) {
        Target target = new Target(authId, projectId, productType, productId, channel);
        if (!identified(target)) return;
        List<String> reasons = new ArrayList<>();
        contracts.match(target, false).check(target, null, reasons);
        if (!reasons.isEmpty()) throw denied(reasons);
    }

    /**
     * 确认请求是否具备用于计费的账户身份。供 {@code accept} 使用。
     *
     * @param target 目标
     * @return 请求是否具备用于计费的账户身份
     * @throws PlatformException 受控接口需要绑定长期项目凭据
     */
    private boolean identified(Target target) {
        if (target.auth() != null && target.auth() > 0) return true;
        if (controlled(target.project(), target.type(), target.id()))
            throw new PlatformException(PlatformCode.PRODUCT_UNAUTHORIZED, "受控接口需要绑定长期项目凭据");
        return false;
    }

    /**
     * 在资金复核流程中登记入账。
     *
     * @param configId 配置主键
     * @param fund 资金
     */
    @Transactional
    public void credit(long configId, JSONObject fund) {
        ledger.credit(configId, fund, now());
    }

    /**
     * 首次受理根订单，确定合同、执行额度及资金预留。
     *
     * @param trace 当前追踪信息
     * @param authId 鉴权账户主键
     * @param projectId 业务所属项目的主键
     * @param productType 产品类型
     * @param productId 计费产品主键
     * @param channel 通道
     * @param params 本次调用的业务参数，键为字段原名
     */
    @Transactional
    public void admit(String trace, Long authId, long projectId, String productType, long productId,
                      String channel, Map<String, Object> params) {
        admit(trace, authId, projectId, productType, productId, channel, params, null);
    }

    /**
     * 首次受理根订单，确定合同、执行额度及资金预留。
     *
     * @param trace 当前追踪信息
     * @param authId 鉴权账户主键
     * @param projectId 业务所属项目的主键
     * @param productType 产品类型
     * @param productId 计费产品主键
     * @param channel 通道
     * @param params 本次调用的业务参数，键为字段原名
     * @param requestNo 请求流水号
     */
    @Transactional
    public void admit(String trace, Long authId, long projectId, String productType, long productId,
                      String channel, Map<String, Object> params, String requestNo) {
        accept(trace, new Target(authId, projectId, productType, productId, channel), requestNo,
                (plan, rules) -> params == null ? Map.of() : params);
    }

    /**
     * 按已命中的生效配置决定是否加载发布快照，校验和输入取值必须来自同一份快照。
     *
     * @param trace 当前追踪信息
     * @param authId 鉴权账户主键
     * @param projectId 业务所属项目的主键
     * @param productType 产品类型
     * @param productId 计费产品主键
     * @param channel 通道
     * @param fields 在需要时提供值的回调
     * @param rawParams 原始参数
     * @param requestNo 请求流水号
     */
    @Transactional
    public void admitResolved(String trace, Long authId, long projectId, String productType, long productId,
                              String channel, Supplier<BillingProducts.Fields> fields, Object rawParams, String requestNo) {
        accept(trace, new Target(authId, projectId, productType, productId, channel), requestNo, (plan, rules) -> {
            BillingProducts.Fields published = fields.get();
            BillingProducts.requireCompatible(published, plan, rules);
            return BillingProducts.values(published.fields(), rawParams, false);
        });
    }

    /** 定义客户计费中请求参数的调用约定。 */
    @FunctionalInterface
    private interface Parameters {
        /**
         * 解析方案中生效的计价规则。
         *
         * @param plan 本次采用的处理方案
         * @param rules 规则
         * @return 方案中生效的计价规则
         */
        Map<String, Object> resolve(JSONObject plan, List<JSONObject> rules);
    }

    /**
     * 校验并登记已接受的客户订单。供 {@code admit} 使用。
     *
     * @param trace 当前追踪信息
     * @param target 目标
     * @param requestNo 请求流水号
     * @param parameters 参数
     */
    private void accept(String trace, Target target, String requestNo, Parameters parameters) {
        String reference = requestNo == null || requestNo.isBlank() ? trace : requestNo;
        try {
            if (!identified(target)) return;
            Match match = contracts.match(target, true);
            if (match.rules().isEmpty() && target.granted(match.account())) return;
            LocalDateTime time = now();
            Request request = new Request(trace, reference, time, parameters);
            evaluate(target, match, null, request, time.toLocalDate());
        } catch (PlatformException denied) {
            rejections.record(trace, target.auth(), target.project(), target.type(), target.id(), reference,
                    denied.getDetail() == null ? denied.getMessage() : denied.getDetail());
            throw denied;
        }
    }

    /**
     * 试算本次请求的计价和额度结果。
     *
     * @param input 供本次处理读取的输入字段，读取 {@code productType}、{@code channel}、{@code authId}等字段
     * @return 本次调用预计发生的费用和额度变化
     * @throws PlatformException 请选择鉴权账户
     */
    @Transactional(readOnly = true)
    public Map<String, Object> preview(JSONObject input) {
        String type = input.getString("productType");
        String channel = input.getString("channel");
        if (channel == null) channel = "EXPERIMENT".equals(type) ? "EXPERIMENT" : "SYNC";
        Target target = new Target(input.getLong("authId"), input.getLongValue("projectId"),
                type, input.getLongValue("apiId"), channel);
        if (!identified(target)) throw new PlatformException(PlatformCode.PARAMETER_INVALID, "请选择鉴权账户");
        LocalDate day = input.getString("date") == null ? now().toLocalDate() : LocalDate.parse(input.getString("date"));
        return evaluate(target, contracts.match(target, false), input, null, day);
    }

    /**
     * 封装客户计费使用的请求参数。
     *
     * @param trace 当前追踪信息
     * @param reference 当前字段或资源引用
     * @param time 时间
     * @param parameters 参数
     */
    private record Request(String trace, String reference, LocalDateTime time, Parameters parameters) {}

    /**
     * 按合同和请求输入计算适用条款。供 {@code accept} 使用。
     *
     * @param target 目标
     * @param match 匹配
     * @param preview 预览
     * @param request 请求
     * @param day 日期
     * @return 包含{@code blocked}、{@code status}、{@code reason}、{@code warnings}等字段的映射
     */
    private Map<String, Object> evaluate(Target target, Match match, JSONObject preview,
                                         Request request, LocalDate day) {
        boolean lock = request != null;
        List<String> reasons = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        match.check(target, day, reasons);
        if (!lock && match.rules().isEmpty() && reasons.isEmpty())
            return Map.of("blocked", false, "status", "LEGACY", "reason", "沿用原有计费项", "warnings", warnings);
        JSONObject winner = match.winner();
        if (winner == null && reasons.isEmpty()) reasons.add("未配置价格");
        if (lock && !reasons.isEmpty()) throw denied(reasons);
        if (winner == null) return Map.of("blocked", true, "status", "BLOCKED",
                "reason", String.join("、", reasons), "warnings", warnings, "fee", ZERO);
        long planId = winner.getLongValue("planId");
        JSONObject plan = contracts.plan(planId, target.project(), lock);
        JSONObject payment = match.payment();
        boolean prepaid = payment == null || !"postpaid".equals(payment.getString("settlement"));
        if (lock && !createOrder(request, target, winner, plan, prepaid)) return Map.of();
        LocalDate month = day.withDayOfMonth(1);
        String product = target.pool();
        // 范围固定，不以方案版本作为计数键。所有并发路径按相同字典序加锁。
        Map<String, String> fields = new TreeMap<>();
        String identity = "people".equals(plan.getString("first")) ? plan.getString("identity") : null;
        if ("people".equals(plan.getString("first")) && (identity == null || identity.isBlank()))
            throw BillingPricing.invalid();
        for (var rule : match.rules()) {
            String field = rule.get("people") == null ? null : rule.getString("personKey");
            if (rule.get("people") != null && (field == null || field.isBlank())) throw BillingPricing.invalid();
            if (identity == null && field != null && !field.isBlank()) identity = field;
            fields.put(pool(rule), field);
        }
        fields.put(product, identity);
        if (!lock && fields.values().stream().filter(Objects::nonNull).distinct().limit(2).count() > 1)
            return Map.of("blocked", true, "status", "BLOCKED", "fee", ZERO, "warnings", warnings,
                    "reason", "当前策略使用多个不同的人员识别字段，无法用单一查询主体试算");
        if (!lock && identity != null && (preview.getString("person") == null || preview.getString("person").isBlank()))
            return Map.of("blocked", true, "status", "BLOCKED", "fee", ZERO, "warnings", warnings,
                    "reason", "本次试算需要填写查询主体");
        String hitKey = plan.getString("hitKey");
        boolean needsFields = identity != null || hitKey != null && !hitKey.isBlank()
                || "api".equals(plan.getString("standard"));
        Map<String, Object> params = lock && needsFields ? request.parameters.resolve(plan, match.rules()) : Map.of();
        var buckets = new LinkedHashMap<String, BillingUsage.Bucket>();
        var people = new LinkedHashMap<String, BillingUsage.Person>();
        for (String key : fields.keySet()) buckets.put(key, usage.read(key, month, lock));
        for (String key : fields.keySet()) {
            String field = fields.get(key);
            Object value = field == null ? null : lock ? params.get(field) : preview.get("person");
            people.put(key, usage.subject(key, month, buckets.get(key), field, value, lock));
        }
        var used = buckets.get(product);
        var subject = people.get(product);
        JSONObject snapshot = new JSONObject();
        snapshot.put("plan", plan);
        snapshot.put("policy", winner);
        snapshot.put("payment", payment == null ? null : payment.getLong("id"));
        snapshot.put("prepaid", prepaid);
        snapshot.put("date", day.toString());
        snapshot.put("callNo", used.calls() + 1);
        snapshot.put("personNo", subject.rank());
        snapshot.put("pools", new ArrayList<>(fields.keySet()));
        snapshot.put("warn", match.account().getBigDecimal("warn"));
        Outcome outcome = lock ? new Outcome(true, true, true) : new Outcome(
                !Boolean.FALSE.equals(preview.getBoolean("success")), !Boolean.FALSE.equals(preview.getBoolean("hit")),
                !Boolean.FALSE.equals(preview.getBoolean("apiCharged")));
        Price price = BillingPricing.price(snapshot, used.paid(), used.hits(), outcome);
        boolean pending = price.maximum().signum() > 0;
        BigDecimal reserve = prepaid ? price.maximum() : ZERO;
        snapshot.put("pending", pending);
        snapshot.putAll(price.details());
        List<JSONObject> checks = new ArrayList<>();
        for (var rule : match.rules()) {
            String key = pool(rule);
            var bucket = buckets.get(key);
            boolean exhausted = BillingUsage.check(rule, BillingContracts.scope(rule), bucket,
                    people.get(key), pending, lock, reasons, warnings);
            if (!lock) {
                var check = new JSONObject(new LinkedHashMap<>(rule));
                check.put("totals", bucket.totals());
                check.put("exhausted", exhausted);
                check.put("chosen", rule == winner);
                checks.add(check);
            }
        }
        if (lock && !reasons.isEmpty()) throw new PlatformException(PlatformCode.MONTHLY_QUOTA_EXCEEDED,
                String.join("、", reasons));
        var funds = prepaid ? ledger.funds(target.auth(), planId, lock) : null;
        BigDecimal before = funds == null ? ZERO : funds.available();
        boolean insufficient = reserve.signum() > 0 && before.compareTo(reserve) < 0;
        if (insufficient && !Boolean.FALSE.equals(match.account().getBoolean("stop"))) reasons.add("余额不足");
        BigDecimal warning = snapshot.getBigDecimal("warn");
        boolean below = prepaid && warning != null && before.subtract(reserve).compareTo(warning) <= 0;
        if (lock) {
            if (!reasons.isEmpty()) throw denied(reasons);
            BigDecimal specific = prepaid ? funds.specific(reserve) : ZERO;
            jdbc.update("""
                    UPDATE rule_billing_order SET unit_price=?,reserved=?,dedicated_reserved=?,
                        subject_hash=?,price_json=? WHERE trace_id=?
                    """, price.unit(), reserve, specific, subject.hash(), JSON.toJSONString(snapshot), request.trace);
            for (String pool : fields.keySet()) usage.admit(pool, month, people.get(pool), pending);
            if (prepaid) ledger.reserve(funds, target.project(), request.trace, reserve, request.time);
            // 可用余额以冻结时为准。解冻或充值恢复后，下一次向下越线才能再次触发。
            if (insufficient && before.signum() >= 0 || below && before.compareTo(warning) > 0)
                alert(target.auth(), target.project(), planId, request.trace, "BALANCE",
                        insufficient ? "余额不足" : "可用余额达到预警线", request.time);
            if (!warnings.isEmpty()) alert(target.auth(), target.project(), planId, request.trace,
                    "QUOTA", String.join("、", warnings), request.time);
            return Map.of();
        }
        boolean blocked = !reasons.isEmpty();
        BigDecimal fee = blocked ? ZERO : price.fee();
        BigDecimal after = prepaid ? before.subtract(fee) : before;
        if (insufficient && !blocked) warnings.add("余额不足");
        if (below) warnings.add("可用余额达到预警线");
        var quote = new LinkedHashMap<String, Object>(price.details());
        quote.put("projectId", target.project());
        quote.put("authId", target.auth());
        quote.put("apiId", target.id());
        quote.put("productType", target.type());
        quote.put("date", day.toString());
        quote.put("success", outcome.success());
        quote.put("hit", outcome.hit());
        quote.put("apiCharged", outcome.apiCharged());
        quote.put("checks", checks);
        quote.put("plan", plan);
        quote.put("source", BillingContracts.scope(winner));
        quote.put("policy", winner.getString("name"));
        quote.put("paymentSource", payment == null ? "默认预充值" : payment.getString("name"));
        quote.put("unit", price.unit());
        quote.put("reserve", reserve);
        quote.put("fee", fee);
        quote.put("used", used.totals());
        quote.put("before", before);
        quote.put("dedicated", prepaid ? funds.dedicated().available() : ZERO);
        quote.put("dedicatedCost", prepaid ? funds.specific(fee) : ZERO);
        quote.put("after", after);
        quote.put("warnings", warnings);
        quote.put("blocked", blocked);
        quote.put("prepaid", prepaid);
        quote.put("reason", blocked ? String.join("、", reasons) : price.reason());
        quote.put("status", blocked ? "BLOCKED" : price.status());
        return quote;
    }

    // 唯一键先于任何计数或资金变更。并发同单等待原事务，原单回滚可重新受理，提交后不再占用名额。
    /**
     * 写入受理时冻结的订单计费依据。供 {@code evaluate} 使用。
     *
     * @param request 请求
     * @param target 目标
     * @param winner 匹配到的优先项
     * @param plan 本次采用的处理方案
     * @param prepaid 是否预付费
     * @return 本次操作是否成功
     * @throws PlatformException 根订单与原调用不一致
     */
    private boolean createOrder(Request request, Target target, JSONObject winner, JSONObject plan, boolean prepaid) {
        try {
            jdbc.update("""
                    INSERT INTO rule_billing_order(trace_id,request_no,auth_id,project_id,product_type,product_id,
                        channel,plan_id,plan_version,policy_id,status,settlement,occur_time,reason,price_json)
                    VALUES (?,?,?,?,?,?,?,?,?,?,'PENDING',?,?,?,'{}')
                    """, request.trace, request.reference, target.auth(), target.project(), target.type(), target.id(),
                    target.channel(), plan.getLong("id"), plan.getIntValue("version"), winner.getLong("id"),
                    prepaid ? "prepaid" : "postpaid", request.time, "已受理，等待执行结果");
            return true;
        } catch (DuplicateKeyException race) {
            var matches = jdbc.query("""
                    SELECT auth_id,project_id,product_type,product_id,request_no,channel FROM rule_billing_order
                    WHERE trace_id=? FOR SHARE
                    """, (rs, n) -> Objects.equals(rs.getLong(1), target.auth()) && rs.getLong(2) == target.project()
                    && rs.getString(3).equals(target.type()) && rs.getLong(4) == target.id()
                    && rs.getString(5).equals(request.reference) && rs.getString(6).equals(target.channel()), request.trace);
            if (matches.isEmpty()) throw race;
            if (!matches.get(0)) throw new PlatformException(PlatformCode.IDEMPOTENCY_CONFLICT, "根订单与原调用不一致");
            return false;
        }
    }

    /**
     * 封装客户计费使用的订单。
     *
     * @param auth 调用身份或鉴权配置
     * @param project 当前项目记录
     * @param plan 本次采用的处理方案
     * @param status 状态值
     * @param reserve 预留
     * @param dedicated 专用
     * @param snapshot 本次操作所依据的快照
     */
    private record Order(long auth, long project, long plan, String status, BigDecimal reserve,
                         BigDecimal dedicated, JSONObject snapshot) {}

    /**
     * 根据根订单最终状态完成扣费和用量结算。
     *
     * @param trace 当前追踪信息
     * @param success 本次处理是否成功
     * @param outputs 输出值集合
     */
    @Transactional
    public void settle(String trace, boolean success, Map<String, Object> outputs) {
        finish(trace, success, outputs, false);
    }

    /**
     * 仅适用于队列已确认从未执行的终止单。未知结果或仍可续跑的订单必须保留预占。
     *
     * @param trace 当前追踪信息
     */
    @Transactional
    public void cancelBeforeStart(String trace) {
        finish(trace, false, Map.of(), true);
    }

    /**
     * 登记终态并处理此前预留的资金。供 {@code cancelBeforeStart} 使用。
     *
     * @param trace 当前追踪信息
     * @param success 本次处理是否成功
     * @param outputs 输出值集合
     * @param cancelled 当前任务是否已取消
     */
    private void finish(String trace, boolean success, Map<String, Object> outputs, boolean cancelled) {
        var rows = jdbc.query("""
                SELECT auth_id,project_id,plan_id,status,reserved,dedicated_reserved,price_json
                FROM rule_billing_order WHERE trace_id=? FOR UPDATE
                """, (rs, n) -> new Order(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getString(4),
                rs.getBigDecimal(5), rs.getBigDecimal(6), JSON.parseObject(rs.getString(7))), trace);
        if (rows.isEmpty() || !"PENDING".equals(rows.get(0).status)) return;
        Order order = rows.get(0);
        var snapshot = order.snapshot;
        LocalDate month = LocalDate.parse(snapshot.getString("date")).withDayOfMonth(1);
        List<String> pools = snapshot.getJSONArray("pools").toJavaList(String.class);
        boolean pending = snapshot.getBooleanValue("pending");
        LocalDateTime time = now();
        if (cancelled) {
            // 保留受理时确定的查询与主体序号，已分配给后续订单的价格不回溯改写。
            for (String pool : pools) usage.settle(pool, month, pending, false, false);
            if (snapshot.getBooleanValue("prepaid")) ledger.settle(order.auth, order.plan, order.project, trace,
                    order.reserve, order.dedicated, ZERO, time);
            jdbc.update("""
                    UPDATE rule_billing_order SET status='CANCELLED',amount=0,unit_price=0,settled_time=?,
                        reason='未执行已取消，预占已释放',report_pending=0 WHERE trace_id=? AND status='PENDING'
                    """, time, trace);
            return;
        }
        var outcome = Outcome.of(snapshot.getJSONObject("plan"), success, outputs);
        var product = usage.read(pools.get(0), month, true);
        Price price = BillingPricing.price(snapshot, product.paid(), product.hits(), outcome);
        boolean paid = price.fee().signum() > 0;
        if (paid && !pending) throw BillingPricing.invalid();
        for (String pool : pools) usage.settle(pool, month, pending, outcome.hit(), paid);
        if (snapshot.getBooleanValue("prepaid")) ledger.settle(order.auth, order.plan, order.project, trace,
                order.reserve, order.dedicated, price.fee(), time);
        snapshot.putAll(price.details());
        jdbc.update("""
                UPDATE rule_billing_order SET status=?,amount=?,unit_price=?,success=?,hit=?,api_charged=?,
                    settled_time=?,reason=?,price_json=? WHERE trace_id=? AND status='PENDING'
                """, price.status(), price.fee(), price.unit(), outcome.success(), outcome.hit(), outcome.apiCharged(),
                time, price.reason(), JSON.toJSONString(snapshot), trace);
    }

    /**
     * 记录需要在账单页提示的预警信息。供 {@code evaluate} 使用。
     *
     * @param auth 调用身份或鉴权配置
     * @param project 当前项目记录
     * @param plan 本次采用的处理方案
     * @param trace 当前追踪信息
     * @param kind 业务类别
     * @param message 返回或记录的提示信息
     * @param now 判断时效所使用的当前时间
     */
    private void alert(long auth, long project, long plan, String trace, String kind, String message, LocalDateTime now) {
        jdbc.update("""
                INSERT INTO rule_billing_alert(auth_id,project_id,plan_id,trace_id,kind,content,occur_time)
                VALUES (?,?,?,?,?,?,?)
                """, auth, project, plan, trace, kind, message, now);
    }

    /**
     * 选择当前订单应使用的资金池。供 {@code evaluate} 使用。
     *
     * @param rule 当前规则配置
     * @return 当前订单应使用的资金池
     */
    private static String pool(JSONObject rule) {
        return "P/" + rule.getLongValue("id");
    }

    /**
     * 构造计费策略拒绝调用的诊断。供 {@code evaluate} 使用。
     *
     * @param reasons 原因
     * @return 包含失败原因的 {@code PlatformException} 实例
     */
    private static PlatformException denied(List<String> reasons) {
        return new PlatformException(PlatformCode.PRODUCT_UNAUTHORIZED, String.join("、", reasons));
    }

    /**
     * 读取结算使用的业务时间。
     *
     * @return 结算使用的业务时间
     */
    private LocalDateTime now() {
        return jdbc.queryForObject("SELECT DATE_ADD(UTC_TIMESTAMP(6),INTERVAL 8 HOUR)", LocalDateTime.class);
    }
}
