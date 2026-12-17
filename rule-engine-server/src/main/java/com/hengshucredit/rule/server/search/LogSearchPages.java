package com.hengshucredit.rule.server.search;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.hengshucredit.rule.model.entity.RuleExecutionLog;
import com.hengshucredit.rule.model.entity.RuleRuntimeCallLog;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.BeanPropertyRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;

/**
 * 在调用方已按权限和数据库快照确定记录身份后分批读取正文，索引未命中或修订不一致时按原始身份补查。
 */
@Service
@ConditionalOnProperty(name = "rule-engine.search.enabled", havingValue = "true")
@Transactional(
        readOnly = true,
        isolation = Isolation.REPEATABLE_READ)
public class LogSearchPages {
    private final ElasticLogClient es;
    private final LogSearchDocuments documents;
    private final JdbcTemplate jdbc;

    /**
     * 为权限过滤后的日志分页装配索引读取和 MySQL 补查能力。
     *
     * @param es 日志检索客户端
     * @param documents 日志索引文档与正文转换器
     * @param jdbc 查询日志原始记录的数据库入口
     */
    public LogSearchPages(ElasticLogClient es, LogSearchDocuments documents, JdbcTemplate jdbc) {
        this.es = es;
        this.documents = documents;
        this.jdbc = jdbc;
    }

    /**
     * 按已授权的执行日志身份分页读取，缺失项回原库补齐。
     *
     * @param refs 查询权限过滤后记录身份页的回调
     * @return 保留授权顺序和总数的执行日志分页
     */
    public IPage<RuleExecutionLog> executions(
            Supplier<IPage<ElasticLogClient.Ref>> refs) {
        return page(
                refs.get(),
                ElasticLogClient.EXECUTION,
                "rule_execution_log",
                RuleExecutionLog.class);
    }

    /**
     * 从已授权的模块调用日志页读取正文，校验各记录修订。
     *
     * @param refs 查询已授权调用记录身份页的回调
     * @return 与原记录页顺序一致的调用日志
     */
    public IPage<RuleRuntimeCallLog> calls(
            Supplier<IPage<ElasticLogClient.Ref>> refs) {
        return page(
                refs.get(),
                ElasticLogClient.CALL,
                "rule_runtime_call_log",
                RuleRuntimeCallLog.class);
    }

    /**
     * 看板只在授权记录不超过五万条且索引完整覆盖全部修订时使用检索维度。
     *
     * @param <T> 维度转换结果类型
     * @param kind 日志类别
     * @param fields 需读取的检索字段
     * @param scopedIdentitySql 已应用权限范围的记录身份查询
     * @param args SQL 绑定值
     * @param convert 从文档提取业务维度的回调
     * @return 完整维度列表，超限或缺项时返回空 Optional 以便回退
     */
    public <T> Optional<List<T>> dimensions(
            String kind,
            String fields,
            String scopedIdentitySql,
            List<Object> args,
            Function<JsonNode, T> convert) {
        var refs =
                jdbc.query(
                        scopedIdentitySql + " LIMIT 50001",
                        (rs, i) ->
                                new ElasticLogClient.Ref(
                                        rs.getLong(1),
                                        rs.getObject(2, LocalDateTime.class),
                                        rs.getLong(3)),
                        args.toArray());
        if (refs.size() > 50000) return Optional.empty();
        List<T> results = new ArrayList<>(refs.size());
        for (int offset = 0; offset < refs.size(); offset += 512) {
            var batch = refs.subList(offset, Math.min(offset + 512, refs.size()));
            var docs = es.fields(kind, batch, fields);
            if (docs.size() != batch.size()) return Optional.empty();
            for (var ref : batch) results.add(convert.apply(docs.get(ref)));
        }
        return Optional.of(results);
    }

    /**
     * 分批读取检索正文，缺失或损坏的项按主键及时间回库补查，最后严格按授权修订重排。
     *
     * @param <T> 日志实体类型
     * @param refs 已授权的记录身份页
     * @param kind 日志类别
     * @param table 原始日志表名
     * @param type 实体映射目标类型
     * @return 完整日志页，记录缺失时拒绝返回不完整快照
     */
    private <T> IPage<T> page(
            IPage<ElasticLogClient.Ref> refs, String kind, String table, Class<T> type) {
        var page = new Page<T>(refs.getCurrent(), refs.getSize(), refs.getTotal());
        var values = new ArrayList<T>();
        var mapper = BeanPropertyRowMapper.newInstance(type);
        for (int offset = 0; offset < refs.getRecords().size(); offset += 32) {
            var batch =
                    refs.getRecords()
                            .subList(offset, Math.min(offset + 32, refs.getRecords().size()));
            var bodies = es.bodies(kind, batch);
            var found = new HashMap<ElasticLogClient.Ref, T>();
            var missing = new ArrayList<ElasticLogClient.Ref>();
            for (var ref : batch) {
                T value = documents.open(kind, ref, bodies.get(ref), type);
                if (value == null) missing.add(ref);
                else found.put(ref, value);
            }
            if (!missing.isEmpty()) {
                String tuples = String.join(",", Collections.nCopies(missing.size(), "(?,?)"));
                List<Object> args = new ArrayList<>();
                for (var ref : missing) {
                    args.add(ref.id());
                    args.add(ref.time());
                }
                String extra =
                        ElasticLogClient.EXECUTION.equals(kind)
                                ? ","
                                        + com.hengshucredit.rule.server.mapper
                                                .RuleExecutionLogMapper.RESTORED_TRACE
                                        + " AS stored_trace"
                                : "";
                jdbc.query(
                        "SELECT *"
                                + extra
                                + " FROM "
                                + table
                                + " WHERE (id,create_time) IN ("
                                + tuples
                                + ")",
                        rs -> {
                            var ref =
                                    new ElasticLogClient.Ref(
                                            rs.getLong("id"),
                                            rs.getObject("create_time", LocalDateTime.class),
                                            rs.getLong("es_revision"));
                            T record = mapper.mapRow(rs, 0);
                            if (record instanceof RuleExecutionLog log)
                                log.setTraceInfo(rs.getString("stored_trace"));
                            found.put(ref, record);
                        },
                        args.toArray());
            }
            for (var ref : batch) {
                T value = found.get(ref);
                if (value == null) throw new IllegalStateException("日志读取快照不完整");
                values.add(value);
            }
        }
        return page.setRecords(values);
    }
}
