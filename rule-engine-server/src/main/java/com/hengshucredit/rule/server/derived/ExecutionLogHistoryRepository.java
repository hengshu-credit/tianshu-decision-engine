package com.hengshucredit.rule.server.derived;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.LinkedHashSet;

/** 从正式执行日志读取历史进件，只消费对外或客户端成功的根规则记录，避免管理端测试和子规则重复计数。 */
@Repository
@org.springframework.transaction.annotation.Transactional(readOnly = true, isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
public class ExecutionLogHistoryRepository {
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.hengshucredit.rule.server.security.ConsoleDataPermissionHandler consoleDataScope;

    @org.springframework.beans.factory.annotation.Autowired(required = false) private ElasticHistoryReader search;

    /**
     * 查询根日志和外数结果前附加当前账户的数据权限。
     *
     * @param sql 原始历史查询
     * @return 可见范围内的查询语句
     */
    private String secured(String sql) { return consoleDataScope == null ? sql : consoleDataScope.filterSql(sql); }

    private static final int MAX_QUERY_ROWS = 100000;
    private final JdbcTemplate jdbc;

    /**
     * 用共享数据库连接读取逻辑执行记录与调用结果。
     *
     * @param jdbc 查询和写入业务库的JDBC模板
     */
    public ExecutionLogHistoryRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 兼容旧调用签名，仅按历史已记录的字段标识读取，避免用当前名称推测过去的值。
     *
     * @param scope 本次历史统计的根规则与项目范围
     * @param projectId 根请求实际执行的项目主键
     * @param rootRuleId 根规则定义主键
     * @param from 窗口下界，包含该时刻，空表示不设下界
     * @param before 统计窗口上界，不含该时刻
     * @param referencePaths 兼容参数，当前查询无需按名称回溯
     * @return 按时间排列的历史记录
     */
    public List<HistoryQuery.Row> query(String scope, Long projectId, Long rootRuleId,
                                        LocalDateTime from, LocalDateTime before,
                                        Map<String, String> referencePaths) {
        return query(scope, projectId, rootRuleId, from, before, Set.of(), Map.of());
    }

    /**
     * 将当前根规则与项目条件转换为完整历史范围。
     *
     * @param scope 本次历史统计的根规则与项目范围
     * @param projectId 根请求实际执行的项目主键
     * @param rootRuleId 根规则定义主键
     * @param from 窗口下界，包含该时刻，空表示不设下界
     * @param before 统计窗口上界，不含该时刻
     * @param requiredFields 本次统计所需的稳定字段键集合
     * @param definitions 当前快照允许查询的历史字段定义
     * @return 包含指定历史字段的进件列表
     */
    public List<HistoryQuery.Row> query(String scope, Long projectId, Long rootRuleId,
            LocalDateTime from, LocalDateTime before, Set<String> requiredFields,
            Map<String, HistoricalFieldDefinition> definitions) {
        return query(HistoryScope.current(scope, projectId, rootRuleId), from, before, requiredFields, definitions);
    }

    /**
     * 在授权范围内获取成功根记录，补充引擎字段，并按需从同次进件的外数日志恢复缺失值。
     *
     * @param scope 本次历史统计的根规则与项目范围
     * @param from 窗口下界，包含该时刻，空表示不设下界
     * @param before 统计窗口上界，不含该时刻
     * @param requiredFields 本次统计所需的稳定字段键集合
     * @param definitions 当前快照允许查询的历史字段定义
     * @return 完成快照校验和回溯的进件列表
     */
    List<HistoryQuery.Row> query(HistoryScope scope, LocalDateTime from, LocalDateTime before, Set<String> requiredFields,
                                 Map<String, HistoricalFieldDefinition> definitions) {
        if (consoleDataScope != null) consoleDataScope.requireHistoryScope(scope.type(), scope.projectId());
        List<Object> parameters = new ArrayList<>();
        String columns = search == null ? "l.id, l.trace_id, l.started_at, l.history_fields" : ElasticHistoryReader.COLUMNS;
        String sql = windowSql(scope,from,before,columns,parameters) + " ORDER BY l.started_at,l.id LIMIT " + (MAX_QUERY_ROWS+1);
        long[] bytesRead = {0};
        Map<String, HistoryQuery.Row> rowsByTrace = new LinkedHashMap<>();
        Map<String, Set<Long>> expectedApis = new LinkedHashMap<>();
        List<HistoryQuery.Row> rows = new ArrayList<>();
        ElasticHistoryReader.SnapshotConsumer consume = (logId, trace, started, raw) -> {
            JSONObject snapshot = parseSnapshot(raw,bytesRead);
            if (snapshot.getIntValue("version") != 1 || snapshot.getJSONObject("fields") == null) {
                throw new IllegalStateException("历史字段快照版本无效，不能按当前名称推测历史值");
            }
            var row = new HistoryQuery.Row(logId, started,
                    new LinkedHashMap<>(snapshot.getJSONObject("fields")));
            for (String key : requiredFields) {
                var definition = definitions.get(key);
                if (definition == null || !"ENGINE".equals(definition.source())) continue;
                if ("trace_id".equals(definition.path())) row.fields().put(key, trace);
                if ("create_time".equals(definition.path())) row.fields().put(key, started == null ? null : started.toString());
            }
            rowsByTrace.put(trace, row);
            Set<Long> apis = new LinkedHashSet<>();
            if (snapshot.getJSONArray("apiIds") != null) for (Object id : snapshot.getJSONArray("apiIds")) apis.add(((Number) id).longValue());
            expectedApis.put(trace, apis);
            rows.add(row);
        };
        if (search != null) search.read(sql,parameters,consume);
        else jdbc.query(connection -> {
            var statement = connection.prepareStatement(sql);
            statement.setQueryTimeout(10);
            for (int i = 0; i < parameters.size(); i++) statement.setObject(i + 1, parameters.get(i));
            return statement;
        }, (result,index) -> {
            if (rows.size() >= MAX_QUERY_ROWS) throw new IllegalStateException("执行日志历史窗口超过 100000 条，请缩小时间或作用范围；未返回截断统计值");
            Timestamp started = result.getTimestamp("started_at");
            consume.accept(result.getLong("id"),result.getString("trace_id"),started == null ? null : started.toLocalDateTime(),
                    result.getString("history_fields"));
            return null;
        });
        // API bindings (and even source kinds) can change after an application.
        // Read that root's logical logs (including explicit API nodes), then match stored field IDs.
        if (!requiredFields.isEmpty()) {
            rowsByTrace.entrySet().removeIf(entry -> entry.getValue().fields().keySet().containsAll(requiredFields));
            if (!rowsByTrace.isEmpty()) loadApiFields(rowsByTrace, expectedApis, bytesRead, requiredFields);
        }
        return rows;
    }

    /**
     * 用同一授权窗口尝试搜索侧总量或等值计数。
     *
     * @param scope 本次历史统计的根规则与项目范围
     * @param before 统计窗口上界，不含该时刻
     * @param windows 需要同时统计的窗口起点列表
     * @param field 等值匹配字段键，空时统计总量
     * @param value 待匹配的当前值
     * @return 以窗口起点为键的统计，无可用索引时为空映射
     */
    public Map<LocalDateTime,IndexedHistoryCount.Count> searchCounts(HistoryScope scope, LocalDateTime before,
                    List<LocalDateTime> windows,String field,Object value) {
        if (search == null) return Map.of();
        if (consoleDataScope != null) consoleDataScope.requireHistoryScope(scope.type(),scope.projectId());
        var args = new ArrayList<Object>();
        String sql = windowSql(scope,windows.stream().min(LocalDateTime::compareTo).orElseThrow(),before,ElasticHistoryReader.COLUMNS,args);
        return search.count(sql,args,windows,field,value);
    }

    /**
     * 在数据库授权候选中尝试地理范围聚合。
     *
     * @param selection 包含范围与统一截止时间的筛选条件
     * @param windows 需要同时统计的窗口起点列表
     * @return 各窗口的半径内数量，搜索不可用时为空映射
     */
    public Map<LocalDateTime,IndexedHistoryCount.Count> spatialCounts(IndexedHistoryCount.Selection selection,List<LocalDateTime> windows) {
        if (search == null) return Map.of();
        var scope=selection.scope();
        if (consoleDataScope != null) consoleDataScope.requireHistoryScope(scope.type(),scope.projectId());
        var args=new ArrayList<Object>();
        var sql=windowSql(scope,windows.stream().min(LocalDateTime::compareTo).orElseThrow(),selection.before(),ElasticHistoryReader.COLUMNS,args);
        return search.spatial(sql,args,windows,selection.region());
    }

    /**
     * 为明细和快速计数统一生成成功根进件的左闭右开查询，并绑定项目、规则与原始凭据。
     *
     * @param scope 本次历史统计的根规则与项目范围
     * @param from 窗口下界，包含该时刻，空表示不设下界
     * @param before 统计窗口上界，不含该时刻
     * @param columns 根据存储方式选择的投影列
     * @param parameters 按顺序追加窗口与范围参数的列表
     * @return 附加数据范围的参数化 SQL
     */
    private String windowSql(HistoryScope scope, LocalDateTime from, LocalDateTime before, String columns, List<Object> parameters) {
        StringBuilder sql = new StringBuilder(
                "SELECT " + columns + " "
                        + "FROM rule_execution_log_current l "
                        + "WHERE " + (from == null ? "COALESCE(l.started_at,l.create_time) < ?" : "l.started_at >= ? AND l.started_at < ?")
                        + " AND l.success = 1 "
                        + "AND l.source IN ('CLIENT_SERVER','EXPERIMENT_LIVE') AND l.history_fields IS NOT NULL ");
        if (from != null) parameters.add(search == null ? Timestamp.valueOf(from) : from);
        parameters.add(search == null ? Timestamp.valueOf(before) : before);
        scope.appendRuleFilter(sql, parameters, "l.root_rule_id");
        scope.excludeCurrent(sql, parameters, "l.trace_id");
        if (scope.credentialId() != null) {
            sql.append(" AND l.auth_id = ?");
            parameters.add(scope.credentialId());
        }
        if (scope.projectId() != null) {
            sql.append(" AND l.execution_project_id = ?");
            parameters.add(scope.projectId());
        }
        return secured(sql.toString());
    }

    /**
     * 只为坐标索引不完整或越界的记录回读根快照，必要时继续补取同次外数调用字段。
     *
     * @param selection 包含范围与统一截止时间的筛选条件
     * @param from 窗口下界，包含该时刻，空表示不设下界
     * @param useBuckets 是否允许通过小时汇总缩小回查范围
     * @return 需重新计算地理距离的候选行
     */
    List<HistoryQuery.Row> spatialExceptions(IndexedHistoryCount.Selection selection, LocalDateTime from, boolean useBuckets) {
        var region = selection.region();
        StringBuilder sql = new StringBuilder("SELECT r.log_id,r.trace_id,r.started_at,l.history_fields FROM ");
        List<Object> args = new ArrayList<>();
        if (useBuckets) {
            // Materialize only the suspect buckets first. The date range can then use the root time index.
            sql.append("(SELECT b.bucket_hour,b.execution_project_id,b.root_rule_id FROM rule_history_bucket b "
                    + "LEFT JOIN rule_history_bucket x ON x.execution_project_id=b.execution_project_id AND x.bucket_hour=b.bucket_hour AND x.root_rule_id=b.root_rule_id AND x.field_key=? "
                    + "LEFT JOIN rule_history_bucket y ON y.execution_project_id=b.execution_project_id AND y.bucket_hour=b.bucket_hour AND y.root_rule_id=b.root_rule_id AND y.field_key=? "
                    + "WHERE b.field_key='' AND b.bucket_hour>=? AND b.bucket_hour<? "
                    + "AND (COALESCE(x.numeric_count+x.null_count,0)<>b.sample_count OR COALESCE(y.numeric_count+y.null_count,0)<>b.sample_count "
                    + "OR x.min_value < -180 OR x.max_value > 180 OR y.min_value < -90 OR y.max_value > 90) ");
            args.add(region.longitudeKey());
            args.add(region.latitudeKey());
            args.add(Timestamp.valueOf(from.truncatedTo(java.time.temporal.ChronoUnit.HOURS)));
            args.add(Timestamp.valueOf(selection.before()));
            if (selection.scope().projectId() != null) { sql.append(" AND b.execution_project_id=?"); args.add(selection.scope().projectId()); }
            selection.scope().appendRuleFilter(sql, args, "b.root_rule_id");
            sql.append(" GROUP BY b.bucket_hour,b.execution_project_id,b.root_rule_id) suspect STRAIGHT_JOIN rule_history_root r "
                    + "ON r.started_at>=suspect.bucket_hour AND r.started_at<TIMESTAMPADD(HOUR,1,suspect.bucket_hour) "
                    + "AND COALESCE(r.execution_project_id,0)=suspect.execution_project_id AND COALESCE(r.root_rule_id,0)=suspect.root_rule_id ");
        } else sql.append("rule_history_root r ");
        sql.append("LEFT JOIN rule_history_numeric_field x ON x.log_id=r.log_id AND x.log_create_time=r.log_create_time AND x.field_key=? "
                + "LEFT JOIN rule_history_numeric_field y ON y.log_id=r.log_id AND y.log_create_time=r.log_create_time AND y.field_key=? "
                + "JOIN rule_execution_log l ON l.id=r.log_id AND l.create_time=r.log_create_time "
                + "WHERE r.started_at>=? AND r.started_at<? AND (x.log_id IS NULL OR y.log_id IS NULL OR x.value_kind='X' OR y.value_kind='X' "
                + "OR x.numeric_value NOT BETWEEN -180 AND 180 OR y.numeric_value NOT BETWEEN -90 AND 90)");
        args.add(region.longitudeKey());
        args.add(region.latitudeKey());
        args.add(Timestamp.valueOf(from));
        args.add(Timestamp.valueOf(selection.before()));
        if (selection.scope().projectId() != null) { sql.append(" AND r.execution_project_id=?"); args.add(selection.scope().projectId()); }
        selection.scope().appendRuleFilter(sql, args, "r.root_rule_id");
        if (consoleDataScope != null) sql.append(" AND (").append(consoleDataScope.predicate("rule_history_root", "r")).append(')');
        sql.append(" LIMIT ").append(MAX_QUERY_ROWS + 1);
        Map<String, HistoryQuery.Row> byTrace = new LinkedHashMap<>();
        Map<String, Set<Long>> expected = new LinkedHashMap<>();
        long[] bytes = {0L};
        List<HistoryQuery.Row> rows = jdbc.query(connection -> {
            var ps = connection.prepareStatement(sql.toString());
            ps.setQueryTimeout(10);
            for (int i=0; i<args.size(); i++) ps.setObject(i+1,args.get(i));
            return ps;
        }, (rs,i) -> {
            if (i>=MAX_QUERY_ROWS) throw new IllegalStateException("历史坐标待回溯记录超过 100000 条，未返回截断统计值");
            var snapshot = parseSnapshot(rs.getString(4), bytes);
            if (snapshot.getIntValue("version")!=1 || snapshot.getJSONObject("fields")==null)
                throw new IllegalStateException("历史字段快照版本无效");
            String trace = rs.getString(2);
            var row = new HistoryQuery.Row(rs.getLong(1),rs.getTimestamp(3).toLocalDateTime(),new LinkedHashMap<>(snapshot.getJSONObject("fields")));
            if (!row.fields().containsKey(region.longitudeKey()) || !row.fields().containsKey(region.latitudeKey())) {
                byTrace.put(trace,row);
                Set<Long> apis = new LinkedHashSet<>();
                if (snapshot.getJSONArray("apiIds")!=null) for (Object id : snapshot.getJSONArray("apiIds")) apis.add(((Number)id).longValue());
                expected.put(trace,apis);
            }
            return row;
        });
        if (!byTrace.isEmpty()) loadApiFields(byTrace,expected,bytes,Set.of(region.longitudeKey(),region.latitudeKey()));
        return rows;
    }

    /**
     * 解析快照前累计内存预算，缺失或超过 64 MiB 时拒绝返回不完整统计。
     *
     * @param json 原始快照文本
     * @param bytesRead 查询过程中共享的估算字节计数
     * @return 历史字段的 JSON 对象
     */
    private JSONObject parseSnapshot(String json, long[] bytesRead) {
        if (json == null || json.isBlank()) throw new IllegalStateException("历史结果日志缺少字段快照，统计不完整");
        bytesRead[0] += json.length() * 2L;
        if (bytesRead[0] > 64L * 1024 * 1024) {
            throw new IllegalStateException("历史窗口超过 64 MiB，请缩小范围；未返回截断统计值");
        }
        return JSON.parseObject(json);
    }

    /**
     * 标识一个根请求内的接口逻辑结果，区分工作流汇总与底层调用。
     *
     * @param trace 根请求追踪号
     * @param fields 按稳定标识记录的字段值
     * @param workflow 是否为工作流汇总记录
     * @param callId 接口调用标识
     */
    private record ApiResult(String trace, JSONObject fields, boolean workflow, String callId) {}

    /**
     * 核对汇总记录中的工作流步骤能否解释同一接口下的其他调用。
     *
     * @param summary 唯一的工作流汇总
     * @param calls 同次请求内该接口的全部候选调用
     * @return 其余调用是否全部归属该汇总记录
     */
    private boolean ownsSteps(ApiResult summary, List<ApiResult> calls) {
        if (summary.callId() == null) return false;
        var traces = jdbc.queryForList(secured("SELECT trace_steps FROM rule_runtime_call_log WHERE "
                + "action_type='API_INVOKE' AND call_id=? AND root_trace_id=?"), String.class,
                summary.callId(), summary.trace());
        if (traces.size() != 1 || traces.get(0) == null) return false;
        Set<String> childIds = new LinkedHashSet<>();
        for (Object raw : JSON.parseArray(traces.get(0))) {
            if (!(raw instanceof JSONObject step) || !"WORKFLOW_STEP".equals(step.getString("type"))) continue;
            if (step.get("output") instanceof JSONObject output && output.getString("callId") != null)
                childIds.add(output.getString("callId"));
            if (step.get("children") instanceof List<?> children) {
                for (Object child : children) if (child instanceof JSONObject event) childIds.add(event.getString("callId"));
            }
        }
        childIds.remove(null);
        return calls.stream().allMatch(call -> call == summary || childIds.contains(call.callId()));
    }

    /**
     * 按根请求分批补齐所需外数字段，出现多个无法归并的逻辑结果或预期调用缺失时终止统计。
     *
     * @param rows 按追踪号索引且待补值的历史行
     * @param expected 各进件声明的接口主键集合
     * @param bytesRead 查询过程中共享的估算字节计数
     * @param requiredFields 本次统计所需的稳定字段键集合
     */
    private void loadApiFields(Map<String, HistoryQuery.Row> rows, Map<String, Set<Long>> expected,
                                long[] bytesRead, Set<String> requiredFields) {
        List<String> traces = new ArrayList<>(rows.keySet());
        Set<String> seen = new LinkedHashSet<>();
        long deadline = System.nanoTime() + 10_000_000_000L;
        for (int offset = 0; offset < traces.size(); offset += 500) {
            if (System.nanoTime() >= deadline) throw new IllegalStateException("历史外数结果查询超时");
            List<String> batch = traces.subList(offset, Math.min(offset + 500, traces.size()));
            String sql = "SELECT root_trace_id, target_ref_id, history_fields, call_id, JSON_EXTRACT(IF(JSON_VALID(trace_steps),trace_steps,NULL), '$[*].type') AS step_types FROM rule_runtime_call_log "
                    + "WHERE action_type = 'API_INVOKE' AND module_type = 'DATASOURCE' AND root_trace_id IN ("
                    + String.join(",", java.util.Collections.nCopies(batch.size(), "?")) + ") ORDER BY id";
            Map<String, List<ApiResult>> results = new LinkedHashMap<>();
            jdbc.query(connection -> {
                var statement = connection.prepareStatement(secured(sql));
                statement.setQueryTimeout(Math.max(1, (int) ((deadline - System.nanoTime()) / 1_000_000_000L)));
                int index = 1;
                for (String trace : batch) statement.setString(index++, trace);
                return statement;
            }, (result, index) -> {
                String trace = result.getString("root_trace_id");
                Long api = result.getLong("target_ref_id");
                // Older versions labelled workflow transports as API_INVOKE. Only an identified
                // workflow summary can supersede them; genuinely ambiguous logical results still fail.
                boolean workflow = false;
                String types = result.getString("step_types");
                if (types != null) workflow = JSON.parseArray(types).contains("WORKFLOW_STEP");
                String owner = trace + ":" + api;
                results.computeIfAbsent(owner, ignored -> new ArrayList<>()).add(
                        new ApiResult(trace, parseSnapshot(result.getString("history_fields"), bytesRead), workflow,
                                result.getString("call_id")));
                return 0;
            });
            for (var group : results.entrySet()) {
                List<ApiResult> calls = group.getValue();
                ApiResult selected = calls.get(0);
                if (calls.size() > 1) {
                    var summaries = calls.stream().filter(ApiResult::workflow).toList();
                    if (summaries.size() != 1 || !ownsSteps(summaries.get(0), calls)) {
                        throw new IllegalStateException("同一进件同一接口存在多个逻辑结果，无法唯一回溯");
                    }
                    selected = summaries.get(0);
                }
                seen.add(group.getKey());
                var fields = rows.get(selected.trace()).fields();
                for (String key : requiredFields) {
                    if (!fields.containsKey(key) && selected.fields().containsKey(key)) fields.put(key, selected.fields().get(key));
                }
            }
        }
        for (var entry : expected.entrySet()) {
            if (!rows.containsKey(entry.getKey())) continue;
            for (Long api : entry.getValue()) {
                if (!seen.contains(entry.getKey() + ":" + api)) {
                    throw new IllegalStateException("历史外数逻辑结果日志缺失，统计不完整: " + entry.getKey());
                }
            }
        }
    }
}

