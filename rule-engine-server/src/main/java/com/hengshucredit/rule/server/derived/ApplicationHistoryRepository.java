package com.hengshucredit.rule.server.derived;

import com.alibaba.fastjson.JSON;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 按项目、根规则和追踪标识保存进件字段快照，供未接入执行日志历史查询的统计路径使用。 */
@Repository
public class ApplicationHistoryRepository {
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.hengshucredit.rule.server.security.ConsoleDataPermissionHandler consoleDataScope;

    /**
     * 控制台查询执行前应用当前数据范围限制。
     *
     * @param sql 待追加权限条件的查询
     * @return 可用于预编译的查询语句
     */
    private String secured(String sql) { return consoleDataScope == null ? sql : consoleDataScope.filterSql(sql); }

    private static final int MAX_QUERY_ROWS = 100000;
    private final JdbcTemplate jdbc;

    /**
     * 注入保存和读取进件历史的数据库访问入口。
     *
     * @param jdbc 查询和写入业务库的JDBC模板
     */
    public ApplicationHistoryRepository(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    /**
     * 按根请求身份幂等保存稳定字段快照，重复请求保留既有记录。
     *
     * @param projectId 根请求实际执行的项目主键
     * @param rootRuleId 根规则定义主键
     * @param traceId 根请求追踪标识
     * @param occurredAt 进件发生时间
     * @param fields 按稳定标识记录的字段值
     */
    public void record(Long projectId, Long rootRuleId, String traceId, LocalDateTime occurredAt, Map<String, Object> fields) {
        if (traceId == null || rootRuleId == null) throw new IllegalArgumentException("进件快照缺少根规则或请求标识");
        jdbc.update("INSERT INTO rule_application_history (project_id, root_rule_id, trace_id, occurred_at, field_values) "
                        + "VALUES (?, ?, ?, ?, ?) ON DUPLICATE KEY UPDATE trace_id = trace_id",
                projectId, rootRuleId, traceId, Timestamp.valueOf(occurredAt), JSON.toJSONString(fields));
    }

    /**
     * 按当前根规则确定作用范围并读取左闭右开时间窗口。
     *
     * @param scope 本次历史统计的根规则与项目范围
     * @param projectId 根请求实际执行的项目主键
     * @param rootRuleId 根规则定义主键
     * @param from 窗口下界，包含该时刻，空表示不设下界
     * @param before 统计窗口上界，不含该时刻
     * @return 按发生时间与记录主键排序的历史进件
     */
    public List<HistoryQuery.Row> query(String scope, Long projectId, Long rootRuleId,
                                       LocalDateTime from, LocalDateTime before) {
        return query(HistoryScope.current(scope, projectId, rootRuleId), from, before);
    }

    /**
     * 限定项目、规则与机构凭据，排除本次追踪。超过行数或体积上限时报错，避免以截断数据计算。
     *
     * @param scope 本次历史统计的根规则与项目范围
     * @param from 窗口下界，包含该时刻，空表示不设下界
     * @param before 统计窗口上界，不含该时刻
     * @return 完整窗口内符合条件的快照
     */
    List<HistoryQuery.Row> query(HistoryScope scope, LocalDateTime from, LocalDateTime before) {
        if (consoleDataScope != null) consoleDataScope.requireHistoryScope(scope.type(), scope.projectId());
        StringBuilder sql = new StringBuilder("SELECT id, occurred_at, field_values FROM rule_application_history "
                + (from == null ? "WHERE occurred_at < ?" : "WHERE occurred_at >= ? AND occurred_at < ?"));
        List<Object> parameters = new ArrayList<>();
        if (from != null) parameters.add(Timestamp.valueOf(from));
        parameters.add(Timestamp.valueOf(before));
        scope.appendRuleFilter(sql, parameters, "root_rule_id");
        scope.excludeCurrent(sql, parameters, "trace_id");
        if (scope.credentialId() != null) {
            sql.append(" AND EXISTS (SELECT 1 FROM rule_execution_log_current l WHERE l.trace_id=rule_application_history.trace_id AND l.auth_id=?)");
            parameters.add(scope.credentialId());
        }
        if (scope.projectId() != null) {
            sql.append(" AND project_id = ?");
            parameters.add(scope.projectId());
        }
        sql.append(" ORDER BY occurred_at, id LIMIT ").append(MAX_QUERY_ROWS + 1);
        long[] bytesRead = {0};
        List<HistoryQuery.Row> rows = jdbc.query(connection -> {
            var statement = connection.prepareStatement(secured(sql.toString()));
            statement.setQueryTimeout(10);
            for (int i = 0; i < parameters.size(); i++) statement.setObject(i + 1, parameters.get(i));
            return statement;
        }, (result, index) -> {
            String json = result.getString("field_values");
            bytesRead[0] += json.length() * 2L;
            if (bytesRead[0] > 64L * 1024 * 1024) throw new IllegalStateException("历史窗口数据超过 64 MiB，请缩小查询范围；未返回截断统计值");
            return new HistoryQuery.Row(result.getLong("id"), result.getTimestamp("occurred_at").toLocalDateTime(), JSON.parseObject(json));
        });
        if (rows.size() > MAX_QUERY_ROWS) throw new IllegalStateException("历史窗口超过 100000 条进件，请缩小时间或作用范围；未返回截断统计值");
        return rows;
    }
}
