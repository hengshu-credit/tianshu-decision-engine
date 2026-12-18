package com.hengshucredit.rule.server.ruletest;

import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.alibaba.qlexpress4.runtime.trace.ExpressionTrace;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hengshucredit.rule.core.compiler.AdvancedCrossTableCompiler;
import com.hengshucredit.rule.core.compiler.DecisionGraphValidator;
import com.hengshucredit.rule.core.compiler.GraphScriptGenerator;
import com.hengshucredit.rule.model.dto.RuleResult;
import com.hengshucredit.rule.model.dto.RuleTraceFrame;
import com.hengshucredit.rule.server.artifact.Sha256Digests;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.BiPredicate;
import java.util.function.BiConsumer;

/** 一个批次一个实例，按行消费引擎刚产生的帧。仅保留结构身份、计数和数值分布。 */
public final class BatchTraceSummary {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_DEPTH = 48;
    private static final int MAX_PATHS = 10000;
    private static final int MAX_OBSERVATIONS_PER_ROW = 50000;
    private static final int MAX_DISTINCT_SAMPLES = 250000;
    private final Map<Key, Node> roots = new LinkedHashMap<>();
    private final Distribution elapsed = new Distribution();
    private int executions, failed, ready, noTrace, invalid, truncated, childCalls, paths;
    private boolean incomplete;
    private int observations, distinctSamples;

    private final BiPredicate<Map<?, ?>, Map<?, ?>> focus;
    private final BiConsumer<String,Boolean> onReach;

    public BatchTraceSummary() { this(null); }

    /** 复用同一棵树定位统计行。第二个参数为空表示当前规则帧，否则表示该帧的规则项事件。 */
    public BatchTraceSummary(BiPredicate<Map<?, ?>, Map<?, ?>> focus) { this(focus, null); }

    /** 日志查询可按同一条路径收集时段与明细索引。批量测试不保留单笔轨迹。 */
    public BatchTraceSummary(BiPredicate<Map<?, ?>, Map<?, ?>> focus, BiConsumer<String,Boolean> onReach) {
        this.focus = focus;
        this.onReach = onReach;
    }

    /** 每次调用代表一笔独立订单，业务流水、输入、表达式值、报文和脚本文本不进入汇总。 */
    public void accept(RuleResult result, String modelType, String modelJson, Map<String, Object> input) {
        executions++;
        observations = 0;
        if (result == null || !result.isSuccess()) failed++;
        if (result != null && result.getExecuteTimeMs() >= 0 && !"NO_ROUTE".equals(result.getExecutionStatus())) {
            elapsed.add(result.getExecuteTimeMs());
        }
        List<Object> traces = result == null ? null : result.getTraces();
        if (traces == null || traces.isEmpty()) {
            noTrace++;
            return;
        }
        int before = ready;
        try {
            Object raw = traces.get(0);
            Map<?, ?> frame = frame(raw);
            if (Boolean.TRUE.equals(frame.get("truncated")) || "TRUNCATED".equals(frame.get("status"))
                    || "TRUNCATED".equals(frame.get("traceKind"))) {
                truncated++;
                return;
            }
            if ("EXPERIMENT".equals(modelType) || "EXPERIMENT".equals(frame.get("traceKind"))
                    || "EXPERIMENT_GROUP".equals(frame.get("traceKind"))) {
                experiment(result, frame, traces);
            } else if ("RULE".equals(frame.get("traceKind")) || frame.containsKey("expressionTrace")) {
                rule(null, raw, modelType, modelJson, result, 0, new Instances());
            } else if (raw instanceof List<?> list && !list.isEmpty() && new Expr(list.get(0)).get("type") != null
                    || raw instanceof ExpressionTrace || "IF".equals(frame.get("type"))) {
                var legacy = new RuleTraceFrame();
                legacy.setExpressionTrace(traces);
                legacy.setStatus(result.isSuccess() ? "SUCCESS" : "FAILED");
                legacy.setDurationMs(result.getExecuteTimeMs());
                rule(null, legacy, modelType, modelJson, result, 0, new Instances());
            } else invalid++;
        } catch (RuntimeException malformed) {
            // 一项证据不可解析不能打断本批，也不将它计为未命中。
            if (before == ready) invalid++;
            else incomplete = true;
        }
    }

    public Map<String, Object> snapshot() {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("executions", executions);
        root.put("success", executions - failed);
        root.put("failed", failed);
        root.put("childCalls", childCalls);
        elapsed.duration(root);
        return Map.of("root", root, "coverage", Map.of("ready", ready, "noTrace", noTrace, "invalid", invalid,
                        "truncated", truncated, "pending", 0), "incomplete", incomplete,
                "rootPaths", roots.values().stream().map(Node::snapshot).toList());
    }

    private record Key(String kind, String site, String ruleId, String revisionId, String digest,
                       String version, String type, String modelDigest) {}

    /** 调用 ID 只在处理当前订单时暂存。离线子帧共用根追踪号，须按实际对象实例区分。 */
    private static final class Instances {
        final Set<Object> frames = Collections.newSetFromMap(new IdentityHashMap<>());
        final Set<String> ids = new HashSet<>();
        String root;
    }

    private void observe() {
        if (++observations > MAX_OBSERVATIONS_PER_ROW) throw new IllegalStateException("单笔追踪超过上限");
    }

    private Node node(Node parent, Key key, String name) {
        observe();
        Map<Key, Node> siblings = parent == null ? roots : parent.children;
        var node = siblings.get(key);
        if (node == null) {
            if (paths >= MAX_PATHS) throw new IllegalStateException("追踪路径数量超过上限");
            node = new Node("p" + (++paths), key, name);
            siblings.put(key, node);
        }
        return node;
    }

    private Node part(Node parent, String kind, String site, String name) {
        return node(parent, new Key(kind, site, null, null, null, null, parent.key.type(), null), name);
    }

    private final class Distribution {
        final TreeMap<Double, Integer> frequencies = new TreeMap<>();
        double sum;
        int count;
        boolean partial;

        void add(double value) {
            if (!Double.isFinite(value)) return;
            if (frequencies.containsKey(value)) frequencies.merge(value, 1, Integer::sum);
            else if (distinctSamples < MAX_DISTINCT_SAMPLES || this == elapsed) {
                frequencies.put(value,1);
                distinctSamples++;
            } else {
                partial = true;
                incomplete = true;
            }
            sum += value;
            count++;
        }

        Double percentile(double probability) {
            return ranked((int)Math.ceil(count * probability));
        }

        Double ranked(int rank) {
            if (partial) return null;
            for (var entry : frequencies.entrySet()) {
                rank -= entry.getValue();
                if (rank <= 0) return entry.getKey();
            }
            return null;
        }

        void duration(Map<String, Object> data) {
            data.put("durationSamples",count);
            data.put("avgMs", count == 0 ? null : sum / count);
            data.put("p95Ms",percentile(.95));
            data.put("p99Ms",percentile(.99));
        }

        void scores(Map<String, Object> data) {
            data.put("scoreCount", count);
            if (count == 0) return;
            data.put("avgScore", sum / count);
            data.put("scoreSum", sum);
            if (partial) return;
            data.put("scoreMedian", (percentile(.5) + ranked(count / 2 + 1)) / 2);
            data.put("scoreP95", percentile(.95));
            var bins = new TreeMap<Double,Integer>();
            double width = Math.max(1, Math.ceil((frequencies.lastKey() - frequencies.firstKey()) / 10));
            frequencies.forEach((v,n) -> bins.merge(Math.floor(v / width) * width, n, Integer::sum));
            double first = bins.firstKey(), last = bins.lastKey();
            for (int i = 1; i <= 10 && first + i * width < last; i++) bins.putIfAbsent(first + i * width, 0);
            data.put("scoreBins", bins.entrySet().stream().map(e -> Map.of("label",
                    "[" + e.getKey() + ", " + (e.getKey() + width) + ")", "count", e.getValue())).toList());
        }
    }

    private final class Node {
        final String pathId;
        final Key key;
        final String name;
        final Map<Key,Node> children = new LinkedHashMap<>();
        final Map<String,Object> extra = new LinkedHashMap<>();
        List<Map<String,Object>> ruleItems = List.of();
        final Distribution duration = new Distribution();
        final Distribution scores = new Distribution();
        int calls, rootCount, hitRoots, hit, miss, skip, unknown, success, errors;
        int lastRoot, lastHit;

        Node(String pathId, Key key, String name) {
            this.pathId = pathId;
            this.key = key;
            this.name = name;
        }

        void reach() {
            reach(null);
        }

        void reach(Boolean decision) {
            if (onReach != null) onReach.accept(pathId, decision);
            calls++;
            if (lastRoot != executions) {
                rootCount++;
                lastRoot = executions;
            }
        }

        void status(Object status, Object ms) {
            reach();
            if ("SUCCESS".equals(status)) success++;
            else if ("FAILED".equals(status) || "ERROR".equals(status) || "THROTTLED".equals(status)) errors++;
            else unknown++;
            if (ms instanceof Number n && n.doubleValue() >= 0) duration.add(n.doubleValue());
        }

        void decision(Object evaluated, Object value) {
            if (Boolean.FALSE.equals(evaluated)) { skip++; return; }
            if (value instanceof Boolean || Boolean.TRUE.equals(evaluated)) reach(value instanceof Boolean b ? b : null);
            if (Boolean.TRUE.equals(value)) {
                hit++;
                if (lastHit != executions) { hitRoots++; lastHit = executions; }
            } else if (Boolean.FALSE.equals(value)) miss++;
            else unknown++;
        }

        void increment(String field) {
            extra.put(field,((Number)extra.getOrDefault(field,0)).intValue() + 1);
        }

        void matches(int hits, boolean known) {
            if (hits > 0) increment("matchedCalls");
            if (hits > 1) increment("multipleHitCalls");
            if (known && hits == 0) increment("noHitCalls");
        }

        Map<String,Object> snapshot() {
            var out = new LinkedHashMap<String,Object>(extra);
            out.put("pathId",pathId);
            out.put("kind",key.kind());
            out.put("name",name);
            out.put("site",key.site());
            if ("rule".equals(key.kind())) out.put("modelType",key.type());
            out.put("ruleId",key.ruleId());
            out.put("revisionId",key.revisionId());
            out.put("ruleVersion",key.version());
            out.put("artifactDigest",key.digest());
            if (key.modelDigest() != null) out.put("modelDigest",key.modelDigest());
            out.put("calls",calls);
            out.put("rootCount",rootCount);
            out.put("hitRoots",hitRoots);
            if (hit + miss + skip + unknown > 0) {
                out.put("evaluated",hit + miss);
                out.put("hit",hit);
                out.put("miss",miss);
            }
            out.put("skip",skip);
            out.put("unknown",unknown);
            out.put("success",success);
            out.put("failed",errors);
            duration.duration(out);
            scores.scores(out);
            out.put("children", children.values().stream().map(Node::snapshot).toList());
            return out;
        }
    }

    private void experiment(RuleResult result, Map<?, ?> frame, List<?> traces) {
        boolean wrapper = "EXPERIMENT".equals(frame.get("traceKind")) || "EXPERIMENT_GROUP".equals(frame.get("traceKind"));
        var key = new Key("rule", "root", text(frame.get("experimentId")), null, text(frame.get("configDigest")),
                null, "EXPERIMENT", null);
        var root = node(null, key, first(frame.get("experimentName"),"分流实验"));
        root.status(result.isSuccess() ? "SUCCESS" : "FAILED", result.getExecuteTimeMs());
        ready++;
        var seen = new Instances();
        if (!wrapper) {
            experimentGroup(root,frame,traces,seen);
            return;
        }
        boolean routeFailure = traces.stream().map(BatchTraceSummary::frame).anyMatch(t ->
                "ROUTE".equals(t.get("stage")) && "FAILED".equals(t.get("status"))
                && java.util.Objects.equals(key.ruleId(),text(t.get("experimentId")))
                && java.util.Objects.equals(key.digest(),text(t.get("configDigest"))));
        if (routeFailure) part(root,"stage","ROUTE","分流条件").status("FAILED", null);
        for (Object entry : traces) {
            var group = frame(entry);
            if (!java.util.Objects.equals(key.ruleId(),text(group.get("experimentId")))
                    || !java.util.Objects.equals(key.digest(),text(group.get("configDigest")))) {
                incomplete = true;
                continue;
            }
            List<?> children = list(group.get("children"));
            if (children.isEmpty() && group.get("ruleExecution") instanceof Map<?,?> execution) {
                children = list(execution.get("trace"));
            }
            experimentGroup(root,group,children,seen);
        }
    }

    private void experimentGroup(Node root, Map<?,?> frame, List<?> children, Instances seen) {
        String phase = text(frame.get("stage"));
        if ("ROUTE".equals(phase)) {
            var stage = part(root,"stage",phase,"分流条件");
            if (stage.lastRoot != executions) stage.status(frame.get("status"),null);
            if (frame.get("condition") instanceof Map<?,?> condition) {
                var branch = part(stage,"condition",text(condition.get("conditionId")),
                        first(condition.get("conditionName"),"分组条件"));
                branch.decision(condition.get("matched") instanceof Boolean ? true : null,condition.get("matched"));
            }
            for (var child : children) rule(stage,child,null,null,null,1,seen);
            return;
        }
        var stage = part(root,"stage",phase,"TEST".equals(phase) ? "测试组" : "PRODUCTION".equals(phase) ? "生产组" : "阶段未记录");
        if (stage.lastRoot != executions) stage.reach();
        String group = text(frame.get("groupId"));
        var variant = part(stage,"variant",group,group == null ? "分组未记录" : first(frame.get("groupName"),"实验组 " + group));
        variant.status(frame.get("status"),frame.get("durationMs"));
        if (frame.get("ratio") instanceof Number ratio) variant.extra.put("ratio",ratio);
        for (var child : children) rule(variant,child,null,null,null,1,seen);
    }

    private void rule(Node parent, Object raw, String modelType, String modelJson, RuleResult result,
                      int depth, Instances seen) {
        observe();
        if (depth > MAX_DEPTH) { incomplete = true; return; }
        if (!seen.frames.add(raw)) return;
        Map<?, ?> f = frame(raw);
        String trace = text(f.get("traceId"));
        boolean rootFrame = parent == null || parent.key.kind().equals("variant") || parent.key.kind().equals("stage");
        if (rootFrame) seen.root = trace;
        else if (trace != null && !trace.equals(seen.root) && !seen.ids.add(trace)) return;
        if (f.isEmpty()) { incomplete = true; return; }
        String type = first(f.get("modelType"),modelType,"SCRIPT");
        String model = first(f.get("modelJson"),modelJson);
        var events = list(f.get("events"));
        String site = parent == null ? "root" : first(f.get("site"),f.get("callSiteId"));
        for (var event : events) {
            observe();
            if (event instanceof Map<?, ?> e && "CALL_SITE".equals(e.get("type"))) site = first(e.get("site"),site);
        }
        if (!rootFrame && site == null) {
            parent = part(parent, "unknown", "unknown", "来源节点未记录");
            parent.reach();
        }
        String revision = first(f.get("revisionId"),result == null ? null : result.getRevisionId());
        String digest = first(f.get("artifactDigest"), result == null ? null : result.getArtifactDigest());
        var key = new Key("rule", site, text(f.get("ruleId")), revision, digest, text(f.get("ruleVersion")), type,
                digest == null && model != null ? Sha256Digests.text(model) : null);
        var current = node(parent, key, first(f.get("ruleName"),f.get("ruleCode"), parent == null ? "根规则" : "子规则"));
        current.status(f.get("status"),f.get("durationMs"));
        if ("RULE_SET".equals(type) && current.calls == 1 && model != null) {
            var config = modelSnapshot(model);
            if (config.containsKey("rules")) {
                current.extra.put("hitPolicy", "PARALLEL".equalsIgnoreCase(text(config.get("executionMode"))) ? "PARALLEL" : "SERIAL");
                try {
                    current.ruleItems = TraceNodeFields.ruleItems(config);
                } catch (RuntimeException invalidConfig) {
                    // 旧快照无法还原编译顺序时，保留事件本身，不用名称猜测条件。
                    incomplete = true;
                }
            }
        }
        if (focus != null && focus.test(f, null)) current.extra.put("focused", true);
        if (parent == null) ready++; else childCalls++;
        var items = new ArrayList<Node>();
        int matched = 0;
        Boolean anyHit = null;
        for (Object event : events) {
            if (!(event instanceof Map<?, ?> e)) continue;
            String kind = text(e.get("type"));
            if ("RULE_SET_ITEM".equals(kind)) {
                int item = items.size() + 1;
                var entry = ruleItem(current,item - 1,e);
                entry.decision(e.get("evaluated"),e.get("hit"));
                items.add(entry);
                if (Boolean.TRUE.equals(e.get("hit")) && !Boolean.FALSE.equals(e.get("evaluated"))) matched++;
                if (focus != null && focus.test(f, e)) entry.extra.put("focused", true);
            } else if ("RULE_SET_SUMMARY".equals(kind)) {
                part(current,"result","summary","任一规则命中").decision(e.get("evaluated"),e.get("hit"));
                if (e.get("hit") instanceof Boolean value) anyHit = value;
            } else if ("MODULE_CALL".equals(kind)) {
                var module = part(current,"module",e.get("moduleType") + ":" + e.get("resourceId") + ":" + e.get("site"),
                        first(e.get("resourceCode"), e.get("moduleType"), "模块调用"));
                module.status(e.get("status"),e.get("durationMs"));
            }
        }
        var expressions = statements(list(f.get("expressionTrace")));
        if ("RULE_SET".equals(type)) {
            current.matches(Boolean.TRUE.equals(anyHit) ? Math.max(1,matched) : matched,anyHit != null);
            ruleSet(current,expressions,items,0);
        } else if (!expressions.isEmpty()) expressions(current,expressions,model,result == null ? null : result.getResult(),
                "SUCCESS".equals(f.get("status")));
        else if (events.isEmpty() && list(f.get("children")).isEmpty()) current.extra.put("evidence","未记录节点");
        for (Object child : list(f.get("children"))) rule(current, child,null,null,null,depth + 1,seen);
    }

    private static Map<?, ?> frame(Object raw) {
        if (raw instanceof Map<?, ?> map) return map;
        if (!(raw instanceof RuleTraceFrame frame)) return Map.of();
        var fields = new LinkedHashMap<String,Object>();
        fields.put("traceKind",frame.getTraceKind());
        fields.put("traceId",frame.getTraceId());
        fields.put("modelType",frame.getModelType());
        fields.put("modelJson",frame.getModelJson());
        fields.put("ruleId",frame.getRuleId());
        fields.put("ruleName",frame.getRuleName());
        fields.put("ruleCode",frame.getRuleCode());
        fields.put("revisionId",frame.getRevisionId());
        fields.put("artifactDigest",frame.getArtifactDigest());
        fields.put("ruleVersion",frame.getRuleVersion());
        fields.put("events",frame.getEvents());
        fields.put("status",frame.getStatus());
        fields.put("durationMs",frame.getDurationMs());
        fields.put("expressionTrace",frame.getExpressionTrace());
        fields.put("children",frame.getChildren());
        return fields;
    }

    private static String text(Object value) {
        return value == null || value.toString().isBlank() ? null : value.toString();
    }
    private static String first(Object... options) {
        for (Object value : options) if (text(value) != null) return text(value);
        return null;
    }
    private static List<?> list(Object value) { return value instanceof List<?> list ? list : List.of(); }

    /** 只读表达式的结构和已证实的布尔或计分结果，不序列化客户输入与脚本源码。 */
    private record Expr(Object source) {
        Object get(String key) {
            if (source instanceof Map<?,?> m) return m.get(key);
            if (!(source instanceof ExpressionTrace e)) return null;
            return switch (key) {
                case "type" -> e.getType();
                case "token" -> e.getToken();
                case "children" -> e.getChildren();
                case "evaluated" -> e.isEvaluated();
                case "value" -> e.getValue();
                case "line" -> e.getLine();
                case "col" -> e.getCol();
                default -> null;
            };
        }
        String token() { return text(get("token")); }
        boolean is(String type) { return type.equals(text(get("type"))); }
        boolean assigned() { return is("OPERATOR") && "=".equals(token()); }
        List<?> children() { return list(get("children")); }
        Expr child(int index) { return new Expr(children().size() <= index ? null : children().get(index)); }
        boolean evaluated() { return Boolean.TRUE.equals(get("evaluated")); }
        boolean skipped() { return Boolean.FALSE.equals(get("evaluated")); }
        boolean hit() { return !skipped() && Boolean.TRUE.equals(get("value")); }
        String where(String fallback) {
            return get("line") instanceof Number line && line.intValue() > 0 ? "第 " + line + " 行" : fallback;
        }
    }

    private static List<Expr> statements(List<?> values) {
        List<Expr> result = new ArrayList<>();
        for (var value : values) {
            var e = new Expr(value);
            if (value instanceof List<?> list) list.forEach(item -> result.add(new Expr(item)));
            else if (e.is("STATEMENT") || e.is("BLOCK")) e.children().forEach(item -> result.add(new Expr(item)));
            else if (e.get("type") != null && !e.is("DEFINE_FUNCTION") && !e.is("DEFINE_MACRO")) result.add(e);
        }
        return result;
    }

    private static Expr next(Expr branch) {
        Expr otherwise = branch.child(2);
        if (otherwise.is("BLOCK") || otherwise.is("STATEMENT")) otherwise = otherwise.child(0);
        return otherwise;
    }

    private Map<?,?> modelSnapshot(String modelJson) {
        if (modelJson != null) {
            try {
                if (JSON.readValue(modelJson,Object.class) instanceof Map<?,?> m) return m;
            } catch (IOException e) { incomplete = true; }
        }
        return Map.of();
    }

    private void expressions(Node root, List<Expr> statements, String modelJson, Object output, boolean successful) {
        Map<?,?> model = modelSnapshot(modelJson);
        switch (root.key.type()) {
            case "SCORE","SCORE_ADV" -> score(root,statements,model,output);
            case "TABLE","CROSS","CROSS_ADV" -> rows(root,statements,model,successful);
            case "TREE","FLOW" -> graph(root,statements,model);
            default -> flow(root,statements,0);
        }
    }

    /** 用本次执行所带图快照确定出边顺序和汇合边界。没有快照时仅保留可确认的表达式位置。 */
    private void graph(Node root, List<Expr> statements, Map<?,?> model) {
        if (list(model.get("nodes")).isEmpty() || list(model.get("edges")).isEmpty()) {
            root.extra.put("evidence","无图快照，仅统计已记录的表达式");
            flow(root,statements,0);
            return;
        }
        if (list(model.get("nodes")).size() > 1024 || list(model.get("edges")).size() > MAX_PATHS) {
            incomplete = true;
            return;
        }
        var graph = DecisionGraphValidator.validate(
                (JSONArray)com.alibaba.fastjson.JSON.toJSON(model.get("nodes")),
                (JSONArray)com.alibaba.fastjson.JSON.toJSON(model.get("edges")),
                "TREE".equals(root.key.type()));
        graphPath(root,graph,graph.getStartId(),null,statements,0);
    }

    /** 同一脚本块中，业务判断位于直线任务之后，随后至多一个同名的汇合标志判断。 */
    private void graphPath(Node parent, DecisionGraphValidator.ValidationResult graph, String id, String stop,
                           List<Expr> statements, int depth) {
        if (depth > MAX_DEPTH) { incomplete = true; return; }
        while (id != null && !id.equals(stop)) {
            JSONObject vertex = graph.getNodeMap().get(id);
            String type = vertex.getString("type");
            List<JSONObject> outgoing = graph.getOutgoing().get(id);
            if (!"decision".equals(type)) {
                String label = switch (type) {
                    case "start" -> "开始";
                    case "join" -> "汇合";
                    case "end" -> "结束";
                    default -> "任务";
                };
                var action = part(parent,"action",id,first(vertex.get("name"),label));
                action.extra.put("nodeType",type);
                action.reach();
                id = outgoing.isEmpty() ? null : outgoing.get(0).getString("target");
                continue;
            }
            var gate = part(parent,"gate",id,first(vertex.get("name"),"判断"));
            String merge = GraphScriptGenerator.findMergeNode(id,graph.getOutgoing(),graph.getNodeMap());
            var edges = new ArrayList<JSONObject>();
            JSONObject fallback = null;
            for (var edge : GraphScriptGenerator.orderedEdges(outgoing)) {
                if (GraphScriptGenerator.isConditionalEdge(edge)) edges.add(edge);
                else fallback = edge;
            }
            Expr test = null;
            Expr guard = null;
            for (int i = statements.size() - 1; i >= 0; i--) {
                Expr statement = statements.get(i);
                if (!statement.is("IF")) continue;
                if (merge != null && guard == null && mergeGuard(statement)) guard = statement;
                else { test = statement; break; }
            }
            if (test == null || merge != null && guard == null || test.child(0).skipped()) {
                gate.unknown++;
                incomplete = true;
                return;
            }
            gate.reach();
            if (fallback != null) edges.add(fallback);
            boolean selected = false;
            boolean allMiss = true;
            for (int index = 0; index < edges.size(); index++) {
                var edge = edges.get(index);
                String target = edge.getString("target");
                String targetName = first(graph.getNodeMap().get(target).get("name"),target);
                String edgeId = first(edge.get("id"),id + "/edge-" + index);
                String label = first(edge.get("name"),edge.get("label"),edge == fallback ? "默认分支" : "分支 " + (index+1));
                var branch = part(gate,"branch",edgeId,label + " → " + targetName);
                branch.extra.put("targetId",target);
                branch.extra.put("targetName",targetName);
                branch.extra.put("fallback",edge == fallback);
                if (branch.calls + branch.skip + branch.unknown == 0 && edge != fallback) {
                    Object config = edge.get("conditionConfig");
                    if (config instanceof String stored && stored.trim().startsWith("{")) config = modelSnapshot(stored);
                    if (config instanceof Map<?,?> tree && !tree.isEmpty()) {
                        TraceNodeFields.describe(branch.extra,Map.of("conditionRoot", tree),List.of());
                    }
                }
                Expr body;
                boolean chosen;
                if (edge == fallback) {
                    body = test.child(2);
                    chosen = allMiss;
                } else {
                    if (index > 0) test = next(test);
                    if (!test.is("IF")) { branch.unknown++; incomplete = true; allMiss = false; continue; }
                    Expr predicate = test.child(0);
                    condition(branch,predicate,0,0);
                    chosen = predicate.hit();
                    allMiss &= !predicate.skipped() && Boolean.FALSE.equals(predicate.get("value"));
                    body = test.child(1);
                }
                // 子分支直接 return 时 QL 不会把外层 BLOCK 标为已求值，仍以真实谓词判定为准。
                if (!selected && (chosen || body.evaluated())) {
                    selected = true;
                    branch.reach();
                    graphPath(branch,graph,target,merge,statements(body.children()),depth + 1);
                } else if (body.skipped()) branch.skip++;
                else branch.unknown++;
            }
            if (!selected) gate.increment("unresolvedCalls");
            if (guard == null || !guard.child(0).hit()) return;
            // 只在编译器确认到达时沿公共后续路径读取一次，辅助 IF 不作为业务节点。
            id = merge;
            statements = statements(guard.child(1).children());
        }
    }

    private static boolean mergeGuard(Expr e) {
        String variable = e.child(0).token();
        return e.child(0).is("VARIABLE") && variable != null && variable.matches("_tsDecisionMatched[0-9]+");
    }

    private void flow(Node parent, List<Expr> statements, int depth) {
        if (depth > MAX_DEPTH) { incomplete = true; return; }
        int index = 0;
        for (var e : statements) {
            String site = "stmt-" + (++index);
            if (("TREE".equals(parent.key.type()) || "FLOW".equals(parent.key.type())) && mergeGuard(e)) {
                if (e.is("IF") && e.child(0).hit()) {
                    var join = part(parent,"action",site,"汇合");
                    join.reach();
                    flow(join,statements(e.child(1).children()),depth + 1);
                }
                continue;
            }
            if (e.is("IF")) {
                String name = "判断 " + index;
                var gate = part(parent,"gate",site, "SCRIPT".equals(parent.key.type()) ? e.where(name) + " · 判断" : name);
                if ("SCRIPT".equals(parent.key.type())) statementSite(gate,e,"判断");
                Expr condition = e.child(0);
                gate.decision(condition.get("evaluated"),condition.get("value"));
                condition(gate,condition,0,0);
                for (int b = 1; b < Math.min(e.children().size(),3); b++) {
                    var block = e.child(b);
                    var branch = part(gate,"branch","branch-" + b,b == 1 ? "条件成立" : "条件不成立");
                    if (block.skipped()) branch.skip++;
                    else if (block.evaluated()) branch.reach();
                    else branch.unknown++;
                    flow(branch,statements(List.of(block.source())),depth + 1);
                }
            } else if (e.assigned() || e.is("FUNCTION") || e.is("RETURN") || e.is("METHOD")) {
                String name = e.assigned() ? "赋值" : e.is("RETURN") ? "返回" : "函数调用";
                var action = part(parent, "SCRIPT".equals(parent.key.type()) ? "line" : "action", site,
                        "SCRIPT".equals(parent.key.type()) ? e.where("语句 " + index) + " · " + name : name + " " + index);
                if ("SCRIPT".equals(parent.key.type())) statementSite(action,e,name);
                if (e.evaluated()) action.reach();
                else if (e.skipped()) action.skip++;
                else action.unknown++;
            }
        }
    }

    private static void statementSite(Node node, Expr expr, String operation) {
        node.extra.put("operation",operation);
        if (expr.get("line") instanceof Number line && line.intValue() > 0) node.extra.put("line",line.intValue());
        if (expr.get("col") instanceof Number col && col.intValue() > 0) node.extra.put("column",col.intValue());
        // 仅保留追踪结构里的变量标识符和运算类型，绝不读取表达式实际值、字符串常量或脚本行。
        Expr operand = expr.is("IF") ? expr.child(0) : expr;
        String token = operand.token();
        if (operand.is("OPERATOR") && token != null && Set.of("=","==","!=",">",">=","<","<=","&&","||").contains(token)) {
            node.extra.put("operator",token);
            Expr left = operand.child(0);
            if (left.is("VARIABLE") && left.token() != null && left.token().matches("[\\p{L}_][\\p{L}0-9_]{0,95}")) {
                node.extra.put("identifier",left.token());
            }
        }
    }

    private void condition(Node parent, Expr e, int index, int depth) {
        if (depth > MAX_DEPTH) { incomplete = true; return; }
        if (e.source() == null) return;
        boolean and = "&&".equals(e.token());
        boolean or = "||".equals(e.token());
        var node = part(parent, and || or ? "conditionGroup" : "condition", "test-" + index,
                and ? "且" : or ? "或" : "条件 " + (index + 1));
        node.decision(e.get("evaluated"),e.get("value"));
        if (and || or) {
            for (int i = 0; i < e.children().size(); i++) condition(node,e.child(i),i,depth + 1);
        }
    }

    private Node ruleItem(Node root, int index, Map<?,?> event) {
        var meta = at(root.ruleItems,index);
        var item = part(root,"item",first(event.get("itemId"),event.get("ruleItemId"),"item-" + (index+1)),
                first(event.get("ruleName"),meta.get("snapshotName"),"规则项 " + (index+1)));
        if (index < root.ruleItems.size() && item.extra.isEmpty()) {
            item.extra.putAll(root.ruleItems.get(index));
            item.extra.remove("snapshotName");
        }
        return item;
    }

    private void ruleSet(Node root, List<Expr> statements, List<Node> items, int depth) {
        if (depth > MAX_DEPTH) { incomplete = true; return; }
        for (var e : statements) {
            if (e.is("IF")) ruleSet(root,statements(e.child(1).children()),items,depth + 1);
            if (!e.assigned()) continue;
            String name = e.child(0).token();
            if (name != null && name.matches("_ruleSetEval[0-9]{1,6}")) {
                int index = Integer.parseInt(name.substring("_ruleSetEval".length()));
                Node item;
                if (index < items.size()) item = items.get(index);
                else {
                    item = ruleItem(root,index,Map.of());
                    item.decision(e.get("evaluated"),e.get("value"));
                }
                condition(item,e.child(1),0,0);
            }
        }
    }

    private record Cell(int row, int column, Object config) {}
    private List<Cell> coordinates(Map<?,?> model, boolean advanced) {
        List<Cell> coordinates = new ArrayList<>();
        int r = 0;
        for (Object value : list(model.get("cells"))) {
            r++;
            List<?> cells = list(value);
            List<?> operands = list(model.get("cellOperands"));
            List<?> rowOperands = !advanced && value instanceof List<?> && r <= operands.size() ? list(operands.get(r-1)) : List.of();
            for (int c = 1; c <= Math.max(cells.size(),rowOperands.size()); c++) {
                var raw = c <= cells.size() ? cells.get(c-1) : null;
                Object cell = raw instanceof List<?> values ? values.isEmpty() ? null : values.get(0) : raw;
                if (advanced ? !AdvancedCrossTableCompiler.isUnconfiguredCell(cell)
                        : text(cell) != null || c <= rowOperands.size() && rowOperands.get(c-1) instanceof Map<?,?>) {
                    coordinates.add(new Cell(r,c,c <= rowOperands.size() && rowOperands.get(c-1) != null ? rowOperands.get(c-1) : cell));
                }
            }
        }
        return coordinates;
    }

    private void rows(Node root, List<Expr> statements, Map<?,?> model, boolean successful) {
        boolean table = "TABLE".equals(root.key.type());
        List<?> rules = list(model.get("rules"));
        List<Cell> cells = table ? List.of() : coordinates(model,"CROSS_ADV".equals(root.key.type()));
        if (!table && root.calls == 1) {
            TraceNodeFields.matrixAxes(root.extra,model);
            for (String axis : List.of("row","col")) {
                List<?> dims = list(model.get(axis + "Dimensions"));
                if (model.get(axis + "Var") instanceof Map<?,?> field) dims = List.of(field);
                List<String> fields = new ArrayList<>();
                for (Object raw : dims) {
                    if (!(raw instanceof Map<?,?> dim)) continue;
                    Map<?,?> op = dim.get("operand") instanceof Map<?,?> operand ? operand : Map.of();
                    String label = first(op.get("label"),dim.get("varLabel"),op.get("code"),dim.get("varCode"));
                    fields.add(label == null ? "维度 " + (fields.size() + 1) : label);
                }
                if (!fields.isEmpty()) root.extra.put(axis + "Fields",fields);
            }
        }
        int index = 0;
        int hits = 0;
        Node landing = null;
        boolean known = true;
        if (table && !model.isEmpty()) root.extra.put("hitPolicy",first(model.get("hitPolicy"),"FIRST").trim().toUpperCase(java.util.Locale.ROOT));
        predicates: for (var statement : statements) {
            for (Expr branch = statement; branch.is("IF"); branch = next(branch)) {
                if (index >= MAX_PATHS) { incomplete = true; return; }
                if (table && !rules.isEmpty() && index >= rules.size()) break predicates;
                if ("UNIQUE_HIT_POLICY_MATCHED_MULTIPLE_RULES".equals(branch.child(1).child(0).token())) break predicates;
                String name = table ? "决策行 " + (index + 1) : "单元格 " + (index + 1);
                if (table && rules.size() > index && rules.get(index) instanceof Map<?,?> rule) {
                    name = first(rule.get("ruleName"),rule.get("name"),name);
                }
                Cell coord = !table && index < cells.size() ? cells.get(index) : null;
                if (coord != null) name = "第 " + coord.row + " 行 · 第 " + coord.column + " 列";
                var item = part(root,table ? "item" : "cell","row-" + index,name);
                if (table && root.calls == 1 && index < rules.size()) {
                    TraceNodeFields.describe(item.extra,at(rules,index),list(model.get("conditions")));
                    item.extra.put("order",index+1);
                }
                if (coord != null) {
                    item.extra.putIfAbsent("landed",0);
                    item.extra.put("rowIndex",coord.row - 1);
                    item.extra.put("columnIndex",coord.column - 1);
                    if (root.calls == 1) TraceNodeFields.cell(item.extra,coord.config);
                    item.extra.put("rowLabel","第 " + coord.row + " 行");
                    item.extra.put("columnLabel","第 " + coord.column + " 列");
                }
                var predicate = branch.child(0);
                if (predicate.hit()) {
                    hits++;
                    if (coord != null) landing = item;
                }
                else if (!(predicate.get("value") instanceof Boolean)) known = false;
                item.decision(predicate.get("evaluated"),predicate.get("value"));
                condition(item,predicate,0,0);
                if (table && !"UNIQUE".equals(root.extra.get("hitPolicy"))) {
                    flow(item,statements(branch.child(1).children()),0);
                }
                index++;
            }
        }
        root.matches(hits,known && index > 0 && (rules.isEmpty() || rules.size() == index));
        if ("UNIQUE".equals(root.extra.get("hitPolicy")) && hits > 1) root.increment("uniqueConflicts");
        if (!table && successful) {
            root.extra.putIfAbsent("located",0);
            root.extra.putIfAbsent("unmatched",0);
            if (hits == 1 && landing != null) {
                landing.increment("landed");
                root.increment("located");
            } else if (hits == 0 && known && index > 0 && index == cells.size()) {
                root.increment("unmatched");
            }
        }
    }

    /** 从执行时累计分的差额取实际贡献，权重已由编译器计入，不再二次相乘。 */
    private void score(Node root, List<Expr> statements, Map<?,?> model, Object output) {
        boolean advanced = "SCORE_ADV".equals(root.key.type());
        if (!model.isEmpty()) ScoreTraceFields.number(root.extra, "initialScore", model, "initialScore", 0);
        String target = null;
        double total = 0;
        int item = 0;
        Map<Node,Double> parts = new LinkedHashMap<>();
        Map<String,Node> groups = new LinkedHashMap<>();
        Node dimension = null;
        List<?> bands = List.of();
        Node band = null;
        boolean complete = true;
        List<?> thresholds = list(model.get("thresholds"));
        boolean levelInitialized = false;
        for (var s : statements) {
            if (!thresholds.isEmpty() && s.assigned() && "未知".equals(s.get("value"))) levelInitialized = true;
            if (s.assigned() && s.get("value") instanceof Number n && !s.skipped()) {
                String variable = s.child(0).token();
                if (variable == null) continue;
                if (target == null) {
                    target = variable;
                    total = n.doubleValue();
                } else if (advanced && variable.matches("_dim_[0-9]{1,6}_[0-9]{1,6}")) {
                    var coords = variable.substring(5).split("_");
                    int g = Integer.parseInt(coords[0]);
                    int d = Integer.parseInt(coords[1]);
                    var groupSpec = at(list(model.get("dimensionGroups")),g);
                    var dimSpec = at(list(groupSpec.get("dimensions")),d);
                    bands = list(dimSpec.get("rules"));
                    var group = groups.computeIfAbsent(coords[0], key -> {
                        var node = part(root,"group",key,first(groupSpec.get("groupLabel"),"维度组 " + (g+1)));
                        ScoreTraceFields.number(node.extra, "weight", groupSpec, "weight", 1);
                        node.reach();
                        return node;
                    });
                    dimension = part(group,"dimension",variable, first(dimSpec.get("varLabel"),"评分维度 " + (d+1)));
                    ScoreTraceFields.number(dimension.extra, "weight", dimSpec, "weight", 1);
                    band = null;
                } else if (advanced && target.equals(variable) && dimension != null) {
                    double delta = n.doubleValue() - total;
                    parts.put(dimension,delta);
                    if (band != null) parts.put(band,delta);
                    total = n.doubleValue();
                    dimension = null;
                }
            }
            if (!s.is("IF")) continue;
            if (levelInitialized) {
                scoreLevels(root,s,thresholds);
                break;
            }
            if (advanced && dimension != null) {
                int position = 0;
                boolean known = true;
                for (Expr b = s; b.is("IF"); b = next(b)) {
                    if (position > MAX_PATHS) { incomplete = true; return; }
                    var choice = part(dimension,"band","band-" + position,"档位 " + (++position));
                    if (choice.calls + choice.skip + choice.unknown == 0) {
                        ScoreTraceFields.describe(choice.extra, at(bands, position - 1), true);
                    }
                    var predicate = b.child(0);
                    choice.decision(predicate.get("evaluated"),predicate.get("value"));
                    condition(choice,predicate,0,0);
                    if (predicate.hit()) band = choice;
                    if (!predicate.skipped() && !(predicate.get("value") instanceof Boolean)) known = false;
                }
                dimension.decision(true,known ? Boolean.valueOf(band != null) : null);
                complete &= known;
            } else if (!advanced && target != null) {
                var assignment = s.child(1).child(0);
                if (!assignment.assigned() || !target.equals(assignment.child(0).token())) continue;
                Map<?,?> spec = at(list(model.get("scoreItems")),item);
                var measure = part(root,"dimension","item-" + item,first(spec.get("varLabel"),spec.get("conditionLabel"),
                        spec.get("name"),spec.get("condVar"),"评分项 " + (item+1)));
                if (measure.calls + measure.skip + measure.unknown == 0) ScoreTraceFields.describe(measure.extra, spec, false);
                item++;
                var predicate = s.child(0);
                measure.decision(predicate.get("evaluated"),predicate.get("value"));
                condition(measure,predicate,0,0);
                if (predicate.hit() && assignment.get("value") instanceof Number value) {
                    parts.put(measure,value.doubleValue() - total);
                    total = value.doubleValue();
                } else if (!predicate.skipped() && Boolean.FALSE.equals(predicate.get("value"))) parts.put(measure,0d);
                else complete = false;
            }
        }
        Object recorded = target != null && output instanceof Map<?, ?> map ? map.get(target) : output;
        if (recorded instanceof Number n && Math.abs(n.doubleValue() - total) > 1e-8) complete = false;
        boolean baseOnly = model.containsKey("initialScore") &&
                list(model.get(advanced ? "dimensionGroups" : "scoreItems")).isEmpty();
        if (target == null || !complete || dimension != null || parts.isEmpty() && !baseOnly || !Double.isFinite(total)) {
            root.increment("unverifiedScores");
            return;
        }
        root.scores.add(total);
        parts.forEach((node,value) -> node.scores.add(value));
        for (Node group : groups.values()) {
            group.scores.add(group.children.values().stream().filter(parts::containsKey).mapToDouble(parts::get).sum());
        }
    }

    /** 读取总分累加后的等级判断链，命中首个区间后的档位只计跳过。 */
    private void scoreLevels(Node root, Expr branch, List<?> thresholds) {
        var levels = part(root,"gate","levels","等级判定");
        levels.reach();
        boolean matched = false;
        for (int i = 0; i < thresholds.size(); i++) {
            if (!branch.is("IF")) { levels.unknown++; incomplete = true; return; }
            var range = at(thresholds,i);
            Object label = range.get("result");
            if (range.get("resultOperand") instanceof Map<?,?> operand) {
                label = "LITERAL".equals(operand.get("kind")) ? operand.get("value") : null;
            }
            var band = part(levels,"band","level-" + i,first(label,"等级 " + (i + 1))
                    + " · [" + range.get("min") + ", " + range.get("max") + ")");
            var test = branch.child(0);
            band.decision(test.get("evaluated"),test.get("value"));
            condition(band,test,0,0);
            matched |= test.hit();
            branch = next(branch);
        }
        if (!matched) levels.increment("noHitCalls");
    }

    private static Map<?, ?> at(List<?> items, int pos) {
        return pos < items.size() && items.get(pos) instanceof Map<?, ?> m ? m : Map.of();
    }
}
