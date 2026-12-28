package com.hengshucredit.rule.server.service;

import com.alibaba.fastjson.JSONPath;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.hengshucredit.rule.model.dto.ApiDocScenarioSaveRequest;
import com.hengshucredit.rule.model.entity.RuleApiDocScenario;
import com.hengshucredit.rule.model.entity.RuleRevision;
import com.hengshucredit.rule.model.entity.RuleDefinition;
import com.hengshucredit.rule.model.entity.DecisionArtifact;
import com.hengshucredit.rule.server.mapper.RuleApiDocScenarioMapper;
import com.hengshucredit.rule.server.mapper.RuleRevisionMapper;
import com.hengshucredit.rule.server.mapper.DecisionArtifactMapper;
import com.hengshucredit.rule.server.mapper.RuleDefinitionMapper;
import com.hengshucredit.rule.server.testdata.TestDataCatalog;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import jakarta.annotation.Resource;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** 维护规则接口试算用例及其请求、预期和执行结果，为回归验证提供依据。 */
@Service
public class RuleApiDocScenarioService {

    private static final String SOURCE_MANUAL = "MANUAL";
    private static final String SOURCE_EXECUTED = "EXECUTED";

    @Resource
    private RuleApiDocScenarioMapper scenarioMapper;

    @Resource
    private RuleDefinitionMapper definitionMapper;

    @Resource
    private RuleRevisionMapper revisionMapper;

    @Resource
    private DecisionArtifactMapper artifactMapper;
    @Resource
    private RuleTestExpectationService expectationService;
    @Resource
    private TestDataCatalog testDataCatalog;

    /**
     * 确认规则可访问后按排序值与主键查询场景。
     *
     * @param definitionId 规则定义主键
     * @return 指定规则下的测试场景列表
     */
    public List<RuleApiDocScenario> listByDefinition(Long definitionId) {
        requireDefinition(definitionId);
        return scenarioMapper.selectList(new LambdaQueryWrapper<RuleApiDocScenario>()
                .eq(RuleApiDocScenario::getDefinitionId, definitionId)
                .orderByAsc(RuleApiDocScenario::getSortOrder)
                .orderByAsc(RuleApiDocScenario::getId));
    }

    /**
     * 供报告和试跑入口核对规则访问范围，不可见或已删除时报告错误。
     *
     * @param definitionId 规则定义主键
     */
    public void requireDefinitionAccess(Long definitionId) { requireDefinition(definitionId); }

    /**
     * 在场景变更事务内锁定所属规则，防止同一规则下的命名与排序检查交错。
     *
     * @param definitionId 规则定义主键
     * @return 已锁定且未删除的规则定义
     */
    private RuleDefinition lockDefinition(Long definitionId) {
        requireDefinition(definitionId);
        RuleDefinition locked = definitionMapper.selectOne(new com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<RuleDefinition>()
                .eq("id", definitionId).last("FOR UPDATE"));
        if (locked == null) throw new IllegalArgumentException("规则不存在或已被删除");
        return locked;
    }

    /**
     * 执行前同时验证规则与场景归属。
     *
     * @param definitionId 规则定义主键
     * @param scenarioId 固定测试场景主键
     * @return 可用于试跑的完整场景
     */
    public RuleApiDocScenario getForExecution(Long definitionId, Long scenarioId) {
        requireDefinition(definitionId);
        return requireScenario(definitionId, scenarioId);
    }

    /**
     * 在所属规则锁内校验场景和名称唯一性，补充版本信息并新增。
     *
     * @param definitionId 规则定义主键
     * @param request 测试场景的请求响应报文、预期规则及收录设置
     * @return 带新主键的场景
     */
    @Transactional
    public RuleApiDocScenario create(Long definitionId, ApiDocScenarioSaveRequest request) {
        RuleDefinition definition = lockDefinition(definitionId);
        RuleApiDocScenario scenario = new RuleApiDocScenario();
        scenario.setDefinitionId(definitionId);
        applyRequest(scenario, request, definition);
        ensureUniqueName(definitionId, scenario.getScenarioName(), null);
        scenarioMapper.insert(scenario);
        return scenario;
    }

    /**
     * 核对场景归属并更新报文和校验规则，未提供预期配置时保留既有值。
     *
     * @param definitionId 规则定义主键
     * @param scenarioId 固定测试场景主键
     * @param request 测试场景的请求响应报文、预期规则及收录设置
     * @return 更新后的场景
     */
    @Transactional
    public RuleApiDocScenario update(Long definitionId, Long scenarioId, ApiDocScenarioSaveRequest request) {
        RuleDefinition definition = lockDefinition(definitionId);
        RuleApiDocScenario scenario = requireScenario(definitionId, scenarioId);
        String original = scenario.getRequestJson();
        boolean enabled = Integer.valueOf(1).equals(scenario.getStatus());
        applyRequest(scenario, request, definition);
        if (enabled && (scenario.getStatus() == 0 || !scenario.getRequestJson().equals(original)))
            testDataCatalog.checkScenarioBindings(scenarioId,scenario.getStatus() == 0 ? null : scenario.getRequestJson());
        ensureUniqueName(definitionId, scenario.getScenarioName(), scenarioId);
        scenarioMapper.updateById(scenario);
        return scenario;
    }

    /**
     * 在原规则下复制输入和预期，使用新名称并重新绑定当前修订。
     *
     * @param definitionId 规则定义主键
     * @param scenarioId 固定测试场景主键
     * @param scenarioName 同一规则下的场景名称
     * @return 排在末尾且默认不收录到文档的副本
     */
    @Transactional
    public RuleApiDocScenario copy(Long definitionId, Long scenarioId, String scenarioName) {
        RuleDefinition definition = lockDefinition(definitionId);
        RuleApiDocScenario source = requireScenario(definitionId, scenarioId);
        String normalizedName = requireName(scenarioName);
        ensureUniqueName(definitionId, normalizedName, null);

        RuleApiDocScenario copied = new RuleApiDocScenario();
        copied.setDefinitionId(definitionId);
        copied.setScenarioName(normalizedName);
        copied.setDescription(source.getDescription());
        copied.setRequestJson(source.getRequestJson());
        copied.setResponseJson(source.getResponseJson());
        copied.setExpectationJson(source.getExpectationJson());
        copied.setResponseSource(source.getResponseSource());
        copied.setOuterCode(source.getOuterCode());
        copied.setBusinessCodePath(source.getBusinessCodePath());
        copied.setBusinessCode(source.getBusinessCode());
        bindCurrentRevision(copied, definition);
        copied.setIncludeInDoc(0);
        copied.setSortOrder(nextSortOrder(definitionId));
        copied.setStatus(source.getStatus() == null ? 1 : source.getStatus());
        scenarioMapper.insert(copied);
        return copied;
    }

    /**
     * 锁定规则并验证主键无重复、无跨规则引用，按传入顺序从零重写排序值。
     *
     * @param definitionId 规则定义主键
     * @param scenarioIds 按目标顺序排列的同一规则场景主键
     */
    @Transactional
    public void sort(Long definitionId, List<Long> scenarioIds) {
        lockDefinition(definitionId);
        if (scenarioIds == null) {
            throw new IllegalArgumentException("场景排序不能为空");
        }
        Set<Long> uniqueIds = new HashSet<>(scenarioIds);
        if (uniqueIds.size() != scenarioIds.size() || uniqueIds.contains(null)) {
            throw new IllegalArgumentException("场景排序包含重复或无效 ID");
        }
        for (int index = 0; index < scenarioIds.size(); index++) {
            RuleApiDocScenario scenario = requireScenario(definitionId, scenarioIds.get(index));
            scenario.setSortOrder(index);
            scenarioMapper.updateById(scenario);
        }
    }

    /**
     * 在规则锁内检查归属后删除指定场景。
     *
     * @param definitionId 规则定义主键
     * @param scenarioId 固定测试场景主键
     */
    @Transactional
    public void delete(Long definitionId, Long scenarioId) {
        lockDefinition(definitionId);
        requireScenario(definitionId, scenarioId);
        testDataCatalog.checkScenarioBindings(scenarioId,null);
        scenarioMapper.deleteById(scenarioId);
    }

    /**
     * 兼容只有发布版本号的文档导出，按版本和场景开关筛选。
     *
     * @param definitionId 规则定义主键
     * @param publishedVersion 当前发布的业务版本号
     * @return 已启用并选择纳入文档的匹配场景
     */
    public List<RuleApiDocScenario> listExportable(Long definitionId, Integer publishedVersion) {
        return listExportable(definitionId, publishedVersion, null, null);
    }

    /**
     * 同时给出修订和制品摘要时进一步限定场景身份，避免同号覆盖后导出旧用例。
     *
     * @param definitionId 规则定义主键
     * @param publishedVersion 当前发布的业务版本号
     * @param publishedRevisionId 发布修订主键
     * @param publishedArtifactDigest 实际发布制品摘要
     * @return 按展示顺序排列的匹配场景
     */
    public List<RuleApiDocScenario> listExportable(Long definitionId, Integer publishedVersion,
                                                   Long publishedRevisionId, String publishedArtifactDigest) {
        if (definitionId == null || publishedVersion == null) {
            return Collections.emptyList();
        }
        List<RuleApiDocScenario> scenarios = scenarioMapper.selectList(new LambdaQueryWrapper<RuleApiDocScenario>()
                .eq(RuleApiDocScenario::getDefinitionId, definitionId)
                .eq(RuleApiDocScenario::getStatus, 1)
                .eq(RuleApiDocScenario::getIncludeInDoc, 1)
                .eq(RuleApiDocScenario::getRuleVersion, publishedVersion)
                .orderByAsc(RuleApiDocScenario::getSortOrder)
                .orderByAsc(RuleApiDocScenario::getId));
        if (publishedRevisionId == null || !StringUtils.hasText(publishedArtifactDigest)) {
            return scenarios;
        }
        return scenarios == null ? Collections.emptyList() : scenarios.stream()
                .filter(scenario -> publishedRevisionId.equals(scenario.getRevisionId())
                        && publishedArtifactDigest.equals(scenario.getArtifactDigest()))
                .toList();
    }

    /**
     * 清理规则时一次删除其下所有测试场景。
     *
     * @param definitionId 规则定义主键
     */
    @Transactional
    public void deleteByDefinition(Long definitionId) {
        if (definitionId == null) return;
        scenarioMapper.delete(new LambdaQueryWrapper<RuleApiDocScenario>()
                .eq(RuleApiDocScenario::getDefinitionId, definitionId));
    }

    /**
     * 校验请求和响应均为对象，提取业务码与平台码并写入场景，重新绑定版本。
     *
     * @param scenario 当前规则的测试场景
     * @param request 测试场景的请求响应报文、预期规则及收录设置
     * @param definition 目标规则定义及其项目归属
     */
    private void applyRequest(RuleApiDocScenario scenario, ApiDocScenarioSaveRequest request,
                              RuleDefinition definition) {
        if (request == null) {
            throw new IllegalArgumentException("API 测试用例不能为空");
        }
        String scenarioName = requireName(request.getScenarioName());
        requireObject(request.getRequestJson(), "请求报文");
        Map<String, Object> responseObject = requireObject(request.getResponseJson(), "响应报文");
        String businessCodePath = StringUtils.hasText(request.getBusinessCodePath())
                ? request.getBusinessCodePath().trim() : null;

        scenario.setScenarioName(scenarioName);
        scenario.setDescription(trimToLength(request.getDescription(), 512, "场景说明"));
        scenario.setRequestJson(request.getRequestJson());
        scenario.setResponseJson(request.getResponseJson());
        if (request.getExpectationJson() != null) {
            expectationService.validateConfiguration(request.getExpectationJson());
            scenario.setExpectationJson(request.getExpectationJson());
        }
        scenario.setResponseSource(normalizeResponseSource(request.getResponseSource()));
        scenario.setOuterCode(readOuterCode(responseObject));
        scenario.setBusinessCodePath(businessCodePath);
        Object businessCode = readPath(responseObject, businessCodePath);
        scenario.setBusinessCode(businessCode == null ? null : String.valueOf(businessCode));
        bindCurrentRevision(scenario, definition);
        scenario.setIncludeInDoc(binaryFlag(request.getIncludeInDoc(), 0, "是否加入文档"));
        scenario.setSortOrder(request.getSortOrder() == null
                ? nextSortOrder(scenario.getDefinitionId()) : request.getSortOrder());
        scenario.setStatus(binaryFlag(request.getStatus(), 1, "状态"));

        // 保留用户输入的原始 JSON；以上解析仅用于校验和派生展示码。
    }

    /**
     * 检查规则主键有效且资源可见。
     *
     * @param definitionId 规则定义主键
     * @return 当前可用的规则定义，不存在或已删除时报告错误
     */
    private RuleDefinition requireDefinition(Long definitionId) {
        if (definitionId == null) {
            throw new IllegalArgumentException("规则 ID 不能为空");
        }
        RuleDefinition definition = definitionMapper.selectById(definitionId);
        if (definition == null) {
            throw new IllegalArgumentException("规则不存在，id=" + definitionId);
        }
        return definition;
    }

    /**
     * 按主键加载场景并核对所属规则。
     *
     * @param definitionId 规则定义主键
     * @param scenarioId 固定测试场景主键
     * @return 通过归属检查的场景，跨规则时拒绝
     */
    private RuleApiDocScenario requireScenario(Long definitionId, Long scenarioId) {
        RuleApiDocScenario scenario = scenarioId == null ? null : scenarioMapper.selectById(scenarioId);
        if (scenario == null || !definitionId.equals(scenario.getDefinitionId())) {
            throw new IllegalArgumentException("API 测试用例不存在或不属于当前规则");
        }
        return scenario;
    }

    /**
     * 校验非空报文并按保留数字精度的对象格式解析。
     *
     * @param json 场景中的请求或响应 JSON 文本
     * @param label 参数校验时显示的字段名称
     * @return 可读取原始字段的映射
     */
    private Map<String, Object> requireObject(String json, String label) {
        if (!StringUtils.hasText(json)) {
            throw new IllegalArgumentException(label + "不能为空");
        }
        return expectationService.readJsonObject(json, label);
    }

    /**
     * 根据业务码路径读取响应内层值，支持省略根标识。
     *
     * @param response 已解析的场景响应对象
     * @param path 场景指定的业务码 JSONPath
     * @return 路径对应的值，未配置路径时为空
     */
    private Object readPath(Map<String, Object> response, String path) {
        if (!StringUtils.hasText(path)) return null;
        String normalized = path.trim().startsWith("$") ? path.trim() : "$." + path.trim();
        try {
            return JSONPath.eval(response, normalized);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("内层业务码路径不合法");
        }
    }

    /**
     * 尝试将响应外层 code 读为整数，保留无法识别场景的其他内容。
     *
     * @param response 已解析的场景响应对象
     * @return 可解析的平台码数值，缺失或无法转换时为空
     */
    private Integer readOuterCode(Map<String, Object> response) {
        Object value = response.get("code");
        if (value == null) return null;
        if (value instanceof Number) return ((Number) value).intValue();
        try {
            return Integer.valueOf(String.valueOf(value));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * 在当前规则内检查场景名称是否重复，编辑时排除本场景。
     *
     * @param definitionId 规则定义主键
     * @param scenarioName 同一规则下的场景名称
     * @param excludeId 无需参与查重的原场景主键
     */
    private void ensureUniqueName(Long definitionId, String scenarioName, Long excludeId) {
        LambdaQueryWrapper<RuleApiDocScenario> wrapper = new LambdaQueryWrapper<RuleApiDocScenario>()
                .eq(RuleApiDocScenario::getDefinitionId, definitionId)
                .eq(RuleApiDocScenario::getScenarioName, scenarioName);
        if (excludeId != null) wrapper.ne(RuleApiDocScenario::getId, excludeId);
        Long count = scenarioMapper.selectCount(wrapper);
        if (count != null && count > 0) {
            throw new IllegalArgumentException("同一规则下场景名称不能重复");
        }
    }

    /**
     * 计算新增场景在已有场景之后的位置。
     *
     * @param definitionId 规则定义主键
     * @return 当前最大排序值加一，暂无记录时从 0 开始
     */
    private int nextSortOrder(Long definitionId) {
        List<RuleApiDocScenario> scenarios = scenarioMapper.selectList(
                new LambdaQueryWrapper<RuleApiDocScenario>()
                        .eq(RuleApiDocScenario::getDefinitionId, definitionId)
                        .orderByDesc(RuleApiDocScenario::getSortOrder)
                        .last("LIMIT 1"));
        if (scenarios == null || scenarios.isEmpty() || scenarios.get(0).getSortOrder() == null) return 0;
        return scenarios.get(0).getSortOrder() + 1;
    }

    /**
     * 读取场景保存时采用的规则设计版本。
     *
     * @param definition 目标规则定义及其项目归属
     * @return 当前版本号，未记录时使用 0
     */
    private int currentVersion(RuleDefinition definition) {
        return definition.getCurrentVersion() == null ? 0 : definition.getCurrentVersion();
    }

    /**
     * 更新场景的设计版本，清空旧绑定后尝试按当前修订序号补齐修订和制品摘要。
     *
     * @param scenario 当前规则的测试场景
     * @param definition 目标规则定义及其项目归属
     */
    private void bindCurrentRevision(RuleApiDocScenario scenario, RuleDefinition definition) {
        int version = currentVersion(definition);
        scenario.setRuleVersion(version);
        scenario.setRevisionId(null);
        scenario.setArtifactDigest(null);
        if (revisionMapper == null || definition == null || definition.getId() == null) return;
        List<RuleRevision> revisions = revisionMapper.selectList(new LambdaQueryWrapper<RuleRevision>()
                .eq(RuleRevision::getDefinitionId, definition.getId())
                .eq(RuleRevision::getRevisionNo, version)
                .orderByDesc(RuleRevision::getId)
                .last("LIMIT 1"));
        if (revisions == null || revisions.isEmpty()) return;
        RuleRevision revision = revisions.get(0);
        scenario.setRevisionId(revision.getId());
        if (artifactMapper != null && revision.getArtifactId() != null) {
            DecisionArtifact artifact = artifactMapper.selectById(revision.getArtifactId());
            if (artifact != null) scenario.setArtifactDigest(artifact.getArtifactDigest());
        }
    }

    /**
     * 规范场景名称并拒绝空白或超过 128 个字符的名称。
     *
     * @param value 用户提交的场景名称
     * @return 去除首尾空白后的名称
     */
    private String requireName(String value) {
        String normalized = trimToLength(value, 128, "场景名称");
        if (!StringUtils.hasText(normalized)) {
            throw new IllegalArgumentException("场景名称不能为空");
        }
        return normalized;
    }

    /**
     * 统一响应来源标记，拒绝手工和实际执行以外的来源。
     *
     * @param value 前端提交的来源标记
     * @return MANUAL 或 EXECUTED
     */
    private String normalizeResponseSource(String value) {
        String normalized = StringUtils.hasText(value)
                ? value.trim().toUpperCase(Locale.ROOT) : SOURCE_MANUAL;
        if (!SOURCE_MANUAL.equals(normalized) && !SOURCE_EXECUTED.equals(normalized)) {
            throw new IllegalArgumentException("响应来源只支持 MANUAL 或 EXECUTED");
        }
        return normalized;
    }

    /**
     * 使用默认值补齐可选标志，拒绝非二值设置。
     *
     * @param value 提交的启用或文档收录标志
     * @param defaultValue 未显式指定时采用的默认值
     * @param label 参数校验时显示的字段名称
     * @return 通过校验的 0 或 1
     */
    private int binaryFlag(Integer value, int defaultValue, String label) {
        int normalized = value == null ? defaultValue : value;
        if (normalized != 0 && normalized != 1) {
            throw new IllegalArgumentException(label + "只能为 0 或 1");
        }
        return normalized;
    }

    /**
     * 裁掉文本首尾空白并校验长度，超长时报告字段错误。
     *
     * @param value 待校验文本
     * @param maxLength 允许的最大字符数
     * @param label 参数校验时显示的字段名称
     * @return 规范化后的可选文本
     */
    private String trimToLength(String value, int maxLength, String label) {
        if (value == null) return null;
        String normalized = value.trim();
        if (normalized.length() > maxLength) {
            throw new IllegalArgumentException(label + "不能超过 " + maxLength + " 个字符");
        }
        return normalized;
    }
}
