package com.hengshucredit.rule.server.governance;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.hengshucredit.rule.model.entity.*;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.mapper.*;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;
import java.util.*;

/**
 * 使用依赖实际绑定的版本提取只读名称和字段说明，无法定位历史信息时标记不可用，避免引用当前生产版本的标签。
 */
@Service
public class GovernanceDependencyDisplayService {
    @Resource private GovernedResourceVersionMapper versions;
    @Resource private RuleModelVersionMapper models;
    @Resource private RuleFunctionVersionMapper functions;
    @Resource private RuleDefinitionVersionMapper rules;

    /**
     * 为审批依赖补充历史名称、编码和字段类型，无法定位时显式标记元数据缺失。
     *
     * @param dependency 待判断的资源引用
     * @return 供审批详情展示的依赖信息
     */
    public Map<String, Object> describe(GovernancePreflightReport.ResolvedDependency dependency) {
        Map<String, Object> result = CanonicalJson.readMap(CanonicalJson.write(dependency));
        Metadata metadata = metadata(dependency);
        if (metadata == null) { result.put("metadataAvailable", false); return result; }
        JSONObject snapshot = metadata.snapshot();
        result.put("metadataAvailable", true);
        result.put("resourceName", first(snapshot, "varLabel", "objectLabel", "modelName", "funcName", "ruleName", "apiName", "datasourceName", "projectName", "experimentName", "listName", "validationName", "billingName"));
        result.put("resourceCode", first(snapshot, "varCode", "objectCode", "modelCode", "funcCode", "ruleCode", "apiCode", "datasourceCode", "projectCode", "experimentCode", "listCode", "validationCode", "billingCode"));
        result.put("targetRevisionNo", metadata.revision());
        result.put("valueType", first(snapshot, "varType", "returnType", "modelFormat", "objectType"));
        if ("VARIABLE".equals(dependency.targetResourceType()) && "CONSTANT".equals(snapshot.getString("varSource"))) result.put("displayResourceType", "CONSTANT");
        var selection = dependency.versionSelection();
        if (selection != null && Set.of("DATA_OBJECT", "MODEL_OUTPUT").contains(selection.refType())) {
            String collection = "MODEL_OUTPUT".equals(selection.refType()) ? "outputFields" : "fields";
            if (snapshot.getJSONArray(collection) != null) for (Object raw : snapshot.getJSONArray(collection)) {
                JSONObject field = (JSONObject) JSON.toJSON(raw);
                if (!Objects.equals(selection.refId(), field.getLong("id"))) continue;
                result.put("fieldName", first(field, "varLabel", "fieldLabel", "label"));
                result.put("fieldCode", first(field, "varCode", "fieldName", "featureName", "scriptName"));
                result.put("valueType", first(field, "varType", "fieldType"));
                break;
            }
        }
        return result;
    }

    /**
     * 按版本来源读取规则绑定、函数历史、模型快照或治理记录并核实归属。
     *
     * @param dependency 待判断的资源引用
     * @return 配置和修订信息，身份不匹配时为 null
     */
    private Metadata metadata(GovernancePreflightReport.ResolvedDependency dependency) {
        if (dependency.targetVersionId() == null) return null;
        var selection = dependency.versionSelection();
        if (selection != null && "RULE_BINDING".equals(selection.versionSource())) {
            var nativeVersion = loadRule(dependency.targetVersionId());
            if (nativeVersion == null || !Objects.equals(dependency.targetResourceId(), nativeVersion.getDefinitionId())) return null;
            for (var version : ruleHistory(dependency.targetResourceId())) {
                JSONObject snapshot = parse(version.getSnapshotJson());
                if (snapshot != null && nativeVersion.getRevisionId() != null && Objects.equals(nativeVersion.getRevisionId(), snapshot.getLong("_ruleRevisionId")))
                    return new Metadata(snapshot, nativeVersion.getVersion());
            }
            return null;
        }
        if (selection != null && "FUNCTION_HISTORY".equals(selection.versionSource())) {
            var version = loadFunction(dependency.targetVersionId());
            if (version == null || !Objects.equals(dependency.targetResourceId(), version.getFunctionId())) return null;
            JSONObject snapshot = parse(version.getFunctionJson());
            return snapshot == null ? null : new Metadata(snapshot, version.getVersion());
        }
        if (selection != null && "MODEL".equals(dependency.targetResourceType()) && !"BUSINESS_VERSION".equals(selection.versionSource())) {
            var version = loadModel(dependency.targetVersionId());
            if (version == null || !Objects.equals(dependency.targetResourceId(), version.getModelId())) return null;
            JSONObject execution = parse(version.getExecutionSnapshotJson());
            JSONObject snapshot = execution == null ? null : execution.getJSONObject("model");
            return snapshot == null ? null : new Metadata(snapshot, version.getVersion());
        }
        var version = loadGoverned(dependency.targetVersionId());
        if (version == null || !dependency.targetResourceType().equals(version.getResourceType()) || !Objects.equals(dependency.targetResourceId(), version.getResourceId())) return null;
        JSONObject snapshot = parse(version.getSnapshotJson());
        return snapshot == null ? null : new Metadata(snapshot, version.getVersionNo());
    }

    /**
     * 仅读取治理依赖展示所需的版本元数据与公开快照。
     *
     * @param id 治理版本主键
     * @return 治理版本摘要记录
     */
    protected GovernedResourceVersion loadGoverned(Long id) { return versions.selectOne(new LambdaQueryWrapper<GovernedResourceVersion>()
            .select(GovernedResourceVersion::getId, GovernedResourceVersion::getResourceType, GovernedResourceVersion::getResourceId, GovernedResourceVersion::getVersionNo, GovernedResourceVersion::getSnapshotJson)
            .eq(GovernedResourceVersion::getId, id)); }
    /**
     * 按模型历史身份读取执行快照，避免加载二进制模型。
     *
     * @param id 模型版本主键
     * @return 模型版本元数据
     */
    protected RuleModelVersion loadModel(Long id) { return models.selectOne(new LambdaQueryWrapper<RuleModelVersion>()
            .select(RuleModelVersion::getId, RuleModelVersion::getModelId, RuleModelVersion::getVersion, RuleModelVersion::getExecutionSnapshotJson).eq(RuleModelVersion::getId, id)); }
    /**
     * 为历史函数依赖加载原定义。
     *
     * @param id 原生函数历史主键
     * @return 函数版本记录
     */
    protected RuleFunctionVersion loadFunction(Long id) { return functions.selectById(id); }
    /**
     * 读取原生规则版本所属定义和修订身份。
     *
     * @param id 规则版本快照主键
     * @return 规则版本元数据
     */
    protected RuleDefinitionVersion loadRule(Long id) { return rules.selectOne(new LambdaQueryWrapper<RuleDefinitionVersion>()
            .select(RuleDefinitionVersion::getId, RuleDefinitionVersion::getDefinitionId, RuleDefinitionVersion::getVersion, RuleDefinitionVersion::getRevisionId).eq(RuleDefinitionVersion::getId, id)); }
    /**
     * 获取规则治理历史，供按原生修订 ID 匹配展示快照。
     *
     * @param id 规则定义主键
     * @return 仅含配置快照的版本列表
     */
    protected List<GovernedResourceVersion> ruleHistory(Long id) { return versions.selectList(new LambdaQueryWrapper<GovernedResourceVersion>()
            .select(GovernedResourceVersion::getSnapshotJson).eq(GovernedResourceVersion::getResourceType, "RULE").eq(GovernedResourceVersion::getResourceId, id)); }
    /**
     * 尝试解析历史配置，损坏的展示数据按不可用处理。
     *
     * @param text 历史 JSON 文本
     * @return 解析出的对象，失败时为 null
     */
    private static JSONObject parse(String text) { try { return text == null ? null : JSON.parseObject(text); } catch (com.alibaba.fastjson.JSONException invalid) { return null; } }
    /**
     * 按候选字段顺序读取不同资源类型的展示内容。
     *
     * @param source 公开配置快照
     * @param keys 按优先级排列的属性名
     * @return 首个非空白值，未找到为 null
     */
    private static String first(JSONObject source, String... keys) { for (String key : keys) { String value = source.getString(key); if (value != null && !value.isBlank()) return value; } return null; }
    /**
     * 供审批详情展示依赖所用的历史字段与版本信息。
     *
     * @param snapshot 核实归属后的版本配置
     * @param revision 该来源保存的修订序号
     */
    private record Metadata(JSONObject snapshot, Integer revision) { }
}
