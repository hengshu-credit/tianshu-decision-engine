package com.hengshucredit.rule.server.derived;

import com.hengshucredit.rule.server.functions.GeoFunctions;
import com.alibaba.fastjson.JSON;
import com.hengshucredit.rule.server.search.ElasticLogClient;
import com.hengshucredit.rule.server.search.LogSearchDocuments;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/** MySQL 先选出有权读取的逻辑日志修订，再按相同修订从 Elasticsearch 获取快照或计数，覆盖不完整时交回明细路径处理。 */
@Repository
@ConditionalOnProperty(name = "rule-engine.search.enabled", havingValue = "true")
public class ElasticHistoryReader {
    static final String COLUMNS =
            "l.id,l.create_time,l.es_revision,l.es_due_at,l.trace_id,l.started_at";
    private static final int MAX_ROWS = 100000;
    private final JdbcTemplate jdbc;
    private final ElasticLogClient es;
    private final LogSearchDocuments documents;

    /**
     * 绑定日志查询、搜索客户端及受保护文档的读取组件。
     *
     * @param jdbc 查询和写入业务库的JDBC模板
     * @param es 历史日志搜索客户端
     * @param documents 校验搜索文档和生成匹配令牌的组件
     */
    public ElasticHistoryReader(
            JdbcTemplate jdbc, ElasticLogClient es, LogSearchDocuments documents) {
        this.jdbc = jdbc;
        this.es = es;
        this.documents = documents;
    }

    /** 接收已通过来源核对的单条快照，供不同存储来源共用后续解析。 */
    interface SnapshotConsumer {
        /**
         * 逐项消费原始历史字段，由上层完成格式与字节预算检查。
         *
         * @param id 执行日志主键
         * @param trace 根请求追踪号
         * @param started 执行开始时间
         * @param raw 当前修订的快照文本
         */
        void accept(long id, String trace, LocalDateTime started, String raw);
    }

    /**
     * 保存数据库选中的日志修订，只有同步完成的版本可直接参与搜索聚合。
     *
     * @param ref 含日志主键和创建时刻及修订号的引用
     * @param trace 根请求追踪号
     * @param started 执行开始时间
     * @param visible 是否已完成索引同步
     */
    private record Candidate(
            ElasticLogClient.Ref ref, String trace, LocalDateTime started, boolean visible) {}

    /**
     * 在十秒查询预算内从数据库取得授权候选。
     *
     * @param sql 已限定可见范围的参数化查询
     * @param args 按占位符顺序绑定的参数
     * @return 按查询顺序排列的逻辑日志修订
     */
    private List<Candidate> candidates(String sql, List<Object> args) {
        return jdbc.query(
                connection -> {
                    var ps = connection.prepareStatement(sql);
                    ps.setQueryTimeout(10);
                    for (int i = 0; i < args.size(); i++) ps.setObject(i + 1, args.get(i));
                    return ps;
                },
                (rs, i) -> {
                    LocalDateTime started = rs.getObject("started_at", LocalDateTime.class);
                    return new Candidate(
                            new ElasticLogClient.Ref(
                                    rs.getLong("id"),
                                    rs.getObject("create_time", LocalDateTime.class),
                                    rs.getLong("es_revision")),
                            rs.getString("trace_id"),
                            started,
                            rs.getObject("es_due_at") == null);
                });
    }

    /**
     * 按每批最多 128 条核对索引快照，未命中项从数据库补读。总量或时间超限时拒绝截断返回。
     *
     * @param sql 已限定可见范围的参数化查询
     * @param args 按占位符顺序绑定的参数
     * @param consume 按候选原顺序接收快照的处理器
     */
    void read(String sql, List<Object> args, SnapshotConsumer consume) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        var rows = candidates(sql, args);
        if (rows.size() > MAX_ROWS)
            throw new IllegalStateException("执行日志历史窗口超过 100000 条，请缩小时间或作用范围；未返回截断统计值");
        for (int i = 0; i < rows.size(); i += 128) {
            if (System.nanoTime() > deadline) throw new IllegalStateException("历史字段读取超时，未返回截断统计值");
            var batch = rows.subList(i, Math.min(i + 128, rows.size()));
            var refs = batch.stream().filter(Candidate::visible).map(Candidate::ref).toList();
            var bodies = es.bodies(ElasticLogClient.HISTORY, refs);
            var snapshots = new HashMap<ElasticLogClient.Ref, String>();
            var missing = new ArrayList<ElasticLogClient.Ref>();
            for (var row : batch) {
                String raw =
                        documents.open(
                                ElasticLogClient.HISTORY,
                                row.ref(),
                                bodies.get(row.ref()),
                                String.class);
                if (raw == null) missing.add(row.ref());
                else snapshots.put(row.ref(), raw);
            }
            snapshots.putAll(sqlSnapshots(missing));
            for (var row : batch)
                consume.accept(
                        row.ref().id(), row.trace(), row.started(), snapshots.get(row.ref()));
        }
    }

    /**
     * 按主键与创建时间批量回读，结果附上实际修订号以避免误配旧文档。
     *
     * @param refs 需从数据库补读的日志引用
     * @return 按完整修订身份索引的快照原文
     */
    private Map<ElasticLogClient.Ref, String> sqlSnapshots(List<ElasticLogClient.Ref> refs) {
        Map<ElasticLogClient.Ref, String> values = new HashMap<>();
        if (refs.isEmpty()) return values;
        String tuples = String.join(",", Collections.nCopies(refs.size(), "(?,?)"));
        List<Object> args = new ArrayList<>();
        for (var ref : refs) {
            args.add(ref.id());
            args.add(ref.time());
        }
        jdbc.query(
                "SELECT id,create_time,es_revision,history_fields FROM rule_execution_log WHERE"
                    + " (id,create_time) IN ("
                        + tuples
                        + ")",
                rs -> {
                    values.put(
                            new ElasticLogClient.Ref(
                                    rs.getLong(1),
                                    rs.getObject(2, LocalDateTime.class),
                                    rs.getLong(3)),
                            rs.getString(4));
                },
                args.toArray());
        return values;
    }

    /**
     * 分批合并已同步的搜索聚合与未同步明细，无法安全匹配时让调用方改走其他查询。
     *
     * @param sql 已限定可见范围的参数化查询
     * @param args 按占位符顺序绑定的参数
     * @param windows 对应各聚合结果的窗口起点列表
     * @param field 可选的历史字段稳定键
     * @param input 等值匹配的当前输入
     * @return 各窗口的候选与命中数，无法精确统计时为空映射
     */
    Map<LocalDateTime, IndexedHistoryCount.Count> count(
            String sql,
            List<Object> args,
            List<LocalDateTime> windows,
            String field,
            Object input) {
        Set<String> tokens = field == null ? Set.of() : documents.matchTokens(field, input);
        if (tokens == null) return Map.of();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        var rows = candidates(sql + " LIMIT " + (MAX_ROWS + 1), args);
        if (rows.size() > MAX_ROWS) return Map.of();
        long[] total = new long[windows.size()], matched = new long[windows.size()];
        long bytes = 0;
        for (int offset = 0; offset < rows.size(); offset += 512) {
            if (System.nanoTime() > deadline) return Map.of();
            var batch = rows.subList(offset, Math.min(offset + 512, rows.size()));
            var settled = batch.stream().filter(Candidate::visible).toList();
            List<Candidate> delta = batch;
            if (!settled.isEmpty() && settled.stream().allMatch(row -> es.canAggregateHistory(row.ref().time()))
                    && aggregate(settled, windows, field, tokens, matched))
                delta = batch.stream().filter(row -> !row.visible()).toList();
            var values =
                    field == null
                            ? Map.<ElasticLogClient.Ref, String>of()
                            : sqlSnapshots(delta.stream().map(Candidate::ref).toList());
            for (var row : delta) {
                if (field != null) {
                    String raw = values.get(row.ref());
                    bytes = checkBudget(bytes, raw);
                    var snapshot = JSON.parseObject(raw);
                    if (snapshot == null || snapshot.getIntValue("version") != 1) return Map.of();
                    var fields = snapshot.getJSONObject("fields");
                    if (fields == null || !fields.containsKey(field))
                        return Map.of(); // may need a legacy API result
                    var stored = documents.matchTokens(field, fields.get(field));
                    if (stored == null) return Map.of();
                    if (Collections.disjoint(stored, tokens)) continue;
                }
                addWindows(row, windows, matched);
            }
            for (var row : batch) addWindows(row, windows, total);
        }
        return counts(windows, total, matched);
    }

    /**
     * 将并行维护的总量和命中量按各自起点配对。
     *
     * @param windows 对应各聚合结果的窗口起点列表
     * @param total 各窗口候选数
     * @param matched 各窗口实际命中数
     * @return 按起始时间索引的统计结果
     */
    private static Map<LocalDateTime, IndexedHistoryCount.Count> counts(
            List<LocalDateTime> windows, long[] total, long[] matched) {
        Map<LocalDateTime, IndexedHistoryCount.Count> result = new LinkedHashMap<>();
        for (int i = 0; i < windows.size(); i++)
            result.put(windows.get(i), new IndexedHistoryCount.Count(total[i], matched[i]));
        return result;
    }

    /**
     * 核对坐标字段索引覆盖度，用纬度缩小候选后按球面距离复核，同时计算未同步记录。
     *
     * @param sql 已限定可见范围的参数化查询
     * @param args 按占位符顺序绑定的参数
     * @param windows 对应各聚合结果的窗口起点列表
     * @param region 可选的地理范围参数
     * @return 各窗口半径内的精确计数，无法确认完整性时为空映射
     */
    Map<LocalDateTime, IndexedHistoryCount.Count> spatial(
            String sql,
            List<Object> args,
            List<LocalDateTime> windows,
            IndexedHistoryCount.Region region) {
        if (region.longitudeKey().equals(region.latitudeKey())) return Map.of();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        var rows = candidates(sql + " LIMIT " + (MAX_ROWS + 1), args);
        if (rows.size() > MAX_ROWS) return Map.of();
        long[] total = new long[windows.size()], matched = new long[windows.size()];
        long bytes = 0;
        var geo = new GeoFunctions();
        double degrees =
                Math.toDegrees(
                                (region.radius() + 0.000001)
                                        / GeoFunctions
                                                .EARTH_RADIUS_METERS)
                        + 1e-8;
        for (int i = 0; i < rows.size(); i += 256) {
            if (System.nanoTime() > deadline) return Map.of();
            var batch = rows.subList(i, Math.min(i + 256, rows.size()));
            Map<String, Candidate> visible = new HashMap<>();
            var pending = new ArrayList<Candidate>();
            for (var row : batch) {
                addWindows(row, windows, total);
                if (row.visible() && es.canAggregateHistory(row.ref().time())) visible.put(row.ref().stamp(), row);
                else pending.add(row);
            }
            if (!visible.isEmpty()) {
                var query =
                        Map.<String, Object>of(
                                "size",
                                visible.size(),
                                "track_total_hits",
                                true,
                                "_source",
                                List.of("stamp", "numeric_fields"),
                                "query",
                                Map.of(
                                        "bool",
                                        Map.of(
                                                "filter",
                                                List.of(
                                                        Map.of(
                                                                "terms",
                                                                Map.of("stamp", visible.keySet())),
                                                        Map.of("term", Map.of("eligible", true))))),
                                "aggs",
                                Map.of(
                                        "coverage",
                                        Map.of(
                                                "filter",
                                                Map.of(
                                                        "bool",
                                                        Map.of(
                                                                "filter",
                                                                List.of(
                                                                        numericRange(
                                                                                region
                                                                                        .latitudeKey(),
                                                                                -90,
                                                                                90),
                                                                        numericRange(
                                                                                region
                                                                                        .longitudeKey(),
                                                                                -180,
                                                                                180)))))),
                                "post_filter",
                                numericRange(
                                        region.latitudeKey(),
                                        Math.max(-90, region.latitude() - degrees),
                                        Math.min(90, region.latitude() + degrees)));
                var response = es.historySearch(query);
                if (response == null
                        || response.path("aggregations")
                                        .path("coverage")
                                        .path("doc_count")
                                        .asInt(-1)
                                != visible.size()) return Map.of();
                var hits = response.path("hits");
                if (!"eq".equals(hits.path("total").path("relation").asText())
                        || !hits.path("hits").isArray()
                        || hits.path("hits").size() != hits.path("total").path("value").asInt(-1))
                    return Map.of();
                for (var hit : hits.path("hits")) {
                    var source = hit.path("_source");
                    var row = visible.remove(source.path("stamp").asText());
                    if (row == null) return Map.of();
                    Double lon = null, lat = null;
                    for (var number : source.path("numeric_fields")) {
                        String key = number.path("field").asText();
                        if (region.longitudeKey().equals(key))
                            lon = number.path("value").doubleValue();
                        if (region.latitudeKey().equals(key))
                            lat = number.path("value").doubleValue();
                    }
                    if (lon == null || lat == null) return Map.of();
                    if (geo.distanceMeters(region.longitude(), region.latitude(), lon, lat)
                            <= region.radius() + 0.000001) addWindows(row, windows, matched);
                }
            }
            var raw = sqlSnapshots(pending.stream().map(Candidate::ref).toList());
            for (var row : pending) {
                String entry = raw.get(row.ref());
                bytes = checkBudget(bytes, entry);
                var snapshot = JSON.parseObject(entry);
                if (snapshot == null
                        || snapshot.getIntValue("version") != 1
                        || snapshot.getJSONObject("fields") == null) return Map.of();
                var fields = snapshot.getJSONObject("fields");
                if (!(fields.get(region.latitudeKey()) instanceof Number lat)
                        || !(fields.get(region.longitudeKey()) instanceof Number lon))
                    return Map.of();
                if (geo.distanceMeters(
                                region.longitude(),
                                region.latitude(),
                                lon.doubleValue(),
                                lat.doubleValue())
                        <= region.radius() + 0.000001) addWindows(row, windows, matched);
            }
        }
        return counts(windows, total, matched);
    }

    /**
     * 构造要求字段标识和数值范围落在同一嵌套对象上的搜索条件。
     *
     * @param field 数值字段键
     * @param from 最小允许值
     * @param until 最大允许值
     * @return 包含两侧边界的数值区间查询
     */
    private static Map<String, Object> numericRange(String field, double from, double until) {
        return Map.of(
                "nested",
                Map.of(
                        "path",
                        "numeric_fields",
                        "query",
                        Map.of(
                                "bool",
                                Map.of(
                                        "filter",
                                        List.of(
                                                Map.of(
                                                        "term",
                                                        Map.of("numeric_fields.field", field)),
                                                Map.of(
                                                        "range",
                                                        Map.of(
                                                                "numeric_fields.value",
                                                                Map.of(
                                                                        "gte", from, "lte",
                                                                        until))))))));
    }

    /**
     * 累计从数据库回读的快照估算字节数，超过 64 MiB 时停止查询。
     *
     * @param bytes 累计已读字节数
     * @param snapshot 当前快照文本
     * @return 加入本条快照后的用量
     */
    private static long checkBudget(long bytes, String snapshot) {
        bytes += snapshot == null ? 0 : snapshot.length() * 2L;
        if (bytes > 64L * 1024 * 1024)
            throw new IllegalStateException("历史窗口超过 64 MiB，请缩小范围；未返回截断统计值");
        return bytes;
    }

    /**
     * 将候选记录计入所有起点不晚于记录时间的窗口。
     *
     * @param row 已确定属于统计范围的候选
     * @param windows 对应各聚合结果的窗口起点列表
     * @param counts 按窗口顺序累计命中数的数组
     */
    private static void addWindows(Candidate row, List<LocalDateTime> windows, long[] counts) {
        for (int i = 0; i < windows.size(); i++)
            if (!row.started().isBefore(windows.get(i))) counts[i]++;
    }

    /**
     * 按精确修订标识聚合，确认命中总量和全部窗口桶完整后才写入计数。
     *
     * @param rows 已完成同步的候选修订
     * @param windows 对应各聚合结果的窗口起点列表
     * @param field 可选的历史字段稳定键
     * @param tokens 等值匹配使用的字段令牌
     * @param counts 按窗口顺序累计命中数的数组
     * @return 该批是否已由搜索结果完整覆盖
     */
    private boolean aggregate(
            List<Candidate> rows,
            List<LocalDateTime> windows,
            String field,
            Set<String> tokens,
            long[] counts) {
        var filters = new ArrayList<Object>();
        filters.add(
                Map.of(
                        "terms",
                        Map.of("stamp", rows.stream().map(row -> row.ref().stamp()).toList())));
        filters.add(Map.of("term", Map.of("eligible", true)));
        filters.add(Map.of("exists", Map.of("field", "started_micros")));
        if (field != null) {
            filters.add(Map.of("term", Map.of("complete_keys", field)));
            filters.add(Map.of("term", Map.of("match_key_id", documents.matchKeyId())));
        }
        var periods = new LinkedHashMap<String, Object>();
        for (int i = 0; i < windows.size(); i++)
            periods.put(
                    "w" + i,
                    Map.of(
                            "range",
                            Map.of(
                                    "started_micros",
                                    Map.of(
                                            "gte",
                                            ElasticLogClient.microsAtOrAfter(windows.get(i))))));
        Object match =
                field == null
                        ? Map.of("match_all", Map.of())
                        : Map.of("terms", Map.of("match_keys", tokens));
        var query =
                Map.<String, Object>of(
                        "size",
                        0,
                        "track_total_hits",
                        true,
                        "query",
                        Map.of("bool", Map.of("filter", filters)),
                        "aggs",
                        Map.of(
                                "matched",
                                Map.of(
                                        "filter",
                                        match,
                                        "aggs",
                                        Map.of(
                                                "windows",
                                                Map.of("filters", Map.of("filters", periods))))));
        var response = es.historySearch(query);
        if (response == null) return false;
        var total = response.path("hits").path("total");
        if (!"eq".equals(total.path("relation").asText())
                || total.path("value").asLong(-1) != rows.size()) return false;
        var buckets = response.path("aggregations").path("matched").path("windows").path("buckets");
        for (int i = 0; i < windows.size(); i++)
            if (!buckets.path("w" + i).path("doc_count").isIntegralNumber()) return false;
        for (int i = 0; i < windows.size(); i++)
            counts[i] += buckets.path("w" + i).path("doc_count").longValue();
        return true;
    }
}
