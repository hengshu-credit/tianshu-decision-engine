package com.hengshucredit.rule.server.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.hengshucredit.rule.model.dto.RuleTestSchemaRequest;
import com.hengshucredit.rule.model.dto.RuleTestExecutionSource;
import com.hengshucredit.rule.model.entity.RuleDataObjectField;
import com.hengshucredit.rule.model.entity.RuleExperimentGroup;
import com.hengshucredit.rule.model.entity.RuleExecutionLog;
import com.hengshucredit.rule.model.entity.RuleRevision;
import com.hengshucredit.rule.model.entity.RuleRuntimeCallLog;
import com.hengshucredit.rule.server.mapper.*;
import com.hengshucredit.rule.server.security.*;
import com.hengshucredit.rule.server.service.*;
import com.hengshucredit.rule.server.ledger.LedgerQueryService;
import com.hengshucredit.rule.server.governance.GovernanceApprovalService;
import static com.hengshucredit.rule.server.ai.EngineGuide.*;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;
import java.util.*;

/** 控制台同源、无状态的 Streamable HTTP MCP，授权查询和操作预检，配置写入由原生接口执行。 */
@RestController
@RequestMapping("/api/rule/ai/mcp")
@RequirePermission(AiController.USE)
@RequiredArgsConstructor
public class AiEngineMcp {
    private final AiFiles files;
    private final ConsoleProjectAccess access;
    private final ConsoleResourceAccess resources;
    private final RuleDefinitionMapper rules;
    private final RuleRevisionMapper revisions;
    private final RuleModelMapper models;
    private final RuleVariableMapper variables;
    private final RuleFunctionMapper functions;
    private final RuleDataObjectMapper objects;
    private final RuleDataObjectFieldMapper fields;
    private final RuleExperimentMapper experiments;
    private final RuleExperimentGroupMapper groups;
    private final RuleProjectMapper projects;
    private final RuleExternalApiConfigMapper apis;
    private final RuleBillingConfigMapper prices;
    private final RuleExecutionLogService logs;
    private final RuleRuntimeCallLogService runtimeCalls;
    private final RuleTestSchemaService schemas;
    private final RuleLineageService lineage;
    private final RuleListService lists;
    private final RuleBillingService billing;
    private final LedgerQueryService ledger;
    private final GovernanceApprovalService governance;
    private final ConsoleOperatorResolver operators;
    private static final List<String> VERSIONS=List.of("2025-11-25","2025-06-18","2025-03-26");

    private List<EngineGuide.Tool> visible() {return EngineGuide.visible(access.current());}

    private static ObjectNode pick(Object bean,String keys) {
        var node=JSON.valueToTree(Objects.requireNonNull(bean));
        var result=JSON.createObjectNode();
        for(String key:keys.split(" "))if(node.has(key))result.set(key,node.get(key));
        return result;
    }
    private static LocalDateTime time(JsonNode args,String field) {
        return LocalDateTime.parse(args.path(field).asText().replace(' ','T'));
    }
    private RuleRevision revision(long id,long revision) {
        var row=Objects.requireNonNull(revisions.selectById(revision));
        if (!Objects.equals(id,row.getDefinitionId()))throw new IllegalArgumentException();
        return row;
    }
    private Object schema(long id,Long rev,Long project) {
        resources.require("RULE",id,"view");
        if(project!=null)access.requirePermission("rule:view",project);
        var request=new RuleTestSchemaRequest();
        request.setTargetType("RULE");request.setTargetId(id);request.setProjectId(project);
        var source=new RuleTestExecutionSource();
        if(rev!=null) {
            var row=revision(id,rev);
            source.setSourceType("REVISION");
            source.setSourceId(rev.toString());
            if("DRAFT".equals(row.getState()))source.setLockVersion(String.valueOf(row.getLockVersion()));
        }else source.setSourceType("LATEST");
        request.setExecutionSource(source);
        var data=schemas.build(request);
        return pick(data,"executionIdentity diagnostics inputs outputs sampleParams generatedExamples savedDefault runtimeNodes");
    }

    private Long requiredProject(JsonNode args, String permission) {
        long project = id(args, "projectId");
        access.requireProject(project);
        access.requirePermission(permission, project);
        return project;
    }

    private LocalDateTime optionalTime(JsonNode args, String field) {
        return args.path(field).asText("").isBlank() ? null : time(args, field);
    }

    private int limit(JsonNode args) {
        return Math.min(500, Math.max(1, args.path("limit").asInt(100)));
    }

    private ObjectNode runtimeSummary(RuleRuntimeCallLog log) {
        return pick(log, "id callId traceId rootTraceId ruleTraceId requestId projectId targetRefId targetCode targetName moduleType actionType executionStatus success requestSuccess found providerRequest cacheStatus attemptNo responseStatus errorType errorMessage costTimeMs createTime");
    }

    private ObjectNode executionSummary(RuleExecutionLog log) {
        return pick(log, "id createTime traceId rootRuleId executionProjectId ruleCode ruleVersion revisionId attemptNo modelType source success executeTimeMs errorMessage traceAvailable");
    }

    private List<RuleRuntimeCallLog> orderRuntimeLogs(String key, Long project, LocalDateTime start, LocalDateTime end, int max) {
        var query = new LambdaQueryWrapper<RuleRuntimeCallLog>()
                .eq(RuleRuntimeCallLog::getActorUserId, files.owner())
                .eq(RuleRuntimeCallLog::getProjectId, project)
                .and(w -> w.eq(RuleRuntimeCallLog::getRequestId, key)
                        .or().eq(RuleRuntimeCallLog::getCallId, key)
                        .or().eq(RuleRuntimeCallLog::getRootTraceId, key)
                        .or().eq(RuleRuntimeCallLog::getRuleTraceId, key)
                        .or().eq(RuleRuntimeCallLog::getTraceId, key));
        if (start != null) query.ge(RuleRuntimeCallLog::getCreateTime, start);
        if (end != null) query.le(RuleRuntimeCallLog::getCreateTime, end);
        query.orderByAsc(RuleRuntimeCallLog::getCreateTime, RuleRuntimeCallLog::getId).last("LIMIT " + max);
        return runtimeCalls.list(query);
    }

    private Map<String, Object> findOrder(JsonNode args) {
        Long project = requiredProject(args, "log:view");
        String orderId = args.path("orderId").asText("").trim();
        String traceId = args.path("traceId").asText("").trim();
        if (orderId.isEmpty() && traceId.isEmpty()) throw new IllegalArgumentException("orderId 或 traceId 至少填写一个");
        LocalDateTime start = optionalTime(args, "startTime");
        LocalDateTime end = optionalTime(args, "endTime");
        int max = limit(args);
        String key = orderId.isEmpty() ? traceId : orderId;
        List<RuleRuntimeCallLog> calls = orderRuntimeLogs(key, project, start, end, max);
        LinkedHashSet<String> traces = new LinkedHashSet<>();
        if (!traceId.isEmpty()) traces.add(traceId);
        calls.stream().map(RuleRuntimeCallLog::getRootTraceId).filter(Objects::nonNull).forEach(traces::add);
        List<Map<String, Object>> executions = new ArrayList<>();
        for (String trace : traces) {
            var page = logs.pageList(1, Math.min(100, max), null, null, null, null, null, trace,
                    null, null, null, start, end, null, project, true, files.owner());
            page.getRecords().stream().filter(row -> Objects.equals(row.getActorUserId(), files.owner()))
                    .map(this::executionSummary)
                    .map(node -> JSON.convertValue(node,
                            new com.fasterxml.jackson.core.type.TypeReference<LinkedHashMap<String, Object>>() {}))
                    .forEach(executions::add);
        }
        return Map.of("key", key, "matchedBy", orderId.isEmpty() ? "traceId" : "requestId/callId/rootTraceId",
                "runtimeCalls", calls.stream().map(this::runtimeSummary).toList(),
                "executions", executions, "count", calls.size() + executions.size());
    }

    private Map<String, Object> orderTimeline(JsonNode args) {
        Map<String, Object> found = findOrder(args);
        var timeline = new ArrayList<Map<String, Object>>();
        ((List<?>) found.get("runtimeCalls")).forEach(value -> {
            var item = JSON.convertValue(value, new com.fasterxml.jackson.core.type.TypeReference<LinkedHashMap<String, Object>>() {});
            item.put("kind", "RUNTIME_CALL");
            timeline.add(item);
        });
        ((List<?>) found.get("executions")).forEach(value -> {
            var item = JSON.convertValue(value, new com.fasterxml.jackson.core.type.TypeReference<LinkedHashMap<String, Object>>() {});
            item.put("kind", "EXECUTION");
            timeline.add(item);
        });
        timeline.sort(Comparator.comparing(item -> String.valueOf(item.get("createTime"))));
        return Map.of("key", found.get("key"), "matchedBy", found.get("matchedBy"),
                "timeline", timeline, "count", timeline.size());
    }

    private Map<String, Object> executionFunnel(JsonNode args) {
        Long project = requiredProject(args, "log:view");
        int max = limit(args);
        LocalDateTime start = optionalTime(args, "startTime");
        LocalDateTime end = optionalTime(args, "endTime");
        String ruleCode = args.path("ruleCode").asText("").trim();
        String modelType = args.path("modelType").asText("").trim();
        String source = args.path("source").asText("").trim();
        var page = logs.pageList(1, max, modelType.isEmpty() ? null : modelType, source.isEmpty() ? null : source,
                null, null, ruleCode.isEmpty() ? null : ruleCode, null, null, null, null, start, end, null, project,
                false, files.owner());
        var records = page.getRecords().stream().filter(row -> Objects.equals(row.getActorUserId(), files.owner())).toList();
        long success = records.stream().filter(row -> Integer.valueOf(1).equals(row.getSuccess())).count();
        long failed = records.stream().filter(row -> Integer.valueOf(0).equals(row.getSuccess())).count();
        double average = records.stream().map(RuleExecutionLog::getExecuteTimeMs).filter(Objects::nonNull)
                .mapToLong(Long::longValue).average().orElse(0D);
        Map<String, Long> byRule = records.stream().collect(java.util.stream.Collectors.groupingBy(
                row -> row.getRuleCode() == null ? "" : row.getRuleCode(), LinkedHashMap::new, java.util.stream.Collectors.counting()));
        Map<String, Long> byResult = records.stream().collect(java.util.stream.Collectors.groupingBy(
                row -> Integer.valueOf(1).equals(row.getSuccess()) ? "SUCCESS" : Integer.valueOf(0).equals(row.getSuccess()) ? "FAILED" : "UNKNOWN",
                LinkedHashMap::new, java.util.stream.Collectors.counting()));
        return Map.of("matchedTotal", page.getTotal(), "sampled", records.size(), "success", success, "failed", failed,
                "successRate", records.isEmpty() ? 0D : (double) success / records.size(), "avgExecuteTimeMs", average,
                "byResult", byResult, "byRule", byRule,
                "records", records.stream().limit(Math.min(100, max)).map(this::executionSummary).toList());
    }

    private Map<String, Object> externalApiHealth(JsonNode args) {
        Long project = requiredProject(args, "datasource:view");
        Long target = optional(args, "targetRefId");
        LocalDateTime start = optionalTime(args, "startTime");
        LocalDateTime end = optionalTime(args, "endTime");
        return runtimeCalls.externalApiStats(project, target, start, end, files.owner());
    }

    private Object inspect(EngineGuide.Tool tool,JsonNode args) {
        String name=tool.name();
        var project=!"read".equals(tool.mode()) && "0".equals(args.path("projectId").asText()) ? null : optional(args,"projectId");
        if(!"read".equals(tool.mode())) {
            // 这里仅出具受限操作描述。执行由控制台按会话授权模式调用原生 API。
            if(project!=null)access.requireProject(project);
            return Map.of("operation",name,"mode",tool.mode(),"arguments",args,"executed",false,
                    "next","由天枢控制台按授权模式复核参数、目标权限及当前版本后执行");
        }
        switch(name) {
            case "approval_pending": {
                access.requireProject(project);
                access.requirePermission("approval:view",project);
                var query=new com.hengshucredit.rule.model.dto.GovernanceApprovalQuery();
                query.setTaskScope("PENDING");
                query.setProjectId(project);
                query.setPageNum(Math.max(1,args.path("page").asInt(1)));
                query.setPageSize(20);
                var page=governance.page(query,operators.resolve());
                return Map.of("total",page.getTotal(),"requests",page.getRecords().stream()
                        .map(r->pick(r,"id requestNo projectId resourceType resourceId action status applicant submitTime changeSummary publishMode")).toList());
            }
            case "tianshu_status": return Map.of("service","天枢 MCP","tools",visible().stream().map(EngineGuide.Tool::name).toList());
            case "skill_guide": return EngineGuide.BOOK.skills().stream()
                    .filter(s->s.id().equals(args.path("skill").asText())).findFirst().orElseThrow();
            case "permission_catalog": {
                if(project!=null)access.requireProject(project);
                var scope=access.current();
                var module=args.path("module").asText("");
                return ConsolePermissionCodes.catalog().stream().filter(p->module.isEmpty() || p.code().startsWith(module+":"))
                        .map(p->Map.of("code",p.code(),"name",p.name(),"module",p.group(),"risk",risk(p.code()),
                                "allowed",project==null?scope.globalCan(p.code()):scope.can(p.code(),project))).toList();
            }
            case "resource_find": {
                if(project!=null)access.requirePermission("lineage:view",project);
                var page=lineage.pageOptions(args.path("nodeType").asText(),args.path("keyword").asText(""),project,1,20);
                return Map.of("total",page.getTotal(),"candidates",page.getRecords());
            }
            case "resource_lineage": return lineage.graph(args.path("nodeType").asText(),id(args,"nodeId"),
                    args.path("direction").asText("ALL"),Math.min(5,Math.max(1,args.path("depth").asInt(2))));
            case "rule_schema": return schema(id(args,"ruleId"),optional(args,"revisionId"),project);
            case "rule_revision": {
                long rule=id(args,"ruleId");
                resources.require("RULE",rule,"view");
                return pick(revision(rule,id(args,"revisionId")),"id definitionId state revisionNo lockVersion modelJson contentDigest");
            }
            case "ledger_timeline": {
                var event=optional(args,"eventId");
                if(project!=null)access.requirePermission("ledger:view",project);
                var filter=new LedgerQueryService.Filter(null,project,event==null?List.of():List.of(event),null,
                        args.path("keyword").asText(""),null,null);
                var page=ledger.timeline(filter,Math.max(1,args.path("page").asInt(1)),20);
                return Map.of("total",page.getTotal(),"records",page.getRecords(),"order",event==null?"活动时间倒序":"事件时间线正序");
            }
            case "billing_trace": {
                access.requireProject(project);access.requirePermission("billing:view",project);
                return billing.recordsByTrace(args.get("traceId").asText(),project,Math.max(1,args.path("page").asInt(1)));
            }
            case "execution_find": {
                access.requireProject(project);access.requirePermission("log:view",project);
                var page=logs.pageList(1,20,null,null,null,null,null,args.get("traceId").asText(),
                        null,null,null,null,null,null,project,true,files.owner());
                return page.getRecords().stream().filter(log->Objects.equals(project,log.getExecutionProjectId())
                        && Objects.equals(log.getActorUserId(),files.owner()))
                        .map(log->pick(log,"id createTime traceId rootRuleId ruleVersion revisionId success executeTimeMs traceAvailable attemptNo")).toList();
            }
            case "order_find": return findOrder(args);
            case "order_timeline": return orderTimeline(args);
            case "execution_funnel": return executionFunnel(args);
            case "external_api_health": return externalApiHealth(args);
            case "list_match": {
                long listId=id(args,"listId");
                resources.require("LIST_LIBRARY",listId,"view");
                var types=new ArrayList<String>();
                args.path("itemTypes").forEach(t->types.add(t.asText()));
                LocalDateTime at=args.path("matchTime").asText("").isBlank()?LocalDateTime.now():time(args,"matchTime");
                String mode=args.path("matchMode").asText("IN_LIST");
                boolean hit=lists.matchAt(listId,args.path("content").asText(),types,mode,at);
                return Map.of("listId",String.valueOf(listId),"mode",mode,"matched",hit,"matchTime",at.toString(),
                        "basis","按当前库记录与指定时刻校验，不还原已删除或已更新的历史记录");
            }
            default: break;
        }
        long id=id(args,"id");
        switch(name) {
            case "rule_summary","release_review" -> {
                resources.require("RULE",id,"view");
                var rule=Objects.requireNonNull(rules.selectById(id));
                var data=pick(rule,"id projectId modelType currentVersion publishedVersion scope status description");
                data.put("name",rule.getRuleName()).put("type",rule.getModelType());
                if(name.equals("release_review")) data.put("versionDiffers",!Objects.equals(rule.getCurrentVersion(),rule.getPublishedVersion()))
                        .put("review","还需核查依赖、固定用例回归与审批状态");
                return data;
            }
            case "model_summary" -> {
                resources.require("MODEL",id,"view");
                var model=Objects.requireNonNull(models.selectById(id));
                var data=pick(model,"id projectId scope status modelVersion publishedVersion inputSchemaJson outputSchemaJson executionTimeoutMs");
                return data.put("name",model.getModelName()).put("format",model.getModelFormat()).put("type",model.getModelType());
            }
            case "project_info" -> {
                resources.require("PROJECT",id,"view");
                return pick(projects.selectById(id),"id projectCode projectName description status");
            }
            case "variable_info" -> {
                resources.require("VARIABLE",id,"view");
                return pick(variables.selectById(id),"id projectId scope varCode varLabel varType varSource systemConstant mockRuleId recordResult defaultValue exampleMode sourceConfig valueRange status");
            }
            case "object_info" -> {
                resources.require("DATA_OBJECT",id,"view");
                var item=pick(objects.selectById(id),"id projectId scope objectCode objectLabel objectType lazyLoadReferences status");
                var rows=fields.selectList(new QueryWrapper<RuleDataObjectField>().eq("object_id",id).orderByAsc("sort_order","id").last("LIMIT 100"));
                item.set("fields",JSON.valueToTree(rows.stream().map(f->pick(f,"id parentFieldId varCode varLabel varType refObjectId refVariableId lazyReference mockRuleId")).toList()));
                return item;
            }
            case "function_info" -> {
                resources.require("FUNCTION",id,"view");
                return pick(functions.selectById(id),"id projectId funcCode funcName paramsJson returnType implType builtIn status description");
            }
            case "api_info" -> {
                resources.require("EXTERNAL_API",id,"view");
                return pick(apis.selectById(id),"id datasourceId apiName requestMethod requestMode requestObjectId responseObjectId timeoutMs retryCount retryNonIdempotent responseCacheSeconds circuitBreakerEnabled exceptionStrategy asyncResultMode billingSuppressed unitPrice status");
            }
            case "experiment_info" -> {
                resources.require("EXPERIMENT",id,"view");
                var item=pick(experiments.selectById(id),"id projectId experimentName routingMode routingErrorPolicy testRoutingMode testExclusive status");
                var rows=groups.selectList(new QueryWrapper<RuleExperimentGroup>().eq("experiment_id",id).orderByAsc("sort_order","id"));
                item.set("groups",JSON.valueToTree(rows.stream().map(g->pick(g,"id groupName groupType ruleId versionMode versionBindingId trafficRatio invokeExternalSource status")).toList()));
                return item;
            }
            case "list_info" -> {
                resources.require("LIST_LIBRARY",id,"view");
                return pick(lists.getById(id),"id projectId scope listCode listName listType status description");
            }
            case "billing_info" -> {
                resources.require("BILLING_CONFIG",id,"view");
                return pick(prices.selectById(id),"id projectId scope billingName billingTarget targetRefId chargeType unitPrice currency effectiveTime expireTime status");
            }
            case "approval_diff" -> {
                resources.requireGovernancePermission(id,"approval:view");
                var detail=governance.detail(id);
                return Map.of("request",pick(detail.request(),"id resourceType resourceId projectId action status changeSummary"),
                        "diff",detail.diff(),"dependencies",detail.dependencies(),"protectedFieldsChanged",detail.credentialChanged(),
                        "events",detail.events());
            }
            case "execution_summary","execution_trace" -> {
                var log=Objects.requireNonNull(logs.detail(id,time(args,"createTime")));
                Long owner=Objects.requireNonNull(log.getExecutionProjectId());
                access.requireProject(owner);
                access.requirePermission("log:view",owner);
                if(!Objects.equals(log.getActorUserId(),files.owner()))throw new IllegalArgumentException();
                var data=pick(log,"id rootRuleId traceId ruleVersion revisionId success executeTimeMs traceAvailable attemptNo source");
                if(name.equals("execution_trace")){
                    data.put("error",log.getErrorMessage());
                    data.set("analysis",JSON.valueToTree(EngineEvidence.trace(log.getTraceInfo(),args.path("offset").asInt(),args.path("limit").asInt(50))));
                    data.put("output",log.getOutputResult());
                    data.put("input",log.getInputParams());
                }
                return data;
            }
            default -> throw new IllegalArgumentException();
        }
    }
    static String risk(String code) {
        if(code.matches(".*(credential|secret|password|token|role-assign|native|overwrite|export|download|cross-record|approve|unblock|manage|deploy|fund|send|sftp-accounts|ai-use).*"))return "高风险";
        if(code.endsWith(":view") && !code.matches("(log|account|billing|system|role|ledger|transfer|approval):.*"))return "常规查看";
        return "敏感读取或变更";
    }
    private JsonNode run(String name,JsonNode args) {
        var tool=visible().stream().filter(t->t.name().equals(name)).findFirst().orElseThrow();
        tool.validate(args);
        var data=inspect(tool,args);
        JsonNode safe="read".equals(tool.mode())?EngineEvidence.clean(data):JSON.valueToTree(data);
        if(safe.toString().length()>61000)throw new IllegalArgumentException();
        return safe.isObject()?safe:JSON.createObjectNode().set("items",safe);
    }

    /** 供同一账户的官方 Harness 原生工具桥接使用，仍复用 MCP 的目录、权限和结果清理。 */
    public JsonNode bridge(String name, JsonNode args, long userId) {
        return access.withUser(userId, () -> {
            files.owner();
            return run(name, args == null ? JSON.createObjectNode() : args);
        });
    }

    /** 返回当前账户可见的天枢工具目录，供官方 Harness 先发现能力和参数。 */
    public List<Map<String, Object>> bridgeCatalog(long userId) {
        return access.withUser(userId, () -> {
            files.owner();
            return visible().stream().map(EngineGuide.Tool::schema).toList();
        });
    }
    @PostMapping(consumes="application/json")
    public ResponseEntity<?> rpc(@RequestBody JsonNode packet,HttpServletRequest request) {
        files.owner();
        String origin=request.getHeader("Origin");
        if(origin!=null && !origin.equalsIgnoreCase("https://"+request.getHeader("Host"))
                && !origin.equalsIgnoreCase("http://"+request.getHeader("Host"))) return ResponseEntity.status(403).build();
        var result=JSON.createObjectNode().put("jsonrpc","2.0");
        result.set("id",packet.path("id"));
        String method=packet.path("method").asText();
        var params=packet.path("params");
        if(!"2.0".equals(packet.path("jsonrpc").asText()) || method.isBlank()) return ResponseEntity.badRequest().build();
        if(!packet.has("id") && method.startsWith("notifications/")) return ResponseEntity.accepted().build();
        if(!packet.path("id").isTextual() && !packet.path("id").isIntegralNumber()) return ResponseEntity.badRequest().build();
        try {
            switch(method) {
                case "initialize" -> {
                    String version=params.path("protocolVersion").asText();
                    result.set("result",JSON.valueToTree(Map.of("protocolVersion",VERSIONS.contains(version)?version:VERSIONS.get(0),
                            "capabilities",Map.of("tools",Map.of("listChanged",false)),
                            "serverInfo",Map.of("name","tianshu","version","1.0.0"))));
                }
                case "ping" -> result.putObject("result");
                case "tools/list" -> result.set("result",JSON.valueToTree(Map.of("tools",visible().stream().map(Tool::schema).toList())));
                case "tools/call" -> {
                    var data=run(params.path("name").asText(),params.has("arguments")?params.get("arguments"):JSON.createObjectNode());
                    result.set("result",JSON.valueToTree(Map.of("structuredContent",data,
                            "content",List.of(Map.of("type","text","text",data.toString())))));
                }
                default -> result.putObject("error").put("code",-32601).put("message","不支持该方法");
            }
        } catch(RuntimeException denied) {
            result.putObject("error").put("code",-32602).put("message","对象不存在、无权限或参数不符合要求");
        }
        return ResponseEntity.ok().header("Cache-Control","no-store").body(result);
    }
}
