package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.server.search.ElasticLogClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 控制台查询只读取已提取的规则集计数与耗时素材，避免把完整追踪载入 Java 堆。 */
@Service
public class RuleSetStatisticsQuery {
    @Autowired(required = false)
    private com.hengshucredit.rule.server.security.ConsoleDataPermissionHandler consoleDataScope;

    /**
     * 为统计 SQL 应用与日志查询一致的行级权限。
     *
     * @param sql 待应用控制台数据范围的参数化查询
     * @return 已限制可见范围的 SQL
     */
    private String secured(String sql) { return consoleDataScope == null ? sql : consoleDataScope.filterSql(sql); }

    private final JdbcTemplate jdbc;
    @Autowired(required = false)
    private ElasticLogClient search;
    /**
     * 注入查询日志覆盖度与规则集事件的数据库访问入口。
     *
     * @param jdbc 查询和写入业务库的JDBC模板
     */
    public RuleSetStatisticsQuery(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    /**
     * 先检查待补齐日志数，再按项目和时间聚合规则集及子项的调用量、命中率和耗时分位数。
     *
     * @param projectCode 项目编码模糊筛选
     * @param projectCodes 可选项目编码范围，空集合表示无可见项目
     * @param ruleCode 需要精确匹配的父规则编码
     * @param start 创建时间下界
     * @param end 创建时间上界
     * @return 总体、规则集明细及统计覆盖度
     */
    @Transactional(readOnly = true, propagation = Propagation.REQUIRES_NEW, isolation = Isolation.REPEATABLE_READ)
    public Map<String, Object> query(String projectCode, List<String> projectCodes, String ruleCode,
                                     LocalDateTime start, LocalDateTime end) {
        List<Object> parameters = new ArrayList<>();
        StringBuilder where = new StringBuilder(" WHERE 1=1");
        if (projectCode != null && !projectCode.isBlank()) { where.append(" AND project_code LIKE ?"); parameters.add('%' + projectCode + '%'); }
        if (projectCodes != null) {
            if (projectCodes.isEmpty()) where.append(" AND 1=0");
            else { where.append(" AND project_code IN (").append(String.join(",", java.util.Collections.nCopies(projectCodes.size(), "?"))).append(')'); parameters.addAll(projectCodes); }
        }
        if (start != null) { where.append(" AND create_time>=?"); parameters.add(start); }
        if (end != null) { where.append(" AND create_time<=?"); parameters.add(end); }
        Map<String, Object> coverage = new LinkedHashMap<>();
        coverage.put("queriedAt", LocalDateTime.now());
        for (String field : List.of("totalCount", "pendingCount", "readyCount", "noTraceCount", "invalidCount", "truncatedCount")) coverage.put(field, 0L);
        scopedQuery("SELECT COUNT(*) AS amount FROM rule_execution_log_current" + where + " AND (rule_set_stats_version IS NULL OR rule_set_stats_version<2)", rs -> {
            long pending = rs.getLong("amount"); coverage.put("pendingCount",pending); coverage.put("totalCount",pending);
        }, parameters.toArray());
        if (search != null) {
            var projected = projectedRows(where.toString(),parameters,ruleCode);
            if (projected != null) return render(coverage,projected);
        }
        String eventWhere = " WHERE 1=1";
        List<Object> eventParameters = new ArrayList<>(parameters);
        if (ruleCode != null && !ruleCode.isBlank()) { eventWhere += " AND CAST(e.parent_code AS BINARY)=CAST(? AS BINARY)"; eventParameters.add(ruleCode); }
        // 以存储时生成的排序键选择首次非空名称，避免逐条拼接大字符串。
        String costs = "WITH eligible AS (SELECT id,create_time,rule_set_stats_status FROM rule_execution_statistics_current" + where
                + " AND format_version=2 GROUP BY id,create_time,rule_set_stats_status), costs AS (SELECT e.kind,e.rule_key,e.item_key,e.cost,MAX(e.rule_id) rule_id,COUNT(*) frequency,SUM(e.hit) hits,SUM(e.failed) failures,"
                + "MIN(CASE WHEN e.rule_code IS NOT NULL THEN e.order_key END) first_code,MIN(CASE WHEN e.rule_name IS NOT NULL THEN e.order_key END) first_name "
                + "FROM eligible h JOIN rule_set_statistics_event e ON e.log_id=h.id AND e.create_time=h.create_time"
                + eventWhere + " GROUP BY e.kind,e.rule_key,e.item_key,e.cost),"
                + " all_costs AS (SELECT * FROM costs UNION ALL SELECT 'OVERVIEW',NULL,NULL,cost,NULL,SUM(frequency),SUM(hits),SUM(failures),NULL,NULL FROM costs WHERE kind='RULE' GROUP BY cost),"
                + " ranked AS (SELECT all_costs.*,SUM(frequency) OVER(PARTITION BY kind,rule_key,item_key ORDER BY cost) cumulative,"
                + "SUM(frequency) OVER(PARTITION BY kind,rule_key,item_key) total FROM all_costs) ";
        String query = costs + ", totals AS (SELECT kind,rule_key,item_key,MAX(rule_id) ruleId,MIN(first_code) code_key,"
                + "MIN(first_name) name_key,SUM(frequency) evaluationCount,SUM(hits) hitCount,SUM(failures) failureCount,"
                + "SUM(cost*frequency)/SUM(frequency) avgCostTimeMs,MIN(CASE WHEN cumulative>=CEIL(total*0.95) THEN cost END) p95CostTimeMs,"
                + "MIN(CASE WHEN cumulative>=CEIL(total*0.99) THEN cost END) p99CostTimeMs FROM ranked GROUP BY kind,rule_key,item_key) "
                + "SELECT totals.*,code.rule_code ruleCode,name.rule_name ruleName FROM totals "
                + "LEFT JOIN rule_set_statistics_event code ON code.order_key=totals.code_key LEFT JOIN rule_set_statistics_event name ON name.order_key=totals.name_key "
                + "UNION ALL SELECT 'COVERAGE',NULL,NULL,NULL,NULL,NULL,COUNT(*),0,0,0,0,0,rule_set_stats_status,NULL FROM eligible GROUP BY rule_set_stats_status";
        List<Map<String, Object>> rows = scopedQuery(query, (rs, row) -> {
            Map<String, Object> result = metrics(rs);
            result.put("kind",rs.getString("kind")); result.put("key",rs.getString("rule_key")); result.put("ruleId",rs.getObject("ruleId"));
            result.put("ruleCode",rs.getString("ruleCode")); result.put("ruleName",rs.getString("ruleName")); return result;
        }, eventParameters.toArray());
        return render(coverage,rows);
    }

    /**
     * 按已授权的日志修订分批读取搜索投影，缺少可靠字段时交回数据库聚合。
     *
     * @param where 已生成的筛选条件
     * @param args 对应的绑定值
     * @param ruleCode 规则编码，用于展示和兼容旧调用
     * @return 可直接渲染的统计行，投影不可用时为空引用
     */
    private List<Map<String,Object>> projectedRows(String where,List<Object> args,String ruleCode) {
        var refs = scopedQuery("SELECT l.id,l.create_time,l.es_revision FROM (SELECT id,create_time FROM rule_execution_statistics_current"
                        + where + " AND format_version=2) h JOIN rule_execution_log l ON l.id=h.id AND l.create_time=h.create_time"
                        + " ORDER BY l.create_time,l.id LIMIT 50001",
                (rs,i) -> new ElasticLogClient.Ref(rs.getLong(1),
                        rs.getObject(2,LocalDateTime.class),rs.getLong(3)),args.toArray());
        if (refs.size()>50000) return null;
        var stats = new RuleFrameStatistics();
        for (int offset=0;offset<refs.size();offset+=256) {
            var batch = refs.subList(offset,Math.min(refs.size(),offset+256));
            var sources = search.fields(ElasticLogClient.STEPS,batch,"frames,eligible,stats_status");
            for (var ref : batch) {
                var doc = sources.get(ref);
                if (doc==null || !doc.path("eligible").asBoolean() || !doc.path("frames").isArray()
                        || !doc.path("stats_status").isTextual()) return null;
                stats.add(doc.get("stats_status").textValue(),doc.get("frames"),ruleCode);
            }
        }
        return stats.rows();
    }

    /**
     * 将覆盖度、汇总和细分行归入各自层级，按编码排列规则集及其子项。
     *
     * @param coverage 待补充状态计数的覆盖度
     * @param rows 按类别聚合的指标行
     * @return 面向页面的分层统计结果
     */
    private Map<String,Object> render(Map<String,Object> coverage,List<Map<String,Object>> rows) {
        Map<String, Object> overview = new LinkedHashMap<>(Map.of("evaluationCount",0L,"hitCount",0L,"failureCount",0L,
                "hitRate",0D,"failureRate",0D,"avgCostTimeMs",0D,"p95CostTimeMs",0L,"p99CostTimeMs",0L));
        List<Map<String, Object>> sets = new ArrayList<>();
        Map<String, Map<String, Object>> byKey = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            if ("COVERAGE".equals(row.get("kind"))) {
                long count = (Long)row.get("evaluationCount");
                String field = switch (String.valueOf(row.get("ruleCode"))) { case "READY" -> "readyCount"; case "NO_TRACE" -> "noTraceCount"; case "TRUNCATED" -> "truncatedCount"; default -> "invalidCount"; };
                coverage.put(field,(Long)coverage.get(field)+count); coverage.put("totalCount",(Long)coverage.get("totalCount")+count);
            } else if ("OVERVIEW".equals(row.get("kind"))) {
                row.remove("kind"); row.remove("key"); row.remove("ruleId"); row.remove("ruleCode"); row.remove("ruleName"); overview = row;
            } else if ("RULE".equals(row.get("kind"))) {
                row.remove("kind"); String key = String.valueOf(row.remove("key")); row.put("items",new ArrayList<Map<String,Object>>());
                sets.add(row); byKey.put(key,row);
            }
        }
        for (Map<String, Object> row : rows) {
            if (!"ITEM".equals(row.get("kind"))) continue;
            Map<String,Object> set = byKey.get(String.valueOf(row.get("key")));
            if (set == null) continue;
            row.keySet().retainAll(List.of("ruleCode","ruleName","evaluationCount","hitCount","hitRate"));
            @SuppressWarnings("unchecked") List<Map<String, Object>> itemRows = (List<Map<String, Object>>)set.get("items");
            itemRows.add(row);
        }
        Comparator<Map<String, Object>> byCode = Comparator.comparing(row -> String.valueOf(row.get("ruleCode")));
        sets.sort(byCode);
        for (Map<String, Object> set : sets) {
            @SuppressWarnings("unchecked") List<Map<String, Object>> itemRows = (List<Map<String, Object>>)set.get("items");
            itemRows.sort(byCode);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("overview", overview); result.put("ruleSets", sets); result.put("coverage", coverage);
        return result;
    }

    /**
     * 将当前聚合行中的计数和耗时转换为响应属性。
     *
     * @param rs 定位在当前行的聚合结果集
     * @return 对应层级的指标映射
     * @throws SQLException 读取规则集统计记录失败
     */
    private static Map<String, Object> metrics(ResultSet rs) throws SQLException {
        Map<String, Object> result = new LinkedHashMap<>();
        long count = rs.getLong("evaluationCount"), hit = rs.getLong("hitCount"), failed = rs.getLong("failureCount");
        result.put("evaluationCount", count); result.put("hitCount", hit); result.put("failureCount", failed);
        result.put("hitRate", count == 0 ? 0D : (double)hit/count); result.put("failureRate", count == 0 ? 0D : (double)failed/count);
        result.put("avgCostTimeMs", rs.getDouble("avgCostTimeMs")); result.put("p95CostTimeMs", rs.getLong("p95CostTimeMs")); result.put("p99CostTimeMs", rs.getLong("p99CostTimeMs"));
        return result;
    }

    /**
     * 附加数据范围后按行转换查询结果。
     *
     * @param <T> 结果记录类型
     * @param sql 待应用控制台数据范围的参数化查询
     * @param mapper 逐行读取函数
     * @param parameters 按占位符顺序提供的参数
     * @return 按查询顺序排列的映射结果
     */
    private <T> java.util.List<T> scopedQuery(String sql, org.springframework.jdbc.core.RowMapper<T> mapper, Object... parameters) {
        return jdbc.query(secured(sql), mapper, parameters);
    }

    /**
     * 以回调方式消费附带权限过滤的查询结果，适合直接累计计数。
     *
     * @param sql 待应用控制台数据范围的参数化查询
     * @param handler 处理当前行的回调
     * @param parameters 按占位符顺序提供的参数
     */
    private void scopedQuery(String sql, org.springframework.jdbc.core.RowCallbackHandler handler, Object... parameters) {
        jdbc.query(secured(sql), handler, parameters);
    }
}
