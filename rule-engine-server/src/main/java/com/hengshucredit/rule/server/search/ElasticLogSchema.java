package com.hengshucredit.rule.server.search;

import static com.hengshucredit.rule.server.search.ElasticLogClient.ResourceError.ABSENT;
import static com.hengshucredit.rule.server.search.ElasticLogClient.ResourceError.ALREADY_EXISTS;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 核对日志索引模板和有效映射，补齐兼容差异并保留部署设置，必要时标记历史月份暂不使用聚合。
 */
final class ElasticLogSchema {
    static final List<String> KINDS =
            List.of(
                    ElasticLogClient.EXECUTION,
                    ElasticLogClient.CALL,
                    ElasticLogClient.HISTORY,
                    ElasticLogClient.STEPS);
    private static final int VERSION = 2;
    private static final String REPLAY_KEY = "tianshu_history_requires_replay";
    private static final String VERSION_KEY = "tianshu_log_schema_version";
    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;
    private static final DateTimeFormatter MONTH = DateTimeFormatter.ofPattern("yyyy.MM");
    private final ElasticLogClient es;
    private final String prefix;
    private final ObjectNode desired;

    /**
     * 从类路径读取日志索引所需的字段契约，供后续比对。
     *
     * @param es 日志检索客户端
     * @param prefix 索引名称前缀
     * @param json 序列化请求和解析响应的对象映射器
     * @param resource 映射契约 JSON 的类路径
     */
    ElasticLogSchema(ElasticLogClient es, String prefix, ObjectMapper json, String resource) {
        this.es = es;
        this.prefix = prefix;
        try (var stream = getClass().getResourceAsStream(resource)) {
            if (stream == null) throw new SchemaException("缺少 ES 日志映射契约");
            desired = (ObjectNode) json.readTree(stream);
        } catch (IOException e) {
            throw new SchemaException("ES 日志映射契约无效");
        }
    }

    /**
     * 表示日志检索结构与约定不符，消息限定为已验证的资源名、契约属性和固定诊断。
     */
    static final class SchemaException extends IllegalStateException {
        /**
         * 封装映射契约缺失、冲突或写入未确认的原因。
         *
         * @param message 诊断提示
         */
        SchemaException(String message) {
            super(message);
        }
    }

    /**
     * 依次复核所有受管理的日志类别及已有月索引。
     *
     * @param verifiedIndices 收集已通过映射检查的月索引
     * @param replayIndices 收集需重建历史数据的索引
     */
    void reconcile(Set<String> verifiedIndices, Set<String> replayIndices) {
        for (String kind : KINDS) reconcile(kind, verifiedIndices, replayIndices);
    }

    /**
     * 更新指定类别模板，模拟本月和下月实际映射，再复核已有索引。
     *
     * @param kind 日志类别
     * @param verifiedIndices 收集已通过映射检查的月索引
     * @param replayIndices 收集需重建历史数据的索引
     */
    void reconcile(String kind, Set<String> verifiedIndices, Set<String> replayIndices) {
        YearMonth now = YearMonth.now();
        String family = prefix + "-" + kind + "-v1";
        boolean newer = reconcileTemplate(family);
        // A higher-priority operator template may win even after the managed template was saved.
        verifyEffective(family + "-" + now.format(MONTH));
        verifyEffective(family + "-" + now.plusMonths(1).format(MONTH));
        reconcileIndices(family, newer, verifiedIndices, replayIndices);
    }

    /**
     * 按契约版本创建或更新模板，写后重新读取确认，保留高于本程序的版本。
     *
     * @param name 目标索引或模板名
     * @return 目标模板版本较新、应避免降级时为 true
     */
    private boolean reconcileTemplate(String name) {
        String path = "_index_template/" + name;
        ObjectNode current = readTemplate(name);
        if (current == null) {
            request("PUT", path + "?create=true", makeTemplate(name, null), ALREADY_EXISTS);
            current = readTemplate(name);
            if (current == null) throw conflict(name, "index_template", "创建后仍不存在");
        }
        JsonNode version = current.path("_meta").path(VERSION_KEY);
        if (!version.isMissingNode()
                && (!version.isIntegralNumber()
                        || !version.canConvertToInt()
                        || version.intValue() < 0))
            throw conflict(name, "_meta." + VERSION_KEY, "版本号无效");
        if (version.asInt() > VERSION) return true;
        ObjectNode updated = makeTemplate(name, current);
        if (!updated.equals(current)) {
            request("PUT", path, updated);
            ObjectNode saved = readTemplate(name);
            if (saved == null || !makeTemplate(name, saved).equals(saved))
                throw conflict(name, "index_template", "更新后复核失败");
        }
        return false;
    }

    /**
     * 查询完全匹配名称的单一模板，区分真实缺失与异常响应。
     *
     * @param name 目标索引或模板名
     * @return 索引模板对象，已确认不存在时为 null
     */
    private ObjectNode readTemplate(String name) {
        String path = "_index_template/" + name;
        JsonNode response = request("GET", path, null, ABSENT);
        if (response == null) return null;
        JsonNode entries = response.path("index_templates");
        if (!entries.isArray()
                || entries.size() != 1
                || !name.equals(entries.get(0).path("name").asText())
                || !(entries.get(0).path("index_template") instanceof ObjectNode template))
            throw conflict(name, "index_template", "读取结果无效");
        return template;
    }

    /**
     * 在副本中修复受管字段和副本策略，拒绝接管其他索引范围或数据流模板。
     *
     * @param name 目标索引或模板名
     * @param current 现有模板，首次创建时为空
     * @return 待保存的兼容模板
     */
    private ObjectNode makeTemplate(String name, ObjectNode current) {
        ObjectNode next = current == null ? JSON.objectNode() : current.deepCopy();
        ArrayNode patterns = JSON.arrayNode().add(name + "-*");
        if (current != null && !patterns.equals(current.get("index_patterns")))
            throw conflict(name, "index_patterns", "同名模板的管理范围不同");
        if (next.has("data_stream")) throw conflict(name, "data_stream", "日志需要物理月索引");
        next.set("index_patterns", patterns);
        String policy = prefix + "-log-replicas-v1";
        for (String key : List.of("composed_of", "ignore_missing_component_templates")) {
            if (next.has(key) && !next.path(key).isArray()) throw conflict(name, key, "组件列表无效");
            ArrayNode refs = next.withArray(key);
            if (!refs.valueStream().anyMatch(value -> policy.equals(value.textValue())))
                refs.add(policy);
        }
        object(next, "_meta", name).put(VERSION_KEY, VERSION);
        ObjectNode mappings = object(object(next, "template", name), "mappings", name);
        // Updating the template only changes future indices. Fix obsolete managed definitions
        // here, while rejecting incompatible mappings on physical indices that already hold data.
        if (mappings.path("_source") instanceof ObjectNode source) {
            source.remove(List.of("includes", "excludes", "mode"));
            if (source.has("enabled") && !source.path("enabled").asBoolean())
                source.put("enabled", true);
        }
        if (mappings.path("_routing") instanceof ObjectNode routing
                && routing.path("required").asBoolean()) routing.put("required", false);
        for (String key : List.of("enabled", "subobjects"))
            if (!mappings.path(key).asBoolean(true)) mappings.put(key, true);
        correctTemplateFields(mappings, desired);
        merge(mappings, mappingPatch(name, mappings));
        return next;
    }

    /**
     * 递归修正未来索引需要的字段类型及开关，保留可兼容的自定义元数据。
     *
     * @param actual 当前映射定义
     * @param expected 应用声明的目标定义
     */
    private static void correctTemplateFields(ObjectNode actual, ObjectNode expected) {
        for (var field : expected.path("properties").properties()) {
            String key = field.getKey();
            if (actual.path("runtime") instanceof ObjectNode runtime) runtime.remove(key);
            if (!(actual.path("properties").path(key) instanceof ObjectNode child)) continue;
            ObjectNode definition = (ObjectNode) field.getValue();
            String type = definition.path("type").asText();
            boolean object = type.equals("object") || type.equals("nested");
            if (!type.equals(child.path("type").asText(child.has("properties") ? "object" : ""))) {
                // Type-specific options may be illegal for the replacement. Preserve compatible
                // operator metadata, multi-fields on leaves and custom properties on objects.
                child.retain(List.of("meta", object ? "properties" : "fields"));
                child.put("type", type);
            }
            for (String flag : object ? List.of("enabled") : List.of("index", "doc_values"))
                if (child.path(flag).asBoolean(true) != definition.path(flag).asBoolean(true))
                    child.put(flag, definition.path(flag).asBoolean(true));
            if (!object) child.remove(List.of("normalizer", "script", "null_value"));
            if (definition.has("format")) child.set("format", definition.get("format"));
            correctTemplateFields(child, definition);
        }
    }

    /**
     * 模拟创建月索引并检查最终生效的映射和原文存储方式，识别高优先级模板覆盖。
     *
     * @param index 待检查的物理月索引名
     */
    private void verifyEffective(String index) {
        JsonNode template =
                request(
                                "POST",
                                "_index_template/_simulate_index/"
                                        + index
                                        + "?include_defaults=true",
                                null)
                        .path("template");
        if (!(template.path("mappings") instanceof ObjectNode mappings))
            throw conflict(index, "template.mappings", "模拟结果缺少有效映射");
        JsonNode settings = template.path("settings");
        JsonNode mode = settings.at("/index/mapping/source/mode");
        if (mode.isMissingNode()) mode = settings.path("index.mapping.source.mode");
        if (!mode.isMissingNode() && !"stored".equalsIgnoreCase(mode.asText()))
            throw conflict(index, "index.mapping.source.mode", "需要保留完整原文");
        requireComplete(index, mappings);
    }

    /**
     * 逐月核对并补齐兼容字段，影响历史聚合时同步持久化重放标记。
     *
     * @param family 该日志类别的月索引前缀
     * @param newer 模板是否高于当前应用支持的版本
     * @param verifiedIndices 收集已通过映射检查的月索引
     * @param replayIndices 收集需重建历史数据的索引
     */
    private void reconcileIndices(
            String family, boolean newer, Set<String> verifiedIndices, Set<String> replayIndices) {
        String path = "_resolve/index/" + family + "-*?expand_wildcards=all";
        JsonNode found = request("GET", path, null);
        Pattern monthly = Pattern.compile(Pattern.quote(family) + "-[0-9]{4}\\.(0[1-9]|1[0-2])");
        for (String kind : List.of("aliases", "data_streams", "indices")) {
            if (!found.path(kind).isArray()) throw conflict(family, kind, "索引解析结果无效");
            for (JsonNode entry : found.path(kind)) {
                if (!entry.path("name").isTextual()) throw conflict(family, kind, "缺少索引名称");
                String name = entry.get("name").textValue();
                if (!monthly.matcher(name).matches()) continue;
                if (!"indices".equals(kind)) throw conflict(name, kind, "日志需要物理月索引");
                ObjectNode mappings = readMappings(name);
                ObjectNode patch = mappingPatch(name, mappings);
                boolean history = family.equals(prefix + "-" + ElasticLogClient.HISTORY + "-v1");
                boolean replay = history && requiresReplay(name, mappings);
                if (!patch.isEmpty()) {
                    if (newer) throw conflict(name, firstDifference(patch), "模板版本高于当前服务，请使用新版复核");
                    if (history && patch.path("properties").properties().stream().anyMatch(
                            field -> !Set.of("order_no", "experiment_trace_id").contains(field.getKey()))) {
                        // Adding fields or raising ignore_above never indexes old _source values.
                        // Persist the fallback in the same cluster-state update as the mapping.
                        ObjectNode meta = object(mappings, "_meta", name).deepCopy();
                        meta.put(REPLAY_KEY, true);
                        patch.set("_meta", meta);
                        replay = true;
                    }
                    request("PUT", name + "/_mapping", patch);
                    ObjectNode saved = readMappings(name);
                    requireComplete(name, saved);
                    if (replay && !requiresReplay(name, saved))
                        throw conflict(name, "_meta." + REPLAY_KEY, "历史聚合回退标记复核失败");
                }
                if (replay) replayIndices.add(name);
                verifiedIndices.add(name);
            }
        }
    }

    /**
     * 进程首次写入某月时确认目标是同名物理索引，缺失时先模拟再创建并复查。
     *
     * @param name 目标索引或模板名
     * @return 该历史索引仍需重放时为 true
     */
    boolean verifyWriteTarget(String name) {
        String path = "_resolve/index/" + name + "?expand_wildcards=all";
        JsonNode targets = request("GET", path, null, ABSENT);
        boolean exists = false;
        if (targets != null) {
            for (String kind : List.of("aliases", "data_streams", "indices")) {
                if (!targets.path(kind).isArray()) throw conflict(name, kind, "索引解析结果无效");
                for (JsonNode target : targets.path(kind)) {
                    if (!kind.equals("indices")
                            || !name.equals(target.path("name").asText())
                            || exists) throw conflict(name, kind, "日志需要同名物理月索引");
                    exists = true;
                }
            }
        }
        if (!exists) {
            verifyEffective(name);
            request("PUT", name, JSON.objectNode(), ALREADY_EXISTS);
        }
        ObjectNode mappings = readMappings(name);
        requireComplete(name, mappings);
        return name.startsWith(prefix + "-" + ElasticLogClient.HISTORY + "-v1-")
                && requiresReplay(name, mappings);
    }

    /**
     * 读取并校验历史月份的重放标记。
     *
     * @param name 目标索引或模板名
     * @param mappings 索引当前的字段映射
     * @return 原文中的字段仍需重新索引时为 true
     */
    private static boolean requiresReplay(String name, ObjectNode mappings) {
        JsonNode marker = mappings.path("_meta").path(REPLAY_KEY);
        if (!marker.isMissingNode() && !marker.isBoolean())
            throw conflict(name, "_meta." + REPLAY_KEY, "历史聚合回退标记无效");
        return marker.asBoolean();
    }

    /**
     * 读取精确的物理索引映射，核实索引保留完整原文。
     *
     * @param index 待检查的物理月索引名
     * @return 已核对来源存储模式的字段映射
     */
    private ObjectNode readMappings(String index) {
        JsonNode response = request("GET", index + "/_mapping", null);
        if (response.size() != 1
                || !(response.path(index).path("mappings") instanceof ObjectNode mappings))
            throw conflict(index, "_mapping", "返回的物理索引与目标不符");
        JsonNode settings =
                request(
                        "GET",
                        index
                                + "/_settings/index.mapping.source.mode?flat_settings=true&include_defaults=true",
                        null);
        if (settings.size() != 1 || !settings.path(index).isObject())
            throw conflict(index, "index.mapping.source.mode", "无法核对物理索引设置");
        JsonNode mode = settings.get(index).path("settings").path("index.mapping.source.mode");
        if (mode.isMissingNode())
            mode = settings.get(index).path("defaults").path("index.mapping.source.mode");
        if (!"stored".equalsIgnoreCase(mode.asText()))
            throw conflict(index, "index.mapping.source.mode", "需要保留完整原文");
        return mappings;
    }

    /**
     * 验证映射是否完整，仍有待补差异时报告第一处不符合项。
     *
     * @param name 目标索引或模板名
     * @param mappings 索引当前的字段映射
     */
    private void requireComplete(String name, ObjectNode mappings) {
        ObjectNode patch = mappingPatch(name, mappings);
        if (!patch.isEmpty()) throw conflict(name, firstDifference(patch), "有效映射未达到应用要求");
    }

    /**
     * 从非空映射补丁中递归定位首处差异。
     *
     * @param patch 待应用的映射差异
     * @return 字段路径或首个配置键
     */
    private static String firstDifference(ObjectNode patch) {
        JsonNode properties = patch.path("properties");
        if (properties.isObject() && !properties.isEmpty()) {
            String field = properties.fieldNames().next();
            ObjectNode definition = (ObjectNode) properties.get(field);
            return definition.has("properties") ? field + "." + firstDifference(definition) : field;
        }
        return patch.fieldNames().next();
    }

    /**
     * 检查原文、路由及嵌套字段前提后生成可兼容的映射增量。
     *
     * @param name 目标索引或模板名
     * @param mappings 索引当前的字段映射
     * @return 待补充或调整的字段定义，无差异时为空对象
     */
    private ObjectNode mappingPatch(String name, ObjectNode mappings) {
        JsonNode source = mappings.path("_source");
        if (!source.path("enabled").asBoolean(true)
                || !"stored".equalsIgnoreCase(source.path("mode").asText("stored"))
                || !source.path("includes").isEmpty()
                || !source.path("excludes").isEmpty()) throw conflict(name, "_source", "需要保留完整原文");
        if (mappings.path("_data_stream_timestamp").path("enabled").asBoolean())
            throw conflict(name, "data_stream", "日志需要物理月索引");
        if (mappings.path("_routing").path("required").asBoolean())
            throw conflict(name, "_routing.required", "日志未配置自定义路由");
        if (!mappings.path("enabled").asBoolean(true)
                || !mappings.path("subobjects").asBoolean(true))
            throw conflict(name, "mappings", "索引需要可查询的对象和嵌套字段");
        return fieldPatch(name, "", mappings, desired);
    }

    /**
     * 递归比较类型及检索语义，保留已有合法选项，只输出可在线补齐的差异。
     *
     * @param name 目标索引或模板名
     * @param path 当前字段在映射中的路径
     * @param actual 当前映射定义
     * @param expected 应用声明的目标定义
     * @return 当前字段和子项的最小变更集
     */
    private static ObjectNode fieldPatch(
            String name, String path, ObjectNode actual, ObjectNode expected) {
        ObjectNode patch = JSON.objectNode();
        if (!path.isEmpty()) {
            String type = expected.path("type").asText();
            String existing = actual.path("type").asText(actual.has("properties") ? "object" : "");
            if (!type.equals(existing)) throw conflict(name, path, "字段类型与目标 " + type + " 不兼容");
            if ("object".equals(type) || "nested".equals(type)) {
                requireFlag(name, path, actual, expected, "enabled");
            } else {
                requireFlag(name, path, actual, expected, "index");
                requireFlag(name, path, actual, expected, "doc_values");
                for (String parameter : List.of("normalizer", "null_value", "script"))
                    if (actual.hasNonNull(parameter))
                        throw conflict(name, path + "." + parameter, "改变了字段检索语义");
                if (expected.has("format") && !expected.get("format").equals(actual.get("format")))
                    throw conflict(name, path + ".format", "日期格式不兼容");
            }
        }
        // ES serializes boolean dynamic values as strings. Compare semantic scalar values.
        for (String key : List.of("dynamic", "ignore_above")) {
            if (expected.has(key) && !expected.path(key).asText().equals(actual.path(key).asText()))
                patch.set(key, expected.get(key));
        }
        if ("keyword".equals(expected.path("type").asText())
                && !expected.has("ignore_above")
                && actual.has("ignore_above")
                && actual.get("ignore_above").asInt() != Integer.MAX_VALUE)
            patch.put("ignore_above", Integer.MAX_VALUE);
        ObjectNode children = JSON.objectNode();
        JsonNode actualProps = actual.path("properties");
        if (actual.has("properties") && !actualProps.isObject())
            throw conflict(name, path.isEmpty() ? "properties" : path, "字段映射无效");
        for (var entry : expected.path("properties").properties()) {
            String key = entry.getKey();
            String field = path.isEmpty() ? key : path + "." + key;
            if (actual.path("runtime").has(key)) throw conflict(name, field, "运行时字段覆盖了持久化字段");
            if (!actualProps.has(key)) {
                children.set(key, entry.getValue());
            } else if (actualProps.get(key) instanceof ObjectNode child) {
                ObjectNode delta = fieldPatch(name, field, child, (ObjectNode) entry.getValue());
                if (!delta.isEmpty()) children.set(key, delta);
            } else throw conflict(name, field, "字段映射无效");
        }
        if (!children.isEmpty()) patch.set("properties", children);
        if (!patch.isEmpty() && expected.has("type")) {
            // ES resets some omitted field parameters (notably meta) when updating a mapper.
            // Re-send the existing options for this field, limiting child updates to the diff.
            for (var option : actual.properties())
                if (!option.getKey().equals("properties") && !patch.has(option.getKey()))
                    patch.set(option.getKey(), option.getValue());
            patch.set("type", expected.get("type"));
        }
        return patch;
    }

    /**
     * 比对字段开关，缺省按启用处理，发现不兼容配置时中止。
     *
     * @param name 目标索引或模板名
     * @param path 当前字段在映射中的路径
     * @param actual 当前映射定义
     * @param expected 应用声明的目标定义
     * @param flag 待核对的布尔属性名
     */
    private static void requireFlag(
            String name, String path, ObjectNode actual, ObjectNode expected, String flag) {
        if (actual.path(flag).asBoolean(true) != expected.path(flag).asBoolean(true))
            throw conflict(name, path + "." + flag, "字段映射参数不兼容");
    }

    /**
     * 访问或新建映射的对象子节点，已有同名非对象属性时拒绝修改。
     *
     * @param parent 父映射
     * @param key 子属性名
     * @param name 目标索引或模板名
     * @return 可直接补充字段的子对象
     */
    private static ObjectNode object(ObjectNode parent, String key, String name) {
        if (!parent.has(key)) return parent.putObject(key);
        if (parent.get(key) instanceof ObjectNode child) return child;
        throw conflict(name, key, "结构无效");
    }

    /**
     * 递归合并增量对象，未涉及的原映射项保持不变。
     *
     * @param target 待更新的模板节点
     * @param delta 需要合并的映射增量
     */
    private static void merge(ObjectNode target, ObjectNode delta) {
        for (var entry : delta.properties()) {
            if (target.get(entry.getKey()) instanceof ObjectNode child
                    && entry.getValue() instanceof ObjectNode patch) merge(child, patch);
            else target.set(entry.getKey(), entry.getValue());
        }
    }

    /**
     * 调用索引管理接口，所有资源错误均按异常处理。
     *
     * @param method HTTP请求方法
     * @param path 目标接口的相对路径
     * @param body 待序列化的请求对象，可为空
     * @return 经确认的 ES 响应
     */
    private JsonNode request(String method, String path, ObjectNode body) {
        return request(method, path, body, null);
    }

    /**
     * 仅对明确预期的资源错误返回空值，PUT 还必须得到集群确认。
     *
     * @param method HTTP请求方法
     * @param path 目标接口的相对路径
     * @param body 待序列化的请求对象，可为空
     * @param expectedError 允许忽略的精确资源错误类型
     * @return 成功响应或符合预期资源状态时的 null
     */
    private JsonNode request(
            String method,
            String path,
            ObjectNode body,
            ElasticLogClient.ResourceError expectedError) {
        JsonNode result;
        try {
            result = es.request(method, path, body == null ? "" : es.encode(body), false);
        } catch (ElasticLogClient.HttpFailure e) {
            if (e.resourceError == expectedError) return null;
            throw new SchemaException("ES HTTP " + e.status + " " + method + " " + path);
        } catch (IllegalStateException e) {
            throw new SchemaException("ES " + method + " " + path + " 连接或响应读取失败");
        }
        if ("PUT".equals(method) && !result.path("acknowledged").booleanValue())
            throw new SchemaException("ES PUT " + path + " 未获集群确认");
        return result;
    }

    /**
     * 将冲突位置和原因合并为可定位的映射错误。
     *
     * @param name 目标索引或模板名
     * @param field 不兼容的映射路径
     * @param reason 无法自动应用的原因
     * @return 带索引名、字段和原因的异常
     */
    private static SchemaException conflict(String name, String field, String reason) {
        return new SchemaException("ES " + name + " [" + field + "] " + reason);
    }
}
