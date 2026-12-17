package com.hengshucredit.rule.server.search;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hengshucredit.rule.model.entity.RuleExecutionLog;
import com.hengshucredit.rule.model.entity.RuleRuntimeCallLog;
import com.hengshucredit.rule.server.auth.CredentialCipher;
import com.hengshucredit.rule.server.auth.ProjectAuthProperties;
import com.hengshucredit.rule.server.derived.HistoryFieldIndex;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.GZIPInputStream;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * 将原始执行和调用记录转换为检索文档，仅将稳定标识和明确选定的查询维度写入倒排索引。
 */
@Component
@ConditionalOnProperty(name = "rule-engine.search.enabled", havingValue = "true")
public class LogSearchDocuments {
    private final CredentialCipher cipher;
    private final ProjectAuthProperties keys;
    private final ObjectMapper json;

    /**
     * 配置旧日志解密和当前历史字段匹配所需的密钥、序列化工具。
     *
     * @param cipher 历史正文解密服务
     * @param keys 当前及历史主密钥配置
     * @param json 序列化请求和解析响应的对象映射器
     */
    public LogSearchDocuments(
            CredentialCipher cipher, ProjectAuthProperties keys, ObjectMapper json) {
        this.cipher = cipher;
        this.keys = keys;
        this.json = json;
    }

    /**
     * 为执行和调用文档建立一致的项目、账户及修订标识。
     *
     * @param ref MySQL原始记录的主键、时间和修订号
     * @param traceId 关联的执行追踪号
     * @param project 归属项目主键
     * @param code 项目编码
     * @param actor 日志所属控制台账户 ID
     * @return 可继续填充的基础文档映射
     */
    private Map<String, Object> base(
            ElasticLogClient.Ref ref, String traceId, Long project, String code, Long actor) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("id", ref.id());
        meta.put("stamp", ref.stamp());
        meta.put("created_at", ElasticLogClient.date(ref.time()));
        meta.put("trace_id", traceId);
        meta.put("project_id", project);
        meta.put("project_code", code);
        meta.put("actor_user_id", actor);
        return meta;
    }

    /**
     * 将同一次执行拆成正文、历史字段和规则集步骤文档，只有当前记录才参与相应统计。
     *
     * @param ref MySQL原始记录的主键、时间和修订号
     * @param log 原始执行记录
     * @param frames 规则集步骤统计 JSON
     * @param current 是否仍是当前有效记录
     * @return 按执行、历史、步骤顺序生成的三个文档
     */
    public List<ElasticLogClient.Document> execution(
            ElasticLogClient.Ref ref, RuleExecutionLog log, String frames, boolean current) {
        var meta =
                base(
                        ref,
                        log.getTraceId(),
                        log.getExecutionProjectId(),
                        log.getProjectCode(),
                        log.getActorUserId());
        meta.put("source", log.getSource());
        meta.put("root_rule_id", log.getRootRuleId());
        meta.put("rule_code", log.getRuleCode());
        meta.put("started_at", ElasticLogClient.date(log.getStartedAt()));
        if (log.getStartedAt() != null)
            meta.put("started_micros", ElasticLogClient.microsAtOrAfter(log.getStartedAt()));
        meta.put("rule_version", log.getRuleVersion());
        meta.put("revision_id", log.getRevisionId());
        meta.put("attempt_no", log.getAttemptNo());
        meta.put("success", log.getSuccess());
        meta.put("model_type", log.getModelType());
        meta.put("cost_ms", log.getExecuteTimeMs());
        meta.put("artifact_digest", log.getArtifactDigest());
        var execution = new LinkedHashMap<>(meta);
        execution.put("root_trace_id", log.getTraceId());
        execution.put("body", encodeBody(ElasticLogClient.EXECUTION, ref, log));
        var history = new LinkedHashMap<>(meta);
        boolean eligible = current && HistoryFieldIndex.eligible(log);
        history.put("eligible", eligible);
        if (eligible) {
            String snapshot = log.getHistoryFields();
            JSONObject data = JSON.parseObject(snapshot);
            if (data.getIntValue("version") == 1 && data.getJSONObject("fields") != null)
                indexFields(history, data.getJSONObject("fields"));
            // Preserve the original JSON, including explicit nulls, decimal precision and old API
            // IDs.
            history.put("body", encodeBody(ElasticLogClient.HISTORY, ref, snapshot));
        }
        var steps = new LinkedHashMap<>(meta);
        steps.put("eligible", current);
        steps.put("stats_status", log.getRuleSetStatsStatus());
        steps.put("frames", frames == null ? List.of() : JSON.parseArray(frames));
        return List.of(
                new ElasticLogClient.Document(ElasticLogClient.EXECUTION, ref, execution),
                new ElasticLogClient.Document(ElasticLogClient.HISTORY, ref, history),
                new ElasticLogClient.Document(ElasticLogClient.STEPS, ref, steps));
    }

    /**
     * 为模块调用构建可筛选的元数据和完整日志正文。
     *
     * @param ref MySQL原始记录的主键、时间和修订号
     * @param log 模块调用记录
     * @return 带修订标记的调用文档
     */
    public ElasticLogClient.Document call(ElasticLogClient.Ref ref, RuleRuntimeCallLog log) {
        var doc =
                base(
                        ref,
                        log.getTraceId(),
                        log.getProjectId(),
                        log.getProjectCode(),
                        log.getActorUserId());
        doc.put("root_trace_id", log.getRootTraceId());
        doc.put("rule_trace_id", log.getRuleTraceId());
        doc.put("call_id", log.getCallId());
        doc.put("module_type", log.getModuleType());
        doc.put("action_type", log.getActionType());
        doc.put("datasource_id", log.getDatasourceId());
        doc.put("target_ref_id", log.getTargetRefId());
        if (log.getModelFormat() != null) doc.put("model_format", log.getModelFormat());
        if (log.getModelExecutionDigest() != null) doc.put("model_execution_digest", log.getModelExecutionDigest());
        if (log.getModelEnvDigest() != null) doc.put("model_env_digest", log.getModelEnvDigest());
        doc.put("target_code", log.getTargetCode());
        doc.put("success", log.getSuccess());
        doc.put("request_success", log.getRequestSuccess());
        doc.put("found", log.getFound());
        doc.put("provider_request", log.getProviderRequest());
        doc.put("cost_ms", log.getCostTimeMs());
        doc.put("attempt_no", log.getAttemptNo());
        doc.put("body", encodeBody(ElasticLogClient.CALL, ref, log));
        return new ElasticLogClient.Document(ElasticLogClient.CALL, ref, doc);
    }

    /**
     * 将日志内容与类别及修订标记共同序列化，供读取时校验归属。
     *
     * @param kind 日志类别
     * @param ref MySQL原始记录的主键、时间和修订号
     * @param value 执行、调用或历史字段原文
     * @return 带身份信息的 JSON 文本
     */
    private String encodeBody(String kind, ElasticLogClient.Ref ref, Object value) {
        try {
            return json.writeValueAsString(
                    Map.of("kind", kind, "stamp", ref.stamp(), "value", value));
        } catch (IOException e) {
            throw new IllegalArgumentException("日志快照序列化失败", e);
        }
    }

    /**
     * 解码新旧正文，核对日志类型与修订后再转换为目标类型。
     *
     * @param <T> 正文目标类型
     * @param kind 日志类别
     * @param ref 预期记录及修订
     * @param body 索引中的正文文本
     * @param type 反序列化使用的 Class
     * @return 正文对象，损坏或身份不一致时为 null
     */
    public <T> T open(String kind, ElasticLogClient.Ref ref, String body, Class<T> type) {
        if (body == null) return null;
        try {
            var envelope = json.readTree(body.startsWith("v1:") ? decodeLegacyBody(body) : body);
            if (!kind.equals(envelope.path("kind").asText())
                    || !ref.stamp().equals(envelope.path("stamp").asText())) return null;
            return json.treeToValue(envelope.get("value"), type);
        } catch (IOException | RuntimeException damaged) {
            return null;
        }
    }

    /**
     * 先解密历史正文，再根据压缩前缀决定是否进行 Base64 和 GZIP 解码。
     *
     * @param body 旧版密文
     * @return 旧版 JSON 正文
     * @throws IOException 解压历史数据失败
     */
    private String decodeLegacyBody(String body) throws IOException {
        String plain = cipher.decrypt(body);
        if (!plain.startsWith("gz:")) return plain;
        byte[] compressed = Base64.getDecoder().decode(plain.substring(3));
        try (var gzip = new GZIPInputStream(new ByteArrayInputStream(compressed))) {
            return new String(gzip.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /**
     * 为历史字段生成带类型的精确匹配标记和数值维度，超限的字段不标记为完整。
     *
     * @param doc 接收检索字段的文档映射
     * @param fields 待建立索引的历史字段集合
     */
    private void indexFields(Map<String, Object> doc, JSONObject fields) {
        Set<String> tokens = new LinkedHashSet<>();
        List<String> complete = new ArrayList<>();
        List<Map<String, Object>> numbers = new ArrayList<>();
        String keyId = keys.getActiveKeyId();
        Mac mac = matcher(keyId);
        for (var field : fields.entrySet()) {
            Object value = field.getValue();
            // A large array stays available in the lossless snapshot. Never query a partial token
            // set.
            if (tokens.size() < 4096 && addTokens(tokens, mac, field.getKey(), value))
                complete.add(field.getKey());
            if (value instanceof Number n
                    && Double.isFinite(n.doubleValue())
                    && numbers.size() < 1024)
                numbers.add(Map.of("field", field.getKey(), "value", n.doubleValue()));
        }
        doc.put("field_keys", fields.keySet());
        doc.put("complete_keys", complete);
        doc.put("match_key_id", keyId);
        doc.put("match_keys", tokens);
        doc.put("numeric_fields", numbers);
    }

    /**
     * 按字段名和数值、文本或布尔类型生成匹配标记，集合逐项展开。
     *
     * @param target 累积去重后的标记集合
     * @param mac 本轮匹配使用的 MAC 实例
     * @param field 原始字段名
     * @param value 待编码的字段值
     * @return 所有可索引项均处理完时为 true
     */
    private static boolean addTokens(Set<String> target, Mac mac, String field, Object value) {
        if (value == null || value instanceof String s && s.isBlank()) return true;
        if (value instanceof Collection<?> collection) {
            for (Object item : collection)
                if (target.size() >= 4096 || !addTokens(target, mac, field, item)) return false;
            return true;
        }
        String typed;
        if (value instanceof Number n)
            typed = "n" + new BigDecimal(n.toString()).stripTrailingZeros().toString();
        else if (value instanceof String s) typed = "s" + s;
        else if (value instanceof Boolean b) typed = "b" + b;
        else return false;
        target.add(
                Base64.getUrlEncoder()
                        .withoutPadding()
                        .encodeToString(
                                mac.doFinal(
                                        (field + "\u0000" + typed)
                                                .getBytes(StandardCharsets.UTF_8))));
        return true;
    }

    /**
     * 为查询端提供当前匹配算法使用的密钥版本。
     *
     * @return 当前生效的密钥 ID
     */
    public String matchKeyId() {
        return keys.getActiveKeyId();
    }

    /**
     * 对查询值复用写入时的类型区分和密钥派生规则。
     *
     * @param field 字段名
     * @param value 查询值
     * @return 可用于精确查询的标记集合，无法完整生成时为 null
     */
    public Set<String> matchTokens(String field, Object value) {
        Set<String> tokens = new LinkedHashSet<>();
        return addTokens(tokens, matcher(matchKeyId()), field, value) ? tokens : null;
    }

    /**
     * 使用独立的历史相等比较用途标识派生本次匹配所需的 MAC。
     *
     * @param id 主密钥版本标识
     * @return 已初始化的 HMAC-SHA256 实例
     */
    private Mac matcher(String id) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(
                    new SecretKeySpec(
                            keys.getMasterKeys().get(id).getBytes(StandardCharsets.UTF_8),
                            "HmacSHA256"));
            byte[] scoped =
                    mac.doFinal("tianshu/history/equality/v1".getBytes(StandardCharsets.UTF_8));
            mac.init(new SecretKeySpec(scoped, "HmacSHA256"));
            return mac;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("无法初始化历史字段匹配密钥", e);
        }
    }
}
