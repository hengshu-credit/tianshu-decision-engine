package com.hengshucredit.rule.server.ai;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hengshucredit.rule.model.entity.RuleDefinition;
import com.hengshucredit.rule.model.entity.RuleRevision;
import com.hengshucredit.rule.server.mapper.RuleDefinitionMapper;
import com.hengshucredit.rule.server.mapper.RuleRevisionMapper;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import com.hengshucredit.rule.server.security.ConsoleResourceAccess;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static com.hengshucredit.rule.server.ai.EngineGuide.*;

/** 原生审核仅接收本次操作的只读事实，不传设计内容、测试入参或授权结论。 */
@Component
@RequiredArgsConstructor
class AiRuleFacts {
    private final RuleDefinitionMapper rules;
    private final RuleRevisionMapper revisions;
    private final ConsoleProjectAccess access;
    private final ConsoleResourceAccess resources;

    void attach(ObjectNode preflight, String name, JsonNode args) {
        var facts = read(name, args);
        if (facts.isEmpty()) return;
        JsonNode evidence = JSON.valueToTree(facts);
        preflight.set("ruleFacts", evidence);
        if (evidence.path("projectRuleCodeMatches").asLong() > 0)
            preflight.put("blocked", "项目中已有同编码规则，未新建，请核对规则 ID");
        if ("prepare_initial_design".equals(name) && (evidence.path("revisionCount").asLong() > 0
                || evidence.hasNonNull("publishedVersion")))
            preflight.put("blocked", "规则已有修订或发布版本，不能重复保存首版");
    }

    private Map<String, Object> read(String name, JsonNode args) {
        if ("prepare_rule".equals(name)) {
            long projectId = id(args, "projectId");
            access.requireProject(projectId);
            access.requirePermission("rule:view", projectId);
            String code = args.path("ruleCode").asText();
            // 与业务表使用相同的等值比较，不能用关键词搜索的某一页推断编码不存在。
            long count = rules.selectCount(new QueryWrapper<RuleDefinition>()
                    .eq("project_id", projectId).eq("rule_code", code));
            return Map.of("projectId", String.valueOf(projectId), "ruleCode", code, "projectRuleCodeMatches", count);
        }
        if (!Set.of("prepare_initial_design", "prepare_design", "inspect_rule_check", "prepare_offline").contains(name)
                || optional(args, "ruleId") == null) return Map.of();
        long ruleId = id(args, "ruleId");
        resources.require("RULE", ruleId, "view");
        var rule = rules.selectById(ruleId);
        if (rule == null) throw new ArgumentError("规则不可见或已移除");
        var facts = new LinkedHashMap<String, Object>();
        facts.put("ruleId", String.valueOf(ruleId));
        facts.put("projectId", String.valueOf(rule.getProjectId()));
        facts.put("ruleCode", rule.getRuleCode());
        facts.put("modelType", rule.getModelType());
        facts.put("publishedVersion", rule.getPublishedVersion());
        if ("prepare_initial_design".equals(name)) {
            facts.put("revisionCount", revisions.selectCount(new QueryWrapper<RuleRevision>().eq("definition_id", ruleId)));
        } else if (optional(args, "revisionId") != null) {
            var revision = revisions.selectById(id(args, "revisionId"));
            if (revision == null || !Objects.equals(ruleId, revision.getDefinitionId()))
                throw new ArgumentError("修订不属于目标规则");
            facts.put("revisionId", String.valueOf(revision.getId()));
            facts.put("revisionState", revision.getState());
        }
        return facts;
    }
}
