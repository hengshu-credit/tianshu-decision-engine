package com.hengshucredit.rule.server.service;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.hengshucredit.rule.model.entity.RuleDefinition;
import com.hengshucredit.rule.model.entity.RuleDefinitionContent;
import com.hengshucredit.rule.server.mapper.RuleDefinitionContentMapper;
import com.hengshucredit.rule.server.mapper.RuleDefinitionMapper;
import org.springframework.stereotype.Service;

import jakarta.annotation.Resource;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 检查规则间调用关系是否形成循环。以当前定义为起点，待校验模型可能包含尚未保存的修改。 */
@Service
public class RuleCallCycleService {

    private static final Pattern SCRIPT_RULE_CALL_PATTERN =
            Pattern.compile("executeRule(?:Field)?\\s*\\(\\s*['\"]([^'\"]+)['\"]");

    @Resource
    private RuleDefinitionMapper definitionMapper;

    @Resource
    private RuleDefinitionContentMapper contentMapper;
    @Resource private RulePublicationValidator publicationValidator;

    /**
     * 将尚未保存的模型代入当前规则，检查从该定义出发能否沿调用关系回到自身。
     *
     * @param definitionId 规则定义主键
     * @param pendingModelJson 本次编辑的规则设计内容
     * @return 环路诊断，未发现循环时为空
     */
    public String validateNoCycle(Long definitionId, String pendingModelJson) {
        if (definitionId == null) {
            return null;
        }
        if (publicationValidator != null && pendingModelJson != null) return publicationValidator.previewCycle(definitionId, pendingModelJson);
        RuleDefinition current = definitionMapper.selectById(definitionId);
        if (current == null) {
            return null;
        }
        List<RuleDefinition> definitions = definitionMapper.selectList(new LambdaQueryWrapper<RuleDefinition>());
        if (definitions == null || definitions.isEmpty()) {
            return null;
        }
        Map<Long, RuleDefinition> definitionById = new LinkedHashMap<>();
        Map<String, List<RuleDefinition>> definitionsByCode = new HashMap<>();
        for (RuleDefinition definition : definitions) {
            if (definition == null || definition.getId() == null) {
                continue;
            }
            definitionById.put(definition.getId(), definition);
            if (hasText(definition.getRuleCode())) {
                definitionsByCode.computeIfAbsent(definition.getRuleCode(), key -> new ArrayList<>()).add(definition);
            }
        }

        Map<Long, String> modelJsonById = loadModelJsonByDefinitionId();
        if (pendingModelJson != null) {
            modelJsonById.put(definitionId, pendingModelJson);
        }

        Map<Long, Set<Long>> graph = new LinkedHashMap<>();
        for (RuleDefinition definition : definitions) {
            if (definition == null || definition.getId() == null) {
                continue;
            }
            Set<Long> targets = new LinkedHashSet<>();
            List<RuleCallRef> refs = collectRuleCallRefs(modelJsonById.get(definition.getId()));
            for (RuleCallRef ref : refs) {
                Long targetId = ref.ruleId;
                if (targetId == null && hasText(ref.ruleCode)) {
                    targetId = resolveRuleIdByCode(ref.ruleCode, definition, definitionsByCode);
                }
                if (targetId == null || !definitionById.containsKey(targetId)) {
                    if (Objects.equals(definition.getId(), definitionId)) {
                        return "调用规则不存在: " + ref.displayName();
                    }
                    continue;
                }
                targets.add(targetId);
            }
            graph.put(definition.getId(), targets);
        }

        List<Long> cycle = findCycle(definitionId, graph);
        if (cycle == null || cycle.isEmpty()) {
            return null;
        }
        return "规则调用存在环路: " + formatCycle(cycle, definitionById);
    }

    /**
     * 从结构化模型及其脚本提取规则调用目标并去重。
     *
     * @param modelJson 待解析的规则模型 JSON 原文
     * @return 按发现顺序保留的调用引用
     */
    static List<RuleCallRef> collectRuleCallRefs(String modelJson) {
        if (!hasText(modelJson)) {
            return Collections.emptyList();
        }
        try {
            Object parsed = JSON.parse(modelJson);
            LinkedHashSet<RuleCallRef> refs = new LinkedHashSet<>();
            collectRuleCallRefs(parsed, refs);
            return new ArrayList<>(refs);
        } catch (Exception e) {
            return Collections.emptyList();
        }
    }

    /**
     * 批量读取工作区模型以建立规则调用图。
     *
     * @return 以规则定义主键索引的模型 JSON
     */
    private Map<Long, String> loadModelJsonByDefinitionId() {
        Map<Long, String> result = new HashMap<>();
        List<RuleDefinitionContent> contents = contentMapper.selectList(new LambdaQueryWrapper<RuleDefinitionContent>());
        if (contents == null) {
            return result;
        }
        for (RuleDefinitionContent content : contents) {
            if (content != null && content.getDefinitionId() != null) {
                result.put(content.getDefinitionId(), content.getModelJson());
            }
        }
        return result;
    }

    /**
     * 递归检查对象、数组和脚本并收集引用，保留可用主键及原始编码。
     *
     * @param value 正在检查的模型结构或引用文本
     * @param refs 接收已发现引用的集合
     */
    private static void collectRuleCallRefs(Object value, Set<RuleCallRef> refs) {
        if (value instanceof JSONObject) {
            JSONObject obj = (JSONObject) value;
            if ("rule-call".equals(obj.getString("type"))) {
                Long ruleId = obj.containsKey("ruleId") ? obj.getLong("ruleId") : null;
                String ruleCode = trimToNull(obj.getString("ruleCode"));
                if (ruleId != null || ruleCode != null) {
                    refs.add(new RuleCallRef(ruleId, ruleCode));
                }
            }
            for (Object child : obj.values()) {
                collectRuleCallRefs(child, refs);
            }
            return;
        }
        if (value instanceof JSONArray) {
            JSONArray array = (JSONArray) value;
            for (int i = 0; i < array.size(); i++) {
                collectRuleCallRefs(array.get(i), refs);
            }
            return;
        }
        if (value instanceof String) {
            Matcher matcher = SCRIPT_RULE_CALL_PATTERN.matcher((String) value);
            while (matcher.find()) {
                refs.add(new RuleCallRef(null, matcher.group(1)));
            }
        }
    }

    /**
     * 初始化深度优先搜索所需的访问集合和路径栈。
     *
     * @param start 当前待检查的规则主键
     * @param graph 规则主键到直接调用目标主键的邻接表
     * @return 形成循环的规则主键路径，没有环路时为空
     */
    private static List<Long> findCycle(Long start, Map<Long, Set<Long>> graph) {
        Set<Long> visiting = new HashSet<>();
        Set<Long> visited = new HashSet<>();
        List<Long> stack = new ArrayList<>();
        return dfs(start, graph, visiting, visited, stack);
    }

    /**
     * 为旧式编码调用在来源项目和可用全局候选中解析唯一目标，遇歧义时不任意选择。
     *
     * @param ruleCode 规则原始编码
     * @param source 发起调用的规则定义
     * @param definitionsByCode 按编码汇集的候选定义
     * @return 可定位的规则主键，无法确认时为空
     */
    private static Long resolveRuleIdByCode(String ruleCode, RuleDefinition source,
                                            Map<String, List<RuleDefinition>> definitionsByCode) {
        List<RuleDefinition> candidates = definitionsByCode.get(ruleCode);
        if (candidates == null || candidates.isEmpty()) {
            return null;
        }
        Long sourceProjectId = normalizeProjectId(source == null ? null : source.getProjectId());
        for (RuleDefinition candidate : candidates) {
            if (Objects.equals(normalizeProjectId(candidate.getProjectId()), sourceProjectId)) {
                return candidate.getId();
            }
        }
        if (sourceProjectId != null) {
            for (RuleDefinition candidate : candidates) {
                if (normalizeProjectId(candidate.getProjectId()) == null) {
                    return candidate.getId();
                }
            }
        }
        return candidates.size() == 1 ? candidates.get(0).getId() : null;
    }

    /**
     * 将未指定或非正项目主键归到统一的全局表示。
     *
     * @param projectId 当前业务所属项目主键
     * @return 正数项目主键或 null
     */
    private static Long normalizeProjectId(Long projectId) {
        return projectId == null || projectId <= 0 ? null : projectId;
    }

    /**
     * 沿调用图深度优先遍历，命中当前路径上的节点时截取闭合环路。
     *
     * @param node 当前访问的规则主键
     * @param graph 规则主键到直接调用目标主键的邻接表
     * @param visiting 当前递归路径上的标识，用于检查循环
     * @param visited 已处理的节点集合，用于避免重复遍历
     * @param stack 当前路径的有序主键栈
     * @return 发现的环路主键序列，无环时为空
     */
    private static List<Long> dfs(Long node, Map<Long, Set<Long>> graph,
                                  Set<Long> visiting, Set<Long> visited, List<Long> stack) {
        if (visited.contains(node)) {
            return null;
        }
        if (visiting.contains(node)) {
            int index = stack.indexOf(node);
            if (index < 0) {
                index = 0;
            }
            List<Long> cycle = new ArrayList<>(stack.subList(index, stack.size()));
            cycle.add(node);
            return cycle;
        }
        visiting.add(node);
        stack.add(node);
        for (Long next : graph.getOrDefault(node, Collections.emptySet())) {
            List<Long> cycle = dfs(next, graph, visiting, visited, stack);
            if (cycle != null) {
                return cycle;
            }
        }
        stack.remove(stack.size() - 1);
        visiting.remove(node);
        visited.add(node);
        return null;
    }

    /**
     * 将环路中的定义主键替换为可读规则信息并按调用方向连接。
     *
     * @param cycle 环路上的规则主键序列
     * @param definitionById 按定义主键索引的规则元信息
     * @return 控制台展示的循环调用路径
     */
    private static String formatCycle(List<Long> cycle, Map<Long, RuleDefinition> definitionById) {
        List<String> names = new ArrayList<>();
        for (Long id : cycle) {
            RuleDefinition definition = definitionById.get(id);
            if (definition == null) {
                names.add(String.valueOf(id));
                continue;
            }
            String name = hasText(definition.getRuleName()) ? definition.getRuleName() : definition.getRuleCode();
            String code = hasText(definition.getRuleCode()) ? definition.getRuleCode() : String.valueOf(id);
            names.add(name + "(" + code + ")");
        }
        return String.join(" -> ", names);
    }

    /**
     * 检查引用文本是否有效。
     *
     * @param value 正在检查的模型结构或引用文本
     * @return 去除首尾空白后非空时为 true
     */
    private static boolean hasText(String value) {
        return value != null && !value.trim().isEmpty();
    }

    /**
     * 清理旧调用标识两端的空白。
     *
     * @param value 正在检查的模型结构或引用文本
     * @return 去除空白的文本，空串返回 null
     */
    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /** 从模型取得的一次规则调用引用，保留稳定主键和兼容旧脚本的原始编码。 */
    static class RuleCallRef {
        private final Long ruleId;
        private final String ruleCode;

        /**
         * 记录调用目标，空白编码按未提供处理。
         *
         * @param ruleId 规则定义主键
         * @param ruleCode 规则原始编码
         */
        RuleCallRef(Long ruleId, String ruleCode) {
            this.ruleId = ruleId;
            this.ruleCode = trimToNull(ruleCode);
        }

        /**
         * 为缺失或循环引用的诊断选择展示文字。
         *
         * @return 优先使用规则编码，缺失时用主键文本
         */
        String displayName() {
            return ruleCode != null ? ruleCode : String.valueOf(ruleId);
        }

        /**
         * 读取模型声明的稳定目标。
         *
         * @return 调用目标主键，可为空
         */
        Long getRuleId() {
            return ruleId;
        }

        /**
         * 读取旧版调用使用的标识。
         *
         * @return 原规则编码，未提供时为空
         */
        String getRuleCode() {
            return ruleCode;
        }

        /**
         * 比较引用的目标主键和编码，允许集合去重。
         *
         * @param obj 另一条候选引用
         * @return 两项引用内容相同时为 true
         */
        @Override
        public boolean equals(Object obj) {
            if (this == obj) return true;
            if (!(obj instanceof RuleCallRef)) return false;
            RuleCallRef other = (RuleCallRef) obj;
            return Objects.equals(ruleId, other.ruleId) && Objects.equals(ruleCode, other.ruleCode);
        }

        /**
         * 为调用引用生成与相等性判断一致的散列值。
         *
         * @return 由主键与编码组合的哈希值
         */
        @Override
        public int hashCode() {
            return Objects.hash(ruleId, ruleCode);
        }
    }
}
