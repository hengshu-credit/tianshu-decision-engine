package com.hengshucredit.rule.server.dashboard;

import com.fasterxml.jackson.databind.JsonNode;
import com.hengshucredit.rule.server.search.ElasticLogClient;
import com.hengshucredit.rule.server.search.LogSearchPages;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static com.hengshucredit.rule.server.dashboard.DashboardMetricField.AMOUNT;
import static com.hengshucredit.rule.server.dashboard.DashboardMetricField.DECISION_RESULT;
import static com.hengshucredit.rule.server.dashboard.DashboardMetricField.DEVICE_ID;
import static com.hengshucredit.rule.server.dashboard.DashboardMetricField.LATITUDE;
import static com.hengshucredit.rule.server.dashboard.DashboardMetricField.LONGITUDE;
import static com.hengshucredit.rule.server.dashboard.DashboardMetricField.PERIOD;
import static com.hengshucredit.rule.server.dashboard.DashboardMetricField.REQUEST_ID;

/** 在传入的筛选范围内读取看板指标所需的业务与执行数据。 */
@Repository
public class DashboardQueryRepository {
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.hengshucredit.rule.server.security.ConsoleDataPermissionHandler consoleDataScope;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private LogSearchPages search;

    /**
     * 校验并应用当前看板的访问范围。供 {@code count} 使用。
     *
     * @param sql 待执行或检查的SQL语句
     * @return 带可见范围限制的查询内容
     */
    private String secured(String sql) { return consoleDataScope == null ? sql : consoleDataScope.filterSql(sql); }


    private final JdbcTemplate jdbcTemplate;

    /**
     * 初始化看板查询所需的协作组件。
     *
     * @param jdbcTemplate 在指定数据源上执行SQL的模板
     */
    public DashboardQueryRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * 查询满足筛选条件的进件数据。调用入口见 {@code DashboardApplicationService.analyze}。
     *
     * @param criteria 查询范围和过滤条件
     * @param mappings 映射关系
     * @return 用于进件统计的记录行
     */
    public List<ApplicationRow> applicationRows(
            DashboardCriteria criteria,
            DashboardMapping.ResolvedMappings mappings) {
        List<Object> parameters = new ArrayList<>();
        String request = jsonValue(mappings.get(REQUEST_ID), parameters);
        String device = jsonValue(mappings.get(DEVICE_ID), parameters);
        String longitude = jsonValue(mappings.get(LONGITUDE), parameters);
        String latitude = jsonValue(mappings.get(LATITUDE), parameters);
        String period = jsonValue(mappings.get(PERIOD), parameters);
        String amount = jsonValue(mappings.get(AMOUNT), parameters);
        String decision = jsonValue(mappings.get(DECISION_RESULT), parameters);
        var decisionMapping = mappings.get(DECISION_RESULT);
        String decisionContext = decisionMapping != null && decisionMapping.valid()
                && decisionMapping.decisionExpressions() != null && decisionMapping.decisionExpressions().dynamic()
                ? (decisionMapping.jsonSource() == DashboardMapping.JsonSource.INPUT ? "input_params" : "output_result") : "NULL";

        StringBuilder sql = new StringBuilder()
                .append("WITH extracted AS (")
                .append(" SELECT id, project_code, trace_id, create_time, ")
                .append(request).append(" AS request_value, ")
                .append(device).append(" AS device_value, ")
                .append(longitude).append(" AS longitude_value, ")
                .append(latitude).append(" AS latitude_value, ")
                .append(period).append(" AS period_value, ")
                .append(amount).append(" AS amount_value, ")
                .append(decision).append(" AS decision_value, ")
                .append(decisionContext).append(" AS decision_context ")
                .append(" FROM rule_execution_log_current execution ")
                .append(" WHERE create_time >= ? AND create_time <= ? ");
        parameters.add(criteria.startTime());
        parameters.add(criteria.endTime());
        if (criteria.projectCode() != null) {
            sql.append(" AND execution.project_code = ? ");
            parameters.add(criteria.projectCode());
        }
        appendExecutionRuleFilter(sql, parameters, criteria,
                "execution.rule_code");
        sql.append("), ranked AS (")
                .append(" SELECT extracted.*, ROW_NUMBER() OVER (")
                .append(" PARTITION BY COALESCE(project_code, ''), CASE ")
                .append(" WHEN NULLIF(TRIM(request_value), '') IS NOT NULL ")
                .append(" THEN CONCAT('REQ:', TRIM(request_value)) ")
                .append(" WHEN NULLIF(TRIM(trace_id), '') IS NOT NULL ")
                .append(" THEN CONCAT('TRACE:', TRIM(trace_id)) ")
                .append(" ELSE CONCAT('ID:', id) END ")
                .append(" ORDER BY create_time DESC, id DESC) AS ranking_index ")
                .append(" FROM extracted)")
                .append(" SELECT id, project_code, trace_id, request_value, ")
                .append(" decision_value, decision_context, device_value, period_value, ")
                .append(" amount_value, longitude_value, latitude_value, ")
                .append(" create_time FROM ranked WHERE ranking_index = 1");

        return scopedQuery(sql.toString(), this::applicationRow,
                parameters.toArray());
    }

    /**
     * 提取规则执行耗时供分位统计。调用入口见 {@code DashboardOperationsService.analyze}。
     *
     * @param criteria 查询范围和过滤条件
     * @return 各次执行耗时的列表
     */
    public List<Long> executionDurations(DashboardCriteria criteria) {
        List<Object> parameters = new ArrayList<>();
        StringBuilder sql = new StringBuilder(
                " FROM rule_execution_log_current execution "
                        + "WHERE execution.create_time >= ? "
                        + "AND execution.create_time <= ? "
                        + "AND execution.execute_time_ms IS NOT NULL "
                        + "AND execution.execute_time_ms >= 0");
        parameters.add(criteria.startTime());
        parameters.add(criteria.endTime());
        appendProjectCode(sql, parameters, criteria,
                "execution.project_code");
        appendExecutionRuleFilter(sql, parameters, criteria,
                "execution.rule_code");
        if (search != null) {
            var durations=search.dimensions(ElasticLogClient.EXECUTION,"cost_ms",
                    secured("SELECT execution.id,execution.create_time,execution.es_revision"+sql),parameters,
                    doc -> doc.path("cost_ms").longValue());
            if (durations.isPresent()) return durations.get();
        }
        return scopedQuery("SELECT execution.execute_time_ms"+sql,
                (rs, rowNumber) -> rs.getLong(1), parameters.toArray());
    }

    /**
     * 读取运行时资源调用记录。调用入口见 {@code DashboardOperationsService.analyze}。
     *
     * @param criteria 查询范围和过滤条件
     * @param moduleType 业务模块类型，分支判断包括{@code DATASOURCE}
     * @return 资源调用列表
     */
    public List<RuntimeCall> runtimeCalls(DashboardCriteria criteria,
                                          String moduleType) {
        List<Object> parameters = new ArrayList<>();
        StringBuilder sql = new StringBuilder(
                " FROM rule_runtime_call_log runtime_call "
                        + "WHERE runtime_call.create_time >= ? "
                        + "AND runtime_call.create_time <= ? "
                        + "AND runtime_call.module_type = ?");
        parameters.add(criteria.startTime());
        parameters.add(criteria.endTime());
        parameters.add(moduleType);
        if ("DATASOURCE".equals(moduleType)) {
            sql.append(" AND runtime_call.action_type = 'API_INVOKE' "
                    + "AND runtime_call.provider_request = 1");
        }
        appendProjectCode(sql, parameters, criteria,
                "runtime_call.project_code");
        appendRuntimeRuleFilter(sql, parameters, criteria);
        if (search != null) {
            var calls=search.dimensions(ElasticLogClient.CALL,
                    "success,request_success,found,provider_request,cost_ms",
                    secured("SELECT runtime_call.id,runtime_call.create_time,runtime_call.es_revision"+sql),parameters,
                    doc -> new RuntimeCall(doc.path("success").asInt()!=0,flag(doc,"request_success"),
                            flag(doc,"found"),flag(doc,"provider_request"),doc.path("cost_ms").isNumber()?doc.get("cost_ms").longValue():null));
            if (calls.isPresent()) return calls.get();
        }
        return scopedQuery("SELECT success, request_success, found, provider_request, cost_time_ms"+sql, (rs, rowNumber) ->
                        new RuntimeCall(rs.getBoolean("success"),
                                nullableBoolean(rs, "request_success"),
                                nullableBoolean(rs, "found"),
                                nullableBoolean(rs, "provider_request"),
                                nullableLong(rs, "cost_time_ms")),
                parameters.toArray());
    }

    /**
     * 统计当前范围内各类资源数量。调用入口见 {@code DashboardOperationsService.analyze}。
     *
     * @param criteria 查询范围和过滤条件
     * @return 资源计数
     */
    public ResourceCounts resourceCounts(DashboardCriteria criteria) {
        List<Object> scopeParameters = scopeParameters(criteria);
        String scope = scopeSql(criteria, "resource");
        long databaseCount = count("SELECT COUNT(*) FROM rule_db_datasource "
                        + "resource WHERE resource.status = 1" + scope,
                scopeParameters);
        long listCount = count("SELECT COUNT(*) FROM rule_list_library "
                        + "resource WHERE resource.status = 1" + scope,
                scopeParameters);
        long apiCount = count("SELECT COUNT(*) "
                        + "FROM rule_external_api_config api "
                        + "JOIN rule_external_datasource resource "
                        + "ON resource.id = api.datasource_id "
                        + "WHERE api.status = 1 AND resource.status = 1" + scope,
                scopeParameters);
        List<CategoryCount> listCategories = scopedQuery(
                "SELECT resource.list_type, COUNT(*) AS item_count "
                        + "FROM rule_list_library resource "
                        + "WHERE resource.status = 1" + scope
                        + " GROUP BY resource.list_type "
                        + "ORDER BY item_count DESC, resource.list_type",
                (rs, rowNumber) -> new CategoryCount(
                        rs.getString("list_type"), rs.getLong("item_count")),
                scopeParameters.toArray());
        return new ResourceCounts(databaseCount, listCount, apiCount,
                listCategories);
    }

    /**
     * 读取指标开关。供 {@code runtimeCalls} 使用。
     *
     * @param doc 当前JSON节点
     * @param field 当前处理的字段
     * @return 本次操作是否成功
     */
    private static Boolean flag(JsonNode doc,String field) {
        return doc.path(field).isNumber() ? doc.get(field).intValue()!=0 : null;
    }

    /**
     * 按币种分别汇总计费金额。调用入口见 {@code DashboardOperationsService.analyze}。
     *
     * @param criteria 查询范围和过滤条件
     * @return 计费金额列表
     */
    public List<BillingAmount> billingByCurrency(DashboardCriteria criteria) {
        List<Object> parameters = new ArrayList<>();
        StringBuilder sql = new StringBuilder(
                "SELECT currency, SUM(amount) AS total_amount "
                        + "FROM rule_billing_record billing_record "
                        + "WHERE billing_record.occur_time >= ? "
                        + "AND billing_record.occur_time <= ?");
        parameters.add(criteria.startTime());
        parameters.add(criteria.endTime());
        appendProjectCode(sql, parameters, criteria,
                "billing_record.project_code");
        appendExecutionRuleFilter(sql, parameters, criteria,
                "billing_record.rule_code");
        sql.append(" GROUP BY currency ORDER BY currency");
        return scopedQuery(sql.toString(), (rs, rowNumber) ->
                        new BillingAmount(rs.getString("currency"),
                                rs.getBigDecimal("total_amount")),
                parameters.toArray());
    }

    /**
     * 统计下游规则引用数量。调用入口见 {@code DashboardOperationsService.analyze}。
     *
     * @param criteria 查询范围和过滤条件
     * @return 下游规则引用数量
     */
    public long downstreamRuleCount(DashboardCriteria criteria) {
        List<Object> parameters = new ArrayList<>();
        StringBuilder sql = new StringBuilder();
        if (criteria.projectId() == null) {
            sql.append("SELECT COUNT(DISTINCT definition.id) ")
                    .append("FROM rule_definition definition ")
                    .append("WHERE definition.status = 1 AND ")
                    .append("(definition.scope = 'PROJECT' OR EXISTS (")
                    .append("SELECT 1 FROM rule_definition_ref ref ")
                    .append("WHERE ref.definition_id = definition.id))");
        } else {
            sql.append("SELECT COUNT(DISTINCT definition.id) ")
                    .append("FROM rule_definition definition ")
                    .append("WHERE definition.status = 1 AND ((")
                    .append("definition.scope = 'PROJECT' ")
                    .append("AND definition.project_id = ?) OR (")
                    .append("definition.scope = 'GLOBAL' AND EXISTS (")
                    .append("SELECT 1 FROM rule_definition_ref ref ")
                    .append("WHERE ref.definition_id = definition.id ")
                    .append("AND ref.project_id = ?)))");
            parameters.add(criteria.projectId());
            parameters.add(criteria.projectId());
        }
        appendDefinitionFilters(sql, parameters, criteria, "definition");
        return count(sql.toString(), parameters);
    }

    /**
     * 计算符合条件的审批数量。调用入口见 {@code DashboardGovernanceService.analyze}。
     *
     * @param criteria 查询范围和过滤条件
     * @return 分类数量列表
     */
    public List<CategoryCount> approvalCounts(DashboardCriteria criteria) {
        List<Object> parameters = new ArrayList<>();
        StringBuilder sql = new StringBuilder(
                "SELECT approval.status, COUNT(*) AS item_count "
                        + "FROM governance_approval_request approval "
                        + "WHERE approval.create_time >= ? "
                        + "AND approval.create_time <= ? "
                        + "AND approval.resource_type IN ('RULE', "
                        + "'RULE_PROJECT_BINDING')");
        parameters.add(criteria.startTime());
        parameters.add(criteria.endTime());
        if (criteria.projectId() != null) {
            sql.append(" AND approval.project_id = ?");
            parameters.add(criteria.projectId());
        }
        appendApprovalRuleFilter(sql, parameters, criteria);
        sql.append(" GROUP BY approval.status");
        return scopedQuery(sql.toString(), (rs, rowNumber) ->
                        new CategoryCount(rs.getString("status"),
                                rs.getLong("item_count")),
                parameters.toArray());
    }

    /**
     * 追加项目编码约束。供 {@code runtimeCalls} 使用。
     *
     * @param sql 接收追加内容的可变文本缓冲区
     * @param parameters 参数
     * @param criteria 查询范围和过滤条件
     * @param column 字段列名
     */
    private void appendProjectCode(StringBuilder sql,
                                   List<Object> parameters,
                                   DashboardCriteria criteria,
                                   String column) {
        if (criteria.projectCode() != null) {
            sql.append(" AND ").append(column).append(" = ?");
            parameters.add(criteria.projectCode());
        }
    }

    /**
     * 限制执行日志所属的规则范围。供 {@code applicationRows} 使用。
     *
     * @param sql 接收追加内容的可变文本缓冲区
     * @param parameters 参数
     * @param criteria 查询范围和过滤条件
     * @param ruleCodeColumn 规则编码列
     */
    private void appendExecutionRuleFilter(StringBuilder sql,
                                           List<Object> parameters,
                                           DashboardCriteria criteria,
                                           String ruleCodeColumn) {
        if (criteria.ruleCode() != null) {
            sql.append(" AND ").append(ruleCodeColumn).append(" LIKE ?");
            parameters.add(like(criteria.ruleCode()));
        }
        if (criteria.ruleName() != null) {
            sql.append(" AND EXISTS (SELECT 1 FROM rule_definition ")
                    .append("dashboard_rule WHERE dashboard_rule.rule_code = ")
                    .append(ruleCodeColumn)
                    .append(" AND dashboard_rule.rule_name LIKE ?)");
            parameters.add(like(criteria.ruleName()));
        }
    }

    /**
     * 限制资源调用关联的根规则。供 {@code runtimeCalls} 使用。
     *
     * @param sql 接收追加内容的可变文本缓冲区
     * @param parameters 参数
     * @param criteria 查询范围和过滤条件
     */
    private void appendRuntimeRuleFilter(StringBuilder sql,
                                         List<Object> parameters,
                                         DashboardCriteria criteria) {
        if (!criteria.hasRuleFilter()) return;
        sql.append(" AND EXISTS (SELECT 1 FROM rule_trace_registry ")
                .append("dashboard_trace ");
        if (criteria.ruleName() != null) {
            sql.append("JOIN rule_definition dashboard_rule ON ")
                    .append("dashboard_rule.id = dashboard_trace.resource_id ");
        }
        sql.append("WHERE dashboard_trace.trace_id = ")
                .append("runtime_call.rule_trace_id ")
                .append("AND dashboard_trace.resource_type = 'RULE'");
        if (criteria.ruleCode() != null) {
            sql.append(" AND dashboard_trace.resource_code LIKE ?");
            parameters.add(like(criteria.ruleCode()));
        }
        if (criteria.ruleName() != null) {
            sql.append(" AND dashboard_rule.rule_name LIKE ?");
            parameters.add(like(criteria.ruleName()));
        }
        sql.append(")");
    }

    /**
     * 追加规则定义筛选条件。供 {@code downstreamRuleCount} 使用。
     *
     * @param sql 接收追加内容的可变文本缓冲区
     * @param parameters 参数
     * @param criteria 查询范围和过滤条件
     * @param alias 别名
     */
    private void appendDefinitionFilters(StringBuilder sql,
                                         List<Object> parameters,
                                         DashboardCriteria criteria,
                                         String alias) {
        if (criteria.ruleCode() != null) {
            sql.append(" AND ").append(alias).append(".rule_code LIKE ?");
            parameters.add(like(criteria.ruleCode()));
        }
        if (criteria.ruleName() != null) {
            sql.append(" AND ").append(alias).append(".rule_name LIKE ?");
            parameters.add(like(criteria.ruleName()));
        }
    }

    /**
     * 限制审批单关联的规则范围。供 {@code approvalCounts} 使用。
     *
     * @param sql 接收追加内容的可变文本缓冲区
     * @param parameters 参数
     * @param criteria 查询范围和过滤条件
     */
    private void appendApprovalRuleFilter(StringBuilder sql,
                                          List<Object> parameters,
                                          DashboardCriteria criteria) {
        if (!criteria.hasRuleFilter()) return;
        sql.append(" AND ((approval.resource_type = 'RULE' AND EXISTS (")
                .append("SELECT 1 FROM rule_definition approval_rule ")
                .append("WHERE approval_rule.id = approval.resource_id");
        appendDefinitionFilters(sql, parameters, criteria, "approval_rule");
        sql.append(")) OR (approval.resource_type = 'RULE_PROJECT_BINDING' ")
                .append("AND EXISTS (SELECT 1 FROM rule_definition_ref ")
                .append("approval_ref JOIN rule_definition approval_rule ")
                .append("ON approval_rule.id = approval_ref.definition_id ")
                .append("WHERE approval_ref.id = approval.resource_id");
        appendDefinitionFilters(sql, parameters, criteria, "approval_rule");
        sql.append(")))");
    }

    /**
     * 生成模糊查询参数。供 {@code appendDefinitionFilters} 使用。
     *
     * @param value 待处理的原值
     * @return 模糊查询参数
     */
    private String like(String value) {
        return "%" + value + "%";
    }

    /**
     * 构造可见范围对应的SQL条件。供 {@code resourceCounts} 使用。
     *
     * @param criteria 查询范围和过滤条件
     * @param alias 别名
     * @return 可见范围对应的SQL条件
     */
    private String scopeSql(DashboardCriteria criteria, String alias) {
        return criteria.projectId() == null ? ""
                : " AND (" + alias + ".scope = 'GLOBAL' OR "
                + alias + ".project_id = ?)";
    }

    /**
     * 按查询顺序提供访问范围的绑定参数。供 {@code resourceCounts} 使用。
     *
     * @param criteria 查询范围和过滤条件
     * @return 作用域参数列表
     */
    private List<Object> scopeParameters(DashboardCriteria criteria) {
        return criteria.projectId() == null
                ? new ArrayList<>()
                : new ArrayList<>(List.of(criteria.projectId()));
    }

    /**
     * 读取符合条件的记录数量。供 {@code resourceCounts} 使用。
     *
     * @param sql 待执行或检查的SQL语句
     * @param parameters 参数
     * @return 符合条件的记录数量
     */
    private long count(String sql, List<Object> parameters) {
        Long value = jdbcTemplate.queryForObject(secured(sql), Long.class,
                parameters.toArray());
        return value == null ? 0L : value;
    }

    /**
     * 保留数据库空值读取布尔列。供 {@code runtimeCalls} 使用。
     *
     * @param resultSet 已定位到当前行的查询结果
     * @param column 字段列名
     * @return 本次操作是否成功
     * @throws SQLException 读取查询结果列失败
     */
    private Boolean nullableBoolean(ResultSet resultSet, String column)
            throws SQLException {
        boolean value = resultSet.getBoolean(column);
        return resultSet.wasNull() ? null : value;
    }

    /**
     * 保留数据库空值读取长整型列。供 {@code runtimeCalls} 使用。
     *
     * @param resultSet 已定位到当前行的查询结果
     * @param column 字段列名
     * @return 数据库长整数值，保留null
     * @throws SQLException 读取查询结果列失败
     */
    private Long nullableLong(ResultSet resultSet, String column)
            throws SQLException {
        long value = resultSet.getLong(column);
        return resultSet.wasNull() ? null : value;
    }

    /**
     * 读取JSON中的指标字段。供 {@code applicationRows} 使用。
     *
     * @param mapping 映射
     * @param parameters 参数
     * @return JSON中的指标字段
     */
    private String jsonValue(DashboardMapping.ResolvedMapping mapping,
                             List<Object> parameters) {
        if (mapping == null || !mapping.valid() || mapping.jsonPath() == null) {
            return "NULL";
        }
        String column = mapping.jsonSource() == DashboardMapping.JsonSource.INPUT
                ? "input_params" : "output_result";
        parameters.add(mapping.jsonPath());
        return "CASE WHEN JSON_VALID(" + column + ") "
                + "THEN JSON_UNQUOTE(JSON_EXTRACT(" + column + ", ?)) END";
    }

    /**
     * 将当前数据库记录转换成进件统计行。
     *
     * @param resultSet 已定位到当前行的查询结果
     * @param rowNumber 行数值
     * @return 进件记录
     * @throws SQLException 读取查询结果列失败
     */
    private ApplicationRow applicationRow(ResultSet resultSet, int rowNumber)
            throws SQLException {
        return new ApplicationRow(resultSet.getLong("id"),
                resultSet.getString("project_code"),
                resultSet.getString("trace_id"),
                resultSet.getString("request_value"),
                resultSet.getString("decision_value"),
                resultSet.getString("device_value"),
                resultSet.getString("period_value"),
                resultSet.getString("amount_value"),
                resultSet.getString("longitude_value"),
                resultSet.getString("latitude_value"),
                resultSet.getTimestamp("create_time").toLocalDateTime(), resultSet.getString("decision_context"));
    }

    /**
     * 封装看板查询使用的进件记录。
     *
     * @param id 目标记录主键
     * @param projectCode 项目编码
     * @param traceId 执行追踪号
     * @param requestId 请求标识
     * @param decision 决策
     * @param device 设备
     * @param period 统计周期
     * @param amount 金额
     * @param longitude 经度
     * @param latitude 纬度
     * @param createTime 创建时间
     * @param decisionContext 决策上下文
     */
    public record ApplicationRow(Long id,
                                 String projectCode,
                                 String traceId,
                                 String requestId,
                                 String decision,
                                 String device,
                                 String period,
                                 String amount,
                                 String longitude,
                                 String latitude,
                                 LocalDateTime createTime, String decisionContext) {
        /**
         * 构造进件记录，供看板查询使用。
         *
         * @param id 目标记录主键
         * @param projectCode 项目编码
         * @param traceId 执行追踪号
         * @param requestId 请求标识
         * @param decision 决策
         * @param device 设备
         * @param period 统计周期
         * @param amount 金额
         * @param longitude 经度
         * @param latitude 纬度
         * @param createTime 创建时间
         */
        public ApplicationRow(Long id, String projectCode, String traceId, String requestId, String decision,
                              String device, String period, String amount, String longitude, String latitude,
                              LocalDateTime createTime) {
            this(id, projectCode, traceId, requestId, decision, device, period, amount, longitude, latitude, createTime, null);
        }
    }

    /**
     * 封装看板查询使用的资源调用。
     *
     * @param success 本次处理是否成功
     * @param requestSuccess 是否请求成功
     * @param found 是否已找到匹配项
     * @param providerRequest 是否提供方请求
     * @param costTimeMs 本次调用耗时，单位为毫秒
     */
    public record RuntimeCall(boolean success,
                              Boolean requestSuccess,
                              Boolean found,
                              Boolean providerRequest,
                              Long costTimeMs) {
    }

    /**
     * 封装看板查询使用的分类数量。
     *
     * @param key 查找或写入时使用的键
     * @param count 条目数
     */
    public record CategoryCount(String key, long count) {
    }

    /**
     * 封装看板查询使用的资源计数。
     *
     * @param databaseCount 数据库数量
     * @param listCount 列表数量
     * @param apiCount 接口数量
     * @param listCategories 列表分类
     */
    public record ResourceCounts(long databaseCount,
                                 long listCount,
                                 long apiCount,
                                 List<CategoryCount> listCategories) {
    }

    /**
     * 封装看板查询使用的计费金额。
     *
     * @param currency 币种
     * @param amount 金额
     */
    public record BillingAmount(String currency, BigDecimal amount) {
    }

    /**
     * 在项目与账户限定范围内执行统计查询。供 {@code runtimeCalls} 使用。
     *
     * @param <T> 调用方约定的返回值类型
     * @param sql 待执行或检查的SQL语句
     * @param mapper 数据访问或对象转换组件
     * @param parameters 参数
     * @return 范围内的查询列表
     */
    private <T> java.util.List<T> scopedQuery(String sql, org.springframework.jdbc.core.RowMapper<T> mapper, Object... parameters) {
        return jdbcTemplate.query(secured(sql), mapper, parameters);
    }
}
