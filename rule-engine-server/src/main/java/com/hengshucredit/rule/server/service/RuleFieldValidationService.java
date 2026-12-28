package com.hengshucredit.rule.server.service;

import com.alibaba.fastjson.JSON;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hengshucredit.rule.model.dto.SdkInputField;
import com.hengshucredit.rule.model.entity.RuleDefinitionInputField;
import com.hengshucredit.rule.model.entity.RuleFieldValidation;
import com.hengshucredit.rule.model.entity.RuleProject;
import com.hengshucredit.rule.server.mapper.RuleDefinitionInputFieldMapper;
import com.hengshucredit.rule.server.mapper.RuleFieldValidationMapper;
import com.hengshucredit.rule.server.mapper.RuleProjectMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import jakarta.annotation.Resource;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** 维护可复用的字段校验规则，在绑定输入值后检查字段约束并定位违反约束的字段。 */
@Service
public class RuleFieldValidationService extends ServiceImpl<RuleFieldValidationMapper, RuleFieldValidation> {

    public static final String SCOPE_GLOBAL = "GLOBAL";
    public static final String SCOPE_PROJECT = "PROJECT";
    private static final Set<String> VALIDATION_TYPES = new LinkedHashSet<>(java.util.Arrays.asList(
            "REQUIRED", "REGEX", "MIN_VALUE", "MAX_VALUE", "MIN_LENGTH", "MAX_LENGTH", "IN", "NOT_IN"));

    @Resource
    private RuleDefinitionInputFieldMapper inputFieldMapper;

    @Resource
    private RuleProjectMapper projectMapper;

    @Resource
    private FieldValidationEvaluator evaluator;
    @Resource @org.springframework.context.annotation.Lazy private ResourceVersionService resourceVersions;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private FieldValidationReferenceScanner referenceScanner;

    /**
     * 按项目、类型、作用域和关键词筛选校验器，补充所属项目和内置身份。
     *
     * @param pageNum 页码，从 1 开始
     * @param pageSize 每页记录条数
     * @param projectId 当前业务所属项目主键
     * @param scope 全局或项目作用域
     * @param validationType 要筛选的校验器类型
     * @param keyword 按名称或编码筛选的关键词
     * @return 可见的字段约束配置页
     */
    public IPage<RuleFieldValidation> pageList(int pageNum, int pageSize, Long projectId,
                                               String scope, String validationType, String keyword) {
        LambdaQueryWrapper<RuleFieldValidation> query =
                new LambdaQueryWrapper<RuleFieldValidation>()
                        .ne(RuleFieldValidation::getStatus, -1);
        if (hasText(scope)) query.eq(RuleFieldValidation::getScope, scope.trim().toUpperCase(Locale.ROOT));
        if (projectId != null && projectId > 0) {
            query.eq(RuleFieldValidation::getProjectId, projectId);
        }
        if (hasText(validationType)) {
            query.eq(RuleFieldValidation::getValidationType, validationType.trim().toUpperCase(Locale.ROOT));
        }
        if (hasText(keyword)) {
            query.and(w -> w.like(RuleFieldValidation::getValidationCode, keyword.trim()).or()
                    .like(RuleFieldValidation::getValidationName, keyword.trim()));
        }
        query.orderByDesc(RuleFieldValidation::getUpdateTime).orderByDesc(RuleFieldValidation::getId);
        IPage<RuleFieldValidation> page = page(new Page<>(pageNum, pageSize), query);
        decorateRules(page.getRecords());
        return page;
    }

    /**
     * 列举项目可用的启用校验器，包含允许引用的全局规则。
     *
     * @param projectId 当前业务所属项目主键
     * @return 供字段绑定的校验规则清单
     */
    public List<RuleFieldValidation> listAvailable(Long projectId) {
        LambdaQueryWrapper<RuleFieldValidation> query = new LambdaQueryWrapper<RuleFieldValidation>()
                .eq(RuleFieldValidation::getStatus, 1);
        if (projectId != null && projectId > 0) {
            query.and(w -> w.eq(RuleFieldValidation::getScope, SCOPE_GLOBAL).or()
                    .eq(RuleFieldValidation::getScope, SCOPE_PROJECT)
                    .eq(RuleFieldValidation::getProjectId, projectId));
        } else {
            query.eq(RuleFieldValidation::getScope, SCOPE_GLOBAL);
        }
        query.orderByAsc(RuleFieldValidation::getScope)
                .orderByAsc(RuleFieldValidation::getValidationCode);
        List<RuleFieldValidation> result = list(query);
        decorateRules(result);
        return result;
    }

    /**
     * 检查作用域、保留编码、约束值和同范围唯一性后保存规则。
     *
     * @param rule 字段校验配置、约束值和错误提示
     * @return 持久化后的字段校验定义
     */
    @Transactional
    public RuleFieldValidation createRule(RuleFieldValidation rule) {
        normalizeAndValidate(rule);
        rejectReservedCode(rule.getValidationCode());
        ensureUnique(rule);
        if (rule.getStatus() == null) rule.setStatus(1);
        save(rule);
        return rule;
    }

    /**
     * 核对原校验项及其内置来源，限制保留编码并检查更新后的唯一性。
     *
     * @param rule 字段校验配置、约束值和错误提示
     */
    @Transactional
    public void updateRule(RuleFieldValidation rule) {
        RuleFieldValidation existing =
                rule == null || rule.getId() == null ? null : getById(rule.getId());
        if (existing == null) {
            throw new IllegalArgumentException("字段校验规则不存在");
        }
        if (BuiltinFieldValidationCatalog.isBuiltin(existing)) {
            throw new IllegalArgumentException("系统内置校验规则不可编辑");
        }
        normalizeAndValidate(rule);
        rejectReservedCode(rule.getValidationCode());
        ensureUnique(rule);
        updateById(rule);
    }

    /**
     * 确认目标可删除并检查规则和实验等已有绑定，仍被使用时拒绝移除。
     *
     * @param id 待删除的字段校验主键
     */
    @Transactional
    public void deleteRule(Long id) {
        RuleFieldValidation existing = id == null ? null : getById(id);
        if (existing == null) throw new IllegalArgumentException("字段校验规则不存在");
        if (BuiltinFieldValidationCatalog.isBuiltin(existing)) {
            throw new IllegalArgumentException("系统内置校验规则不可删除");
        }
        if (referenceScanner != null && referenceScanner.referenced(id)) {
            throw new IllegalArgumentException("字段校验规则已被下游配置引用，不能删除");
        }
        List<RuleDefinitionInputField> fields = inputFieldMapper.selectList(
                new LambdaQueryWrapper<RuleDefinitionInputField>()
                        .isNotNull(RuleDefinitionInputField::getValidationRuleIds));
        for (RuleDefinitionInputField field : fields == null
                ? Collections.<RuleDefinitionInputField>emptyList() : fields) {
            if (parseIds(field.getValidationRuleIds()).contains(id)) {
                throw new IllegalArgumentException("字段校验规则已被规则输入字段引用，不能删除");
            }
        }
        removeById(id);
    }

    /**
     * 校验绑定主键的数量、启用状态和项目可见性，单字段最多关联 64 项。
     *
     * @param projectId 当前业务所属项目主键
     * @param json 字段关联的校验规则主键 JSON 数组
     * @return 已确认可用的主键数组文本，未选择时为空数组
     */
    public String validateRuleIds(Long projectId, String json) {
        List<Long> ids = parseIds(json);
        if (ids.size() > 64) throw new IllegalArgumentException("单个字段最多关联64条校验规则");
        if (ids.isEmpty()) return "[]";
        List<RuleFieldValidation> rules = listByIds(ids);
        Map<Long, RuleFieldValidation> byId = rules.stream().collect(
                Collectors.toMap(RuleFieldValidation::getId, Function.identity()));
        for (Long id : ids) {
            RuleFieldValidation rule = byId.get(id);
            if (rule == null || Integer.valueOf(0).equals(rule.getStatus()) || !visibleToProject(rule, projectId)) {
                throw new IllegalArgumentException("字段校验规则不存在、已停用或不属于当前项目: " + id);
            }
        }
        var refs = ValidationBindings.read(json);
        for (Object item : refs) {
            if (item instanceof Map<?,?>) selectedRule(item, byId);
        }
        return JSON.toJSONString(refs);
    }

    private RuleFieldValidation selectedRule(Object item, Map<Long, RuleFieldValidation> active) {
        Long id = ValidationBindings.id(item);
        var current = active.get(id);
        if (current == null || !Integer.valueOf(1).equals(current.getStatus()))
            throw new IllegalArgumentException("字段校验已停用或不可访问：" + id);
        if (!(item instanceof Map<?,?>)) return current;
        var selected = resourceVersions.selectedSource(Map.of("sourceVersions", List.of(item)), "FIELD_VALIDATION", id,
                current.getProjectId(), null, RuleFieldValidation.class);
        if (selected == null || !java.util.Objects.equals(current.getScope(), selected.getScope())
                || !java.util.Objects.equals(current.getProjectId(), selected.getProjectId()))
            throw new IllegalArgumentException("字段校验业务版本归属不一致");
        return selected;
    }

    /**
     * 生成本地执行需要的最小输入契约。按字段解析版本，同一校验 ID 在不同字段中可指向不同业务版本。
     * 不下发样例、默认值、转换脚本或校验项的管理属性。
     */
    public List<SdkInputField> sdkInputs(Long projectId, List<RuleDefinitionInputField> fields, String modelJson) {
        if (!SourceStatusUsage.scan(modelJson).isEmpty())
            throw new IllegalArgumentException("包含需服务端解析的来源状态");
        // 独立的空列表避免与 frozenFunctions 共享对象导致旧序列化器写入 $ref。
        if (fields == null || fields.isEmpty()) return new ArrayList<>();
        var ids = new LinkedHashSet<Long>();
        for (var field : fields) ids.addAll(parseIds(field.getValidationRuleIds()));
        Map<Long, RuleFieldValidation> current = ids.isEmpty() ? Map.of() : listByIds(ids).stream()
                .collect(Collectors.toMap(RuleFieldValidation::getId, Function.identity()));
        var inputs = new ArrayList<SdkInputField>(fields.size());
        for (var field : fields) {
            var input = new SdkInputField();
            input.setFieldName(field.getFieldName());
            input.setScriptName(field.getScriptName());
            input.setFieldType(field.getFieldType());
            input.setVarId(field.getVarId());
            input.setRefType(field.getRefType());
            input.setStatus(field.getStatus());
            var constraints = new ArrayList<RuleFieldValidation>();
            for (var ref : ValidationBindings.read(field.getValidationRuleIds())) {
                var selected = selectedRule(ref, current);
                if (!visibleToProject(selected, projectId))
                    throw new IllegalArgumentException("字段校验不属于当前规则的项目");
                var constraint = new RuleFieldValidation();
                constraint.setId(selected.getId());
                constraint.setValidationType(selected.getValidationType());
                constraint.setValidationValue(selected.getValidationValue());
                constraint.setErrorMessage(selected.getErrorMessage());
                constraint.setStatus(selected.getStatus());
                constraints.add(constraint);
            }
            input.setValidations(constraints);
            inputs.add(input);
        }
        return List.copyOf(inputs);
    }

    /**
     * 加载当前规则的有效输入字段，在运行前统一检查业务入参。
     *
     * @param definitionId 规则定义主键
     * @param params 按原始字段名提供的执行参数
     */
    public void validateDefinitionInput(Long definitionId, Map<String, Object> params) {
        List<RuleDefinitionInputField> fields = inputFieldMapper.selectList(
                new LambdaQueryWrapper<RuleDefinitionInputField>()
                        .eq(RuleDefinitionInputField::getDefinitionId, definitionId)
                        .and(w -> w.isNull(RuleDefinitionInputField::getStatus)
                                .or().eq(RuleDefinitionInputField::getStatus, 1))
                        .orderByAsc(RuleDefinitionInputField::getSortOrder)
                        .orderByAsc(RuleDefinitionInputField::getId));
        validateInputFields(fields, params);
    }

    /**
     * 汇集所有输入字段绑定的规则并逐项执行，存在违规时一次抛出明细列表。
     *
     * @param fields 待处理的字段定义集合
     * @param params 按原始字段名提供的执行参数
     */
    public void validateInputFields(List<RuleDefinitionInputField> fields, Map<String, Object> params) {
        LinkedHashSet<Long> ids = new LinkedHashSet<>();
        for (RuleDefinitionInputField field : fields == null
                ? Collections.<RuleDefinitionInputField>emptyList() : fields) {
            ids.addAll(parseIds(field.getValidationRuleIds()));
        }
        if (ids.isEmpty()) return;
        List<RuleFieldValidation> rules = listByIds(ids);
        List<FieldValidationViolation> violations;
        if (fields.stream().anyMatch(field -> field.getValidationRuleIds() != null && field.getValidationRuleIds().contains("{"))) {
            var current = rules.stream().collect(Collectors.toMap(RuleFieldValidation::getId, Function.identity()));
            violations = new ArrayList<>();
            for (var field : fields) {
                var selected = ValidationBindings.read(field.getValidationRuleIds()).stream()
                        .map(ref -> selectedRule(ref, current)).toList();
                violations.addAll(evaluator.validate(List.of(field), selected, params));
            }
        } else violations = evaluator.validate(fields, rules, params);
        if (!violations.isEmpty()) throw new FieldValidationException(violations);
    }

    /**
     * 校验作用范围和项目归属，规范化校验器类型、配置值和失败提示。
     *
     * @param rule 字段校验配置、约束值和错误提示
     */
    private void normalizeAndValidate(RuleFieldValidation rule) {
        if (rule == null) throw new IllegalArgumentException("字段校验规则不能为空");
        rule.setValidationCode(required(rule.getValidationCode(), "校验编码不能为空"));
        rule.setValidationName(required(rule.getValidationName(), "校验名称不能为空"));
        rule.setErrorMessage(required(rule.getErrorMessage(), "错误提示不能为空"));
        String type = required(rule.getValidationType(), "校验类型不能为空")
                .trim().toUpperCase(Locale.ROOT);
        if (!VALIDATION_TYPES.contains(type)) throw new IllegalArgumentException("不支持的字段校验类型: " + type);
        rule.setValidationType(type);
        String scope = hasText(rule.getScope()) ? rule.getScope().trim().toUpperCase(Locale.ROOT) : SCOPE_PROJECT;
        if (!SCOPE_GLOBAL.equals(scope) && !SCOPE_PROJECT.equals(scope)) {
            throw new IllegalArgumentException("作用范围只能是GLOBAL或PROJECT");
        }
        rule.setScope(scope);
        if (SCOPE_GLOBAL.equals(scope)) {
            rule.setProjectId(0L);
        } else if (rule.getProjectId() == null || rule.getProjectId() <= 0
                || projectMapper.selectById(rule.getProjectId()) == null) {
            throw new IllegalArgumentException("项目级字段校验必须选择有效项目");
        }
        validateValue(type, rule.getValidationValue());
    }

    /**
     * 根据校验器类型检查正则、数值、长度或集合参数，不合法时阻止保存。
     *
     * @param type 校验器类型编码
     * @param value 对应的匹配表达式、边界或候选值
     */
    private void validateValue(String type, String value) {
        if ("REQUIRED".equals(type)) return;
        String expected = required(value, "当前校验类型必须填写校验值");
        if ("REGEX".equals(type)) Pattern.compile(expected);
        if ("MIN_VALUE".equals(type) || "MAX_VALUE".equals(type)) new BigDecimal(expected.trim());
        if ("MIN_LENGTH".equals(type) || "MAX_LENGTH".equals(type)) {
            if (Integer.parseInt(expected.trim()) < 0) throw new IllegalArgumentException("长度不能小于0");
        }
        if ("IN".equals(type) || "NOT_IN".equals(type)) {
            String trimmed = expected.trim();
            List<Object> values;
            if (trimmed.startsWith("[")) {
                values = JSON.parseArray(trimmed, Object.class);
            } else {
                values = new ArrayList<>(java.util.Arrays.asList(trimmed.split(",")));
            }
            if (values.isEmpty()) throw new IllegalArgumentException("集合校验值不能为空");
        }
    }

    /**
     * 在相同作用域和项目内检查校验编码，更新时排除当前记录。
     *
     * @param rule 字段校验配置、约束值和错误提示
     */
    private void ensureUnique(RuleFieldValidation rule) {
        LambdaQueryWrapper<RuleFieldValidation> query = new LambdaQueryWrapper<RuleFieldValidation>()
                .eq(RuleFieldValidation::getScope, rule.getScope())
                .eq(RuleFieldValidation::getProjectId, rule.getProjectId())
                .eq(RuleFieldValidation::getValidationCode,
                        rule.getValidationCode())
                .ne(RuleFieldValidation::getStatus, -1);
        if (rule.getId() != null) query.ne(RuleFieldValidation::getId, rule.getId());
        if (count(query) > 0) throw new IllegalArgumentException("同一作用范围内校验编码已存在");
    }

    /**
     * 检查目标项目能否引用该校验项。
     *
     * @param rule 字段校验配置、约束值和错误提示
     * @param projectId 当前业务所属项目主键
     * @return 全局规则或项目归属与当前项目相同的规则返回 true
     */
    private boolean visibleToProject(RuleFieldValidation rule, Long projectId) {
        if (SCOPE_GLOBAL.equals(rule.getScope())) return true;
        return projectId != null && projectId > 0 && projectId.equals(rule.getProjectId());
    }

    /**
     * 解析输入绑定的主键数组，格式不是有效 JSON 数组时报告配置错误。
     *
     * @param json 字段关联的校验规则主键 JSON 数组
     * @return 校验规则主键列表，缺省时为空列表
     */
    private List<Long> parseIds(String json) {
        if (!hasText(json)) return Collections.emptyList();
        try {
            List<Long> parsed = ValidationBindings.ids(json);
            if (parsed == null) return Collections.emptyList();
            return new ArrayList<>(new LinkedHashSet<>(parsed));
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("字段校验规则ID必须是JSON数组", e);
        }
    }

    /**
     * 批量补齐项目展示名及内置标志，供列表和选择器使用。
     *
     * @param rules 当前查询到的可见校验配置
     */
    private void decorateRules(List<RuleFieldValidation> rules) {
        if (rules == null || rules.isEmpty()) return;
        for (RuleFieldValidation rule : rules) {
            rule.setBuiltIn(BuiltinFieldValidationCatalog.isBuiltin(rule));
        }
        List<Long> projectIds = rules.stream().map(RuleFieldValidation::getProjectId)
                .filter(id -> id != null && id > 0).distinct().collect(Collectors.toList());
        if (projectIds.isEmpty()) return;
        Map<Long, String> names = projectMapper.selectByIds(projectIds).stream().collect(
                Collectors.toMap(RuleProject::getId, RuleProject::getProjectName, (left, right) -> left));
        for (RuleFieldValidation rule : rules) rule.setProjectName(names.get(rule.getProjectId()));
    }

    /**
     * 拒绝在业务校验规则中占用平台内置编码。
     *
     * @param code 本次提交的校验规则编码
     */
    private void rejectReservedCode(String code) {
        if (BuiltinFieldValidationCatalog.isReservedCode(code)) {
            throw new IllegalArgumentException("校验编码为系统内置规则保留");
        }
    }

    /**
     * 检查必填属性并使用对应字段的错误提示。
     *
     * @param value 待校验的字段值
     * @param message 缺失时返回的说明
     * @return 未经改写的有效文本
     */
    private String required(String value, String message) {
        if (!hasText(value)) throw new IllegalArgumentException(message);
        return value;
    }

    /**
     * 检查字段校验配置是否含有效文本。
     *
     * @param value 待检查的原始字段值
     * @return 包含非空白字符时为 true
     */
    private boolean hasText(String value) {
        return value != null && !value.trim().isEmpty();
    }
}
