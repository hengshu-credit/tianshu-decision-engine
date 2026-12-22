package com.hengshucredit.rule.server.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.governance.GovernanceApprovalService;
import com.hengshucredit.rule.server.governance.GovernanceRequestView;
import com.hengshucredit.rule.server.security.ConsoleResourceAccess;
import com.hengshucredit.rule.server.transfer.TransferImportPlanService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.*;

import static com.hengshucredit.rule.server.ai.EngineGuide.*;

/** 只使用迁移服务按当前身份过滤后的回执。先统计全量，再分页，禁止将原包或凭据交给模型。 */
@Component
@RequiredArgsConstructor
class AiTransferEvidence {
    private static final Set<String> ACTIONS = Set.of("CREATE","REUSE","NEW_VERSION","OVERWRITE","OVERWRITE_FIXED");
    private static final Set<String> DELIVERIES = Set.of("DRAFT","SUBMIT","PUBLISH");
    private final TransferImportPlanService plans;
    private final GovernanceApprovalService approvals;
    private final ConsoleResourceAccess resources;

    Map<String,Object> inspect(JsonNode args) {
        Long request = optional(args, "approvalRequestId");
        if (request == null) return describe(plans.detail(id(args,"planId")), args);
        resources.requireGovernancePermission(request, "approval:view");
        return forApproval(approvals.detail(request).request(), args);
    }

    Map<String,Object> forApproval(GovernanceRequestView request, JsonNode args) {
        if (!TransferImportPlanService.TYPE.equals(request.resourceType()))
            throw new ArgumentError("该审批单不是迁移方案");
        String json = request.submittedSnapshotJson();
        if (json == null || json.isBlank()) json = request.draftSnapshotJson();
        var frozen = CanonicalJson.readMap(json);
        long planId = Long.parseLong(String.valueOf(frozen.get("id")));
        var detail = plans.detail(planId);
        if (!request.id().toString().equals(String.valueOf(detail.get("approvalRequestId")))
                || field(frozen,"packageDigest").isBlank() || field(frozen,"reviewDigest").isBlank()
                || !Objects.equals(frozen.get("packageDigest"), detail.get("packageDigest"))
                || !Objects.equals(frozen.get("reviewDigest"), detail.get("reviewDigest")))
            throw new ArgumentError("审批与迁移附件不一致，请重新核对");
        var data = describe(detail, args);
        if (!Boolean.TRUE.equals(data.get("restricted")) && frozen.containsKey("resourceCount")
                && !field(frozen,"resourceCount").equals(String.valueOf(rows(detail.get("resources")).size()))) {
            data.put("reviewable", false);
            data.put("next","审批快照与可见资源数量不一致，请先核实差异，不可代审通过");
        }
        return data;
    }

    private static List<?> rows(Object value) {
        return value instanceof List<?> list ? list : List.of();
    }

    private static Map<?,?> object(Object row) {
        return row instanceof Map<?,?> obj ? obj : Map.of();
    }

    private static String field(Map<?,?> row,String key) {
        return Objects.toString(row.get(key),"");
    }

    private record Key(String member,String key) {}

    private static Map<String,Object> select(Map<?,?> source,String keys) {
        Map<String,Object> copy = new LinkedHashMap<>();
        for (var key : keys.split(" ")) {
            var value = source.get(key);
            if (value instanceof Number || value instanceof Boolean || value instanceof String)
                copy.put(key,value);
        }
        return copy;
    }

    private static Map<String,Object> totals(List<?> planned, List<?> applied) {
        Map<String,Integer> actions = new TreeMap<>(), delivery = new TreeMap<>(), types = new TreeMap<>(),
                members = new TreeMap<>(), states = new TreeMap<>();
        int overwrite = 0, unknown = 0, reusedBuiltIns = 0;
        var cases = new TreeMap<String,Integer>();
        var shared = new LinkedHashMap<String,Set<String>>();
        var projects = new ArrayList<Map<String,Object>>();
        boolean knownCases = true;
        for (var item : planned) {
            var row = object(item);
            var action = field(row,"plannedAction");
            if (action.isEmpty()) action = field(row,"selectedAction");
            if (!ACTIONS.contains(action) || !DELIVERIES.contains(field(row,"delivery"))) unknown++;
            actions.merge(action.isEmpty() ? "UNKNOWN" : action,1,Integer::sum);
            delivery.merge(field(row,"delivery").isEmpty() ? "UNKNOWN" : field(row,"delivery"),1,Integer::sum);
            types.merge(field(row,"resourceType"),1,Integer::sum);
            String member = field(row,"member");
            members.merge(member,1,Integer::sum);
            if ("REUSE".equals(action) && Boolean.TRUE.equals(row.get("builtIn"))) reusedBuiltIns++;
            if ("RULE".equals(row.get("resourceType"))) {
                if (row.get("pageSettingCount") instanceof Number count) cases.merge(member,count.intValue(),Integer::sum);
                else knownCases = false;
            }
            if ("PROJECT".equals(row.get("resourceType")))
                projects.add(select(row,"member resourceCode resourceName destinationCode destinationName targetId plannedAction"));
            if (!member.isEmpty()) shared.computeIfAbsent(field(row,"key"),ignored -> new TreeSet<>()).add(member);
            if (action.startsWith("OVERWRITE") || Boolean.TRUE.equals(row.get("requiresOverwrite"))) overwrite++;
        }
        for (var raw : applied) states.merge(field(object(raw),"status"),1,Integer::sum);
        var duplicates = shared.entrySet().stream().filter(e -> e.getValue().size()>1).toList();
        var summary = new LinkedHashMap<String,Object>();
        summary.put("selected",planned.size());
        summary.put("actions",actions);
        summary.put("delivery",delivery);
        summary.put("types",types);
        summary.put("members",members);
        summary.put("overwrite",overwrite);
        summary.put("unknownChoices",unknown);
        summary.put("actual",states);
        summary.put("reusedBuiltIns",reusedBuiltIns);
        summary.put("plannedRuleCases",knownCases ? cases.values().stream().mapToInt(Integer::intValue).sum() : null);
        if (knownCases) summary.put("ruleCasesByMember",cases);
        summary.put("projects",projects.stream().limit(16).toList());
        summary.put("sharedKeyCount",duplicates.size());
        summary.put("sharedKeyExamples",duplicates.stream().limit(3)
                .map(e -> Map.of("key",e.getKey(),"members",e.getValue())).toList());
        return summary;
    }

    // 普通多项目包的一项公共依赖可能分给多个目标。合集则必须区分同号的成员资源。
    private static boolean complete(List<?> entries, List<?> planned, boolean set) {
        var selected = new HashSet<Key>();
        for (Object item : entries) {
            var row = object(item);
            if (!Boolean.TRUE.equals(row.get("selected"))) continue;
            var key = new Key(set ? field(row,"member") : "",field(row,"key"));
            if (key.key().isBlank() || !selected.add(key)) return false;
        }
        var choices = new HashSet<Key>();
        var matched = new HashSet<Key>();
        for (Object item : planned) {
            var row = object(item);
            var key = new Key(field(row,"member"),field(row,"key"));
            if (field(row,"resourceType").isBlank() || !choices.add(key)) return false;
            matched.add(set ? key : new Key("",key.key()));
        }
        return !selected.isEmpty() && selected.equals(matched);
    }

    static Map<String,Object> describe(Map<String,Object> detail, JsonNode args) {
        String view = args.path("view").asText("SUMMARY").toUpperCase(Locale.ROOT);
        var data = select(detail,"planId approvalRequestId approvalStatus planStatus applied packageKind packageName packageSize packageDigest reviewDigest confirmationDigest skipTestCases");
        var entries = rows(detail.get("packageEntries"));
        var planned = rows(detail.get("resources"));
        data.put("packageCount",entries.size());
        data.put("hiddenEntries",entries.stream().filter(r -> Boolean.TRUE.equals(object(r).get("restricted"))).count());
        boolean restricted = entries.stream().map(AiTransferEvidence::object)
                .anyMatch(item -> Boolean.TRUE.equals(item.get("restricted")) && Boolean.TRUE.equals(item.get("selected")));
        if (restricted || planned.isEmpty()) {
            data.put("restricted", true);
            data.put("reviewable", false);
            data.put("next","目标资料受限或缺失，无法确认覆盖与发布范围，请勿通过");
            return data;
        }
        var execution = object(detail.get("execution"));
        var applied = rows(execution.get("resources"));
        var issues = rows(execution.get("issues"));
        data.put("restricted", false);
        data.put("digestBasis","packageDigest 是 ZIP 文件摘要，confirmationDigest 是提交时复核的预检摘要，reviewDigest 是冻结方案摘要。仅同名字段可比");
        var summary = totals(planned,applied);
        boolean reviewable = Integer.valueOf(0).equals(summary.get("unknownChoices"))
                && complete(entries,planned,"PROJECT_SET".equals(detail.get("packageKind")));
        data.put("reviewable", reviewable);
        data.put("summary",summary);
        data.put("progress",select(object(detail.get("progress")),"percent message"));
        data.put("issueCount",issues.size());
        if (!issues.isEmpty()) data.put("firstIssue",select(object(issues.get(0)),"member key rowId code field message scope version"));
        boolean failed = "APPROVED".equals(detail.get("approvalStatus")) && "FAILED".equals(detail.get("planStatus"));
        if (failed) data.put("failureStamp",detail.get("failureStamp"));
        data.put("next",switch (field(detail,"planStatus")) {
            case "FAILED" -> "先查 ISSUES、external_failures 并修复根因，再按 failureStamp 使用 prepare_resume_import 一次";
            case "APPLIED" -> "已执行完成，按 PLAN 逐项核对实际版本与状态";
            case "READY","STAGED" -> "已批准，异步处理中。只查询进度，不重复提交或恢复";
            case "PENDING" -> "核对成员、覆盖、交付和环境。PLAN 查看选中项，PACKAGE 查看原清单。审批通过不代表执行完成";
            default -> "按原审批状态处理";
        });
        if (!reviewable && "PENDING".equals(detail.get("planStatus")))
            data.put("next","审批选择不明确或与包清单不符，请用 PLAN 与 PACKAGE 核对，不可代审通过");
        if ("SUMMARY".equals(view)) return data;
        List<?> source = switch (view) {
            case "PACKAGE" -> entries;
            case "PLAN" -> planned;
            case "ISSUES" -> issues;
            default -> throw new ArgumentError("view 可选 SUMMARY、PLAN、PACKAGE、ISSUES");
        };
        var results = new HashMap<Key,Map<String,Object>>();
        if ("PLAN".equals(view)) for (var item : applied) {
            var row = object(item);
            results.put(new Key(field(row,"member"),field(row,"sourceKey")),select(row,"targetId businessVersion status"));
        }
        String member=args.path("member").asText(""), type=args.path("resourceType").asText("");
        String keyword=args.path("keyword").asText("").strip().toLowerCase(Locale.ROOT);
        int offset=args.path("offset").asInt(0), limit=Math.min(25,args.path("limit").asInt(15)), total=0, size=0;
        var page = new ArrayList<Map<String,Object>>();
        for (var item : source) {
            var row = object(item);
            if (!member.isBlank() && !member.equals(field(row,"member"))) continue;
            if (!type.isBlank() && !type.equals(field(row,"resourceType"))) continue;
            if (!keyword.isBlank() && List.of("key","resourceName","resourceCode","code","message").stream()
                    .noneMatch(k -> field(row,k).toLowerCase(Locale.ROOT).contains(keyword))) continue;
            if (total++ < offset || page.size() >= limit || size >= 18000) continue;
            if (Boolean.TRUE.equals(row.get("restricted"))) {
                page.add(Map.of("restricted",true));
                continue;
            }
            var visible = select(row,"member key selected resourceType resourceCode resourceName sourceVersion destinationProjectId destinationCode destinationName targetId builtIn plannedAction selectedAction plannedVersion targetVersion delivery requiresOverwrite code field message scope rowId version");
            if ("RULE".equals(row.get("resourceType")) && row.get("pageSettingCount") instanceof Number count)
                visible.put("plannedRuleCases",count);
            var actual = results.get(new Key(field(row,"member"),field(row,"key")));
            if (actual!=null) visible.put("actual",actual);
            page.add(visible);
            size += visible.toString().length();
        }
        data.put("matched",total);
        data.put("offset",offset);
        data.put("nextOffset",offset+page.size()<total ? offset+page.size() : null);
        data.put("rows",page);
        return data;
    }
}
