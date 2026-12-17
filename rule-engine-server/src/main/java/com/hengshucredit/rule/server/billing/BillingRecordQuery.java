package com.hengshucredit.rule.server.billing;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.hengshucredit.rule.server.billing.BillingReportPeriod.TIME;

/** 页面行与筛选合计使用同一可见范围、过滤条件和事务快照。 */
@Service
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ, timeout = 15)
public class BillingRecordQuery {
    private final NamedParameterJdbcTemplate jdbc;
    private final BillingAccess access;

    /**
     * 初始化计费明细查询所需的协作组件。
     *
     * @param jdbc 数据库访问模板
     * @param access 访问
     */
    public BillingRecordQuery(NamedParameterJdbcTemplate jdbc, BillingAccess access) {
        this.jdbc = jdbc;
        this.access = access;
    }

    /**
     * 封装计费明细查询使用的筛选条件。
     *
     * @param authId 鉴权账户主键
     * @param projectId 业务所属项目的主键
     * @param productType 产品类型
     * @param apiId 接口主键
     * @param settlement 结算
     * @param planId 方案主键
     * @param policyId 策略主键
     * @param standard 计费标准
     * @param status 状态值
     * @param beginTime 开始时间
     * @param endTime 时间范围终点
     * @param keyword 用于模糊筛选的关键字
     * @param billNo 账单无
     * @param requestNo 请求流水号
     */
    public record Filter(Long authId, Long projectId, String productType, Long apiId, String settlement,
                         Long planId, Long policyId, String standard, String status, String beginTime, String endTime,
                         String keyword, String billNo, String requestNo) {}

    /**
     * 封装计费明细查询使用的分页结果。
     *
     * @param records 记录集合
     * @param total 总计
     * @param calls 调用
     * @param paid 已计费调用的信息
     * @param amount 金额
     * @param netAmount 本次结算净额
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Page(List<Map<String, Object>> records, long total, Long calls, Long paid,
                       @JsonFormat(shape = JsonFormat.Shape.STRING) BigDecimal amount,
                       @JsonFormat(shape = JsonFormat.Shape.STRING) BigDecimal netAmount) {}

    /** 计费明细查询使用的展示数据枚举。 */
    enum View { ORDERS, ENTRIES, WALLETS, ALERTS }

    private static final String ACCOUNT = "x.auth_id AS authId,a.auth_code AS authCode,a.auth_name AS authName,";
    private static final String ORDER_COLUMNS = """
            x.id,x.trace_id AS traceId,x.request_no AS requestNo,x.occur_time AS occurTime,
            x.project_id AS projectId,IF(x.project_id=0,'GLOBAL',p.project_code) AS projectCode,
            IF(x.project_id=0,'全局',p.project_name) AS projectName,x.product_type AS productType,
            x.product_id AS apiId,x.product_id AS productId,
            COALESCE(r.rule_code COLLATE utf8mb4_unicode_ci,e.experiment_code) AS apiCode,
            COALESCE(r.rule_name COLLATE utf8mb4_unicode_ci,e.experiment_name) AS apiName,
            x.reason,x.status,x.channel,x.settlement,
            x.plan_id AS planId,x.plan_version AS planVersion,x.policy_id AS policyId,
            x.price_json->>'$.plan.code' AS planCode,x.price_json->>'$.plan.name' AS planName,
            x.price_json->>'$.plan.standard' AS standard,x.price_json->>'$.policy.name' AS policyName,
            x.price_json->>'$.policy.code' AS policyCode,x.price_json->>'$.method' AS method,
            x.amount,x.unit_price AS unitPrice,x.reserved,x.success,x.hit,x.api_charged AS apiCharged,
            x.settled_time AS settledTime
            """;
    private static final String ORDER_JOINS = """
             LEFT JOIN rule_project_auth a ON a.id=x.auth_id
             LEFT JOIN rule_project p ON p.id=x.project_id
             LEFT JOIN rule_definition r ON x.product_type='RULE' AND r.id=x.product_id
             LEFT JOIN rule_experiment e ON x.product_type='EXPERIMENT' AND e.id=x.product_id
            """;
    // 同单关联包含此前的拦截。拦截不具备价格、结果或应收，绝不填入当前生效配置。
    private static final String COMMON = """
            SELECT id,trace_id COLLATE utf8mb4_bin AS trace_id,request_no COLLATE utf8mb4_bin AS request_no,
                   auth_id,project_id,product_type COLLATE utf8mb4_bin AS product_type,product_id,occur_time,
                   reason COLLATE utf8mb4_unicode_ci AS reason,
            """;
    private static final String REJECTIONS = COMMON + """
                   'BLOCKED' AS status,NULL AS channel,NULL AS settlement,NULL AS plan_id,NULL AS plan_version,
                   NULL AS policy_id,NULL AS price_json,0 AS amount,NULL AS unit_price,NULL AS reserved,
                   NULL AS success,NULL AS hit,NULL AS api_charged,NULL AS settled_time,0 AS report_pending
            FROM rule_billing_rejection
            """;
    private static final String RELATED = COMMON + """
                   status,channel,settlement,plan_id,plan_version,policy_id,price_json,amount,unit_price,reserved,
                   success,hit,api_charged,settled_time,report_pending
            FROM rule_billing_order WHERE request_no=:requestNo UNION ALL
            """ + REJECTIONS + " WHERE request_no=:requestNo";

    /**
     * 在同一事务快照中查询明细页和筛选合计。调用入口见 {@code BillingRecordController.alerts}。
     *
     * @param view 视图
     * @param filter 筛选条件
     * @param pageNum 查询页码
     * @param pageSize 每页返回的记录数
     * @return 分页结果
     */
    public Page page(View view, Filter filter, int pageNum, int pageSize) {
        if (pageNum < 1 || pageSize < 1 || pageSize > 200) throw new IllegalArgumentException("每页应为 1 至 200 条");
        var where = visible(view, filter);
        String columns;
        String from;
        String totals = "COUNT(*) AS total";
        String order = "x.occur_time DESC,x.id DESC";
        if (view == View.ORDERS) {
            columns = ORDER_COLUMNS;
            String source = "rule_billing_order";
            if ("BLOCKED".equals(filter.status)) source = "(" + REJECTIONS + ")";
            else if (has(filter.requestNo) && !has(filter.status) && !has(filter.billNo)) source = "(" + RELATED + ")";
            from = " FROM " + source + " x " + ORDER_JOINS;
            orderFilters(filter, where);
            totals += ",COALESCE(SUM(x.status NOT IN ('BLOCKED','CANCELLED')),0) AS calls,"
                    + "COALESCE(SUM(x.amount>0),0) AS paid,COALESCE(SUM(x.amount),0) AS amount";
        } else {
            String table = switch (view) {
                case ENTRIES -> "rule_billing_entry";
                case WALLETS -> "rule_billing_wallet";
                case ALERTS -> "rule_billing_alert";
                default -> throw new IllegalStateException();
            };
            from = " FROM " + table + " x JOIN rule_project_auth a ON a.id=x.auth_id"
                    + " LEFT JOIN rule_billing_policy pl ON pl.id=x.plan_id AND pl.kind='PLAN'";
            columns = "x.plan_id AS planId,pl.code AS planCode,pl.name AS planName,";
            if (view == View.WALLETS) {
                columns += "x.balance,x.frozen,x.balance-x.frozen AS available,x.update_time AS updateTime";
                order = "x.update_time DESC,x.auth_id,x.plan_id";
            } else {
                columns += "x.id,x.project_id AS projectId,x.occur_time AS occurTime,x.trace_id AS traceId,";
                if (view == View.ENTRIES) {
                    columns += "x.type,x.ref,x.fund_id AS fundId,x.delta,x.frozen_delta AS frozenDelta,x.balance,x.frozen";
                    totals += ",COALESCE(SUM(x.delta),0) AS netAmount";
                } else columns += "x.kind,x.content";
            }
            if (has(filter.keyword)) {
                String extra = switch (view) {
                    case ENTRIES -> " OR LOCATE(:keyword,x.ref)>0 OR LOCATE(:keyword,x.trace_id)>0";
                    case ALERTS -> " OR LOCATE(:keyword,x.content)>0 OR LOCATE(:keyword,x.trace_id)>0";
                    default -> "";
                };
                where.and("(LOCATE(:keyword,a.auth_code)>0 OR LOCATE(:keyword,a.auth_name)>0 "
                        + "OR LOCATE(:keyword,pl.code)>0 OR LOCATE(:keyword,pl.name)>0" + extra + ")");
            }
        }
        var args = where.args;
        var total = jdbc.queryForMap("SELECT " + totals + from + where.sql, args);
        long count = ((Number) total.get("total")).longValue();
        long offset = (long) (pageNum - 1) * pageSize;
        args.put("offset", offset);
        args.put("size", pageSize);
        List<Map<String, Object>> rows = count <= offset ? List.of() : jdbc.queryForList(
                "SELECT " + ACCOUNT + columns + from + where.sql + " ORDER BY " + order + " LIMIT :size OFFSET :offset", args);
        rows.forEach(row -> row.replaceAll(BillingRecordQuery::external));
        return new Page(rows, count, number(total.get("calls")), number(total.get("paid")),
                decimal(total.get("amount")), decimal(total.get("netAmount")));
    }

    /**
     * 限制查询只能读取已授权项目和账户。供 {@code page} 使用。
     *
     * @param view 视图
     * @param filter 筛选条件
     * @return 条件
     * @throws IllegalArgumentException 结束时间须晚于开始时间
     */
    private Conditions visible(View view, Filter filter) {
        if (filter.projectId != null) access.requireRead(filter.projectId);
        var projects = access.readableProjects();
        boolean wallet = view == View.WALLETS;
        if (view != View.ORDERS && filter.authId != null) access.requireWallet(filter.authId);
        var where = new Conditions();
        if (projects != null) {
            if (projects.isEmpty()) where.and("1=0");
            else {
                where.args.put("projects", projects);
                if (!wallet) where.and("x.project_id IN (:projects)");
                // 跨项目钱包的历史余额同样敏感，受限查看者不能通过分录、预警或净额推断余额。
                if (view != View.ORDERS) where.and("a.project_id>0 AND a.project_id IN (:projects)");
            }
        }
        where.eq(wallet ? "COALESCE(a.project_id,0)" : "x.project_id", "projectId", filter.projectId);
        where.eq("x.auth_id", "authId", filter.authId);
        where.eq("x.plan_id", "planId", filter.planId);
        if (has(filter.keyword)) where.args.put("keyword", filter.keyword.trim());
        String time = wallet ? "x.update_time" : "x.occur_time";
        if (has(filter.beginTime)) where.after(time, "begin", filter.beginTime);
        if (has(filter.endTime)) where.before(time, "end", filter.endTime);
        if (has(filter.beginTime) && has(filter.endTime) && filter.beginTime.compareTo(filter.endTime) >= 0)
            throw new IllegalArgumentException("结束时间须晚于开始时间");
        return where;
    }

    /**
     * 构造订单列表及汇总共用的筛选条件。供 {@code page} 使用。
     *
     * @param f 筛选条件
     * @param where 查询条件
     */
    private void orderFilters(Filter f, Conditions where) {
        where.eq("x.product_type", "productType", f.productType);
        where.eq("x.product_id", "apiId", f.apiId);
        where.eq("x.request_no", "requestNo", f.requestNo);
        where.eq("x.status", "status", f.status);
        where.eq("x.settlement", "settlement", f.settlement);
        where.eq("x.policy_id", "policyId", f.policyId);
        where.eq("x.price_json->>'$.plan.standard'", "standard", f.standard);
        if (has(f.billNo)) {
            var bill = BillingReportPeriod.fromBillNo(f.billNo);
            access.requireRead(bill.projectId());
            where.eq("x.auth_id", "billAuth", bill.authId());
            where.eq("x.project_id", "billProject", bill.projectId());
            where.eq("x.product_id", "billProduct", bill.apiId());
            where.eq("x.product_type", "billType", bill.productType());
            where.eq("x.settlement", "billSettlement", bill.settlement());
            where.after("x.occur_time", "billStart", bill.start());
            where.before("x.occur_time", "billUntil", bill.until());
            where.and("x.status NOT IN ('PENDING','BLOCKED','CANCELLED') AND x.report_pending=0");
        }
        if (has(f.keyword)) where.and("""
                (LOCATE(:keyword,x.request_no)>0 OR LOCATE(:keyword,x.trace_id)>0
                    OR LOCATE(:keyword,a.auth_code)>0 OR LOCATE(:keyword,a.auth_name)>0
                    OR LOCATE(:keyword,p.project_code)>0 OR LOCATE(:keyword,p.project_name)>0
                    OR LOCATE(:keyword,r.rule_code)>0 OR LOCATE(:keyword,r.rule_name)>0
                    OR LOCATE(:keyword,e.experiment_code)>0 OR LOCATE(:keyword,e.experiment_name)>0
                    OR LOCATE(:keyword,x.price_json->>'$.plan.code')>0 OR LOCATE(:keyword,x.price_json->>'$.plan.name')>0
                    OR LOCATE(:keyword,x.reason)>0)
                """);
    }

    /** 计费明细查询使用的条件。 */
    private static final class Conditions {
        final Map<String, Object> args = new HashMap<>();
        final StringBuilder sql = new StringBuilder(" WHERE 1=1");

        /**
         * 向已有查询追加过滤条件。
         *
         * @param condition 条件
         */
        void and(String condition) { sql.append(" AND ").append(condition); }

        /**
         * 增加精确匹配条件。
         *
         * @param column 字段列名
         * @param key 查找或写入时使用的键
         * @param value 待处理的原值
         */
        void eq(String column, String key, Object value) {
            if (value == null || value instanceof String str && !has(str)) return;
            and(column + "=:" + key);
            args.put(key, value);
        }

        /**
         * 设置时间范围下界。
         *
         * @param column 字段列名
         * @param key 查找或写入时使用的键
         * @param value 待处理的原值
         */
        void after(String column, String key, String value) {
            and(column + ">=:" + key);
            args.put(key, time(value));
        }

        /**
         * 设置时间范围上界。
         *
         * @param column 字段列名
         * @param key 查找或写入时使用的键
         * @param value 待处理的原值
         */
        void before(String column, String key, String value) {
            and(column + "<:" + key);
            args.put(key, time(value));
        }
    }

    /**
     * 将筛选时间转换成数据库查询所需的值。供 {@code after} 使用。
     *
     * @param value 待处理的原值
     * @return 将筛选时间转换成数据库查询所需的值
     * @throws IllegalArgumentException 请按 yyyy-MM-dd HH:mm:ss 填写时间
     */
    private static LocalDateTime time(String value) {
        try {
            return LocalDateTime.parse(value, TIME);
        } catch (DateTimeParseException invalid) {
            throw new IllegalArgumentException("请按 yyyy-MM-dd HH:mm:ss 填写时间");
        }
    }

    /**
     * 判断筛选项是否已传入。供 {@code eq} 使用。
     *
     * @param value 待处理的原值
     * @return 筛选项是否已传入
     */
    private static boolean has(String value) { return value != null && !value.isBlank(); }
    /**
     * 读取数值筛选项。供 {@code page} 使用。
     *
     * @param value 转换前的原始值
     * @return 数值筛选项
     */
    private static Long number(Object value) { return value == null ? null : ((Number) value).longValue(); }
    /**
     * 将金额条件转换成精确小数。供 {@code page} 使用。
     *
     * @param value 转换前的原始值
     * @return 小数
     */
    private static BigDecimal decimal(Object value) { return value == null ? null : new BigDecimal(value.toString()); }

    /**
     * 整理可向调用方返回的报表字段。
     *
     * @param key 查找或写入时使用的键
     * @param value 待处理的原值
     * @return 可向调用方返回的报表字段
     */
    private static Object external(String key, Object value) {
        if (value instanceof BigDecimal money) return money.toPlainString();
        if (value instanceof Timestamp time) return TIME.format(time.toLocalDateTime());
        if (value instanceof LocalDateTime time) return TIME.format(time);
        if (value != null && ("id".equals(key) || key.endsWith("Id"))) return value.toString();
        return value;
    }
}
