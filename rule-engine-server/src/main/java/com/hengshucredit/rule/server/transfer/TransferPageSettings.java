package com.hengshucredit.rule.server.transfer;

import com.alibaba.fastjson.JSON;
import com.hengshucredit.rule.model.dto.ApiDocScenarioSaveRequest;
import com.hengshucredit.rule.model.dto.ProjectAuthSaveRequest;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.artifact.Sha256Digests;
import com.hengshucredit.rule.server.security.ConsoleResourceAccess;
import com.hengshucredit.rule.server.service.ProjectAuthService;
import com.hengshucredit.rule.server.service.RuleApiDocScenarioService;
import com.hengshucredit.rule.server.testdata.TestDataCatalog;
import com.hengshucredit.rule.server.testdata.TestResource;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;

/** 可随所属资源一起迁移的页面配置。凭据、运行结果归因及源端行 ID 不进入设置清单。 */
@Service
@RequiredArgsConstructor
class TransferPageSettings {
    private final JdbcTemplate jdbc;
    private final ConsoleResourceAccess access;
    private final TestDataCatalog cases;
    private final ProjectAuthService auth;
    private final RuleApiDocScenarioService scenarios;

    /**
     * 将可迁移固定用例的资源类别映射到对应的用例表和归属列。
     *
     * @param resource 用例对应的业务资源类别
     * @param table 数据库用例表名
     * @param owner 用例表中保存所属业务主键的列名
     */
    private record CaseTable(TestResource resource, String table, String owner) { }
    private static final Map<TransferResourceType, CaseTable> CASES = Map.of(
            TransferResourceType.VARIABLE, new CaseTable(TestResource.VARIABLE, "rule_variable_test_case", "variable_id"),
            TransferResourceType.MODEL, new CaseTable(TestResource.MODEL, "rule_model_test_case", "model_id"),
            TransferResourceType.EXTERNAL_API, new CaseTable(TestResource.API, "rule_api_test_case", "api_id"));
    private static final List<String> AUTH = List.of("authCode", "authName", "authType", "placement", "parameterName",
            "accessPolicyJson", "asyncAccessLogEnabled", "tokenTtlSeconds", "tokenGraceSeconds", "status");
    private static final List<String> SCENARIO = List.of("scenarioName", "description", "requestJson",
            "responseJson", "expectationJson", "businessCodePath", "sortOrder", "includeInDoc", "status");

    /**
     * 判断资源类型是否支持随包导出固定用例。
     *
     * @param type 迁移资源类型
     * @return 规则或登记了用例表的资源返回 true
     */
    static boolean hasTestCases(TransferResourceType type) {
        return type == TransferResourceType.RULE || CASES.containsKey(type);
    }

    /**
     * 根据资源类型读取项目鉴权、规则场景或固定用例，按白名单导出并核对上下文规则权限。
     *
     * @param key 包含资源类型与源主键的迁移键
     * @return 附属配置列表，未支持的资源返回空列表
     */
    List<Map<String,Object>> export(TransferKey key) {
        long owner = key.id();
        if (key.type() == TransferResourceType.PROJECT) {
            access.requirePermission("PROJECT", owner, "project-auth:view");
            return auth.listAuths(owner).stream().filter(row -> !"LEGACY_TOKEN".equals(row.getAuthType()))
                    .map(row -> fields(row, AUTH)).toList();
        }
        if (key.type() == TransferResourceType.RULE)
            return scenarios.listByDefinition(owner).stream().map(row -> fields(row, SCENARIO)).toList();
        var spec = CASES.get(key.type());
        if (spec == null) return List.of();
        var rows = jdbc.queryForList("SELECT case_name AS name,case_code AS code,params_json AS paramsJson,"
                + "expected_json AS expectedJson" + (spec.resource == TestResource.VARIABLE ? ",context_definition_id AS contextDefinitionId" : "")
                + " FROM " + spec.table + " WHERE " + spec.owner + "=? ORDER BY case_code", owner);
        for (var row : rows) if (row.get("contextDefinitionId") instanceof Number id)
            access.require("RULE", id.longValue(), "view");
        return rows;
    }

    /**
     * 从业务对象中提取允许迁移且非空的字段。
     *
     * @param value 原业务记录
     * @param allowed 可导出的属性名
     * @return 仅含允许属性的配置
     */
    private static Map<String,Object> fields(Object value, List<String> allowed) {
        var obj = JSON.parseObject(JSON.toJSONString(value));
        Map<String,Object> result = new LinkedHashMap<>();
        for (String key : allowed) if (obj.get(key) != null) result.put(key, obj.get(key));
        return result;
    }

    /**
     * 附属配置与目标的比较结果，为再次确认时识别并发修改保留证据。
     *
     * @param fields 需要新增或更新的附属项说明
     * @param stamp 本次涉及的目标配置摘要
     */
    record Review(List<String> fields, String stamp) { }

    /**
     * 仅核对包内附属配置，保留目标环境独立新增的条目。
     *
     * @param resource 当前迁移资源及引用描述
     * @param targetId 目标资源主键
     * @param ids 已解析的源键到目标主键映射
     * @return 本包涉及的变更项和当前目标摘要
     */
    Review review(TransferBundle.Resource resource, long targetId, Map<String, Long> ids) {
        return review(resource, targetId, ids, false);
    }

    /**
     * 按需锁定目标附属记录后比较，未配置附属项时无需访问目标。
     *
     * @param resource 当前迁移资源及引用描述
     * @param targetId 目标资源主键
     * @param ids 已解析的源键到目标主键映射
     * @param lock 是否为后续写入锁定目标记录
     * @return 附属差异与确认标记
     */
    Review review(TransferBundle.Resource resource, long targetId, Map<String, Long> ids, boolean lock) {
        if (resource.pageSettings().isEmpty()) return new Review(List.of(), "");
        TransferResourceType type = TransferKey.parse(resource.key()).type();
        if (lock) lockSettings(type, targetId);
        return review(resource, type, ids, export(new TransferKey(type, targetId)));
    }

    /**
     * 对同一资源的附属配置执行当前锁读，发现事务快照已过期时拒绝覆盖。
     *
     * @param type 迁移资源类型
     * @param owner 目标资源主键
     */
    private void lockSettings(TransferResourceType type, long owner) {
        // A REPEATABLE READ snapshot can predate a separately edited case. Take a current
        // read on the same owner range before trusting the snapshot used by the import.
        String query;
        if (type == TransferResourceType.RULE) {
            query = "SELECT id,scenario_name,description,request_json,response_json,expectation_json,business_code_path,"
                    + "sort_order,include_in_doc,status FROM rule_api_doc_scenario WHERE definition_id=?";
        } else if (type == TransferResourceType.PROJECT) {
            query = "SELECT id,auth_code,auth_name,auth_type,config_json,access_policy_json,async_access_log_enabled,"
                    + "token_ttl_seconds,token_grace_seconds,status FROM rule_project_auth WHERE project_id=?";
        } else {
            var spec = CASES.get(type);
            if (spec == null) throw new IllegalArgumentException("该资源不支持附属配置：" + type);
            query = "SELECT id,case_code,case_name,params_json,expected_json"
                    + (type == TransferResourceType.VARIABLE ? ",context_definition_id" : "")
                    + " FROM " + spec.table + " WHERE " + spec.owner + "=?";
        }
        query += " ORDER BY id";
        var snapshot = jdbc.queryForList(query, owner);
        if (!snapshot.equals(jdbc.queryForList(query + " FOR UPDATE", owner)))
            throw new IllegalArgumentException("目标附属配置已变化，请重新预检");
    }

    /**
     * 按来源中实际出现的附属项比较差异，先映射上下文规则，再计算已核对目标状态的摘要。
     *
     * @param resource 当前迁移资源及引用描述
     * @param type 迁移资源类型
     * @param ids 上下文规则的源键到目标主键映射
     * @param current 目标已有附属记录
     * @return 待新增或更新的附属项及目标摘要
     */
    private static Review review(TransferBundle.Resource resource, TransferResourceType type, Map<String,Long> ids,
                                 List<Map<String,Object>> current) {
        String key = type == TransferResourceType.PROJECT ? "authCode" : type == TransferResourceType.RULE ? "scenarioName" : "code";
        String label = type == TransferResourceType.PROJECT ? "项目鉴权" : "固定用例";
        var changes = new ArrayList<String>();
        var reviewed = new TreeMap<String,Object>();
        for (var raw : resource.pageSettings()) {
            var row = new LinkedHashMap<>(raw);
            var prior = existing(row, current, key);
            String code = (String) row.get(key);
            if (reviewed.containsKey(code)) throw new IllegalArgumentException("迁移包附属配置标识重复：" + code);
            reviewed.put(code, prior);
            boolean comparable = true;
            if (row.get("contextDefinitionId") != null) {
                Long mapped = ids.get("RULE:" + row.get("contextDefinitionId"));
                comparable = mapped != null;
                row.put("contextDefinitionId", mapped);
            }
            if (prior == null || !comparable || !sameSetting(prior, row)) {
                changes.add((prior == null ? "新增" : "更新") + label + " · " + code);
            }
        }
        return new Review(List.copyOf(changes), Sha256Digests.text(CanonicalJson.write(reviewed)));
    }

    /**
     * 比较附属字段，JSON 字段忽略纯格式差异，数字允许同文本的不同数值类型。
     *
     * @param left 目标原记录
     * @param right 待写入记录
     * @return 两侧属性内容等价时为 true
     */
    private static boolean sameSetting(Map<String,Object> left, Map<String,Object> right) {
        var keys = new HashSet<>(left.keySet());
        keys.addAll(right.keySet());
        for (String key : keys) {
            Object a = left.get(key), b = right.get(key);
            if (Objects.equals(a, b)) continue;
            if (key.endsWith("Json") && a instanceof String x && b instanceof String y && CanonicalJson.sameDocument(x, y)) continue;
            if (a instanceof Number && b instanceof Number && a.toString().equals(b.toString())) continue;
            return false;
        }
        return true;
    }

    /**
     * 按真实目标授权写入鉴权、场景及固定用例，内容一致则跳过，保留目标独有条目。
     *
     * @param resource 当前迁移资源及引用描述
     * @param ids 来源资源和上下文规则的目标主键映射
     * @param overwrite 是否允许覆盖已有内容
     * @param bindings 目标环境提供的本机配置绑定
     * @param newlyCreated 主记录是否由本次导入新建
     */
    void apply(TransferBundle.Resource resource, Map<String,Long> ids, boolean overwrite, TransferInstallationBindings.Profile bindings, boolean newlyCreated) {
        TransferKey key = TransferKey.parse(resource.key());
        Long owner = ids.get(resource.key());
        if (owner == null || owner <= 0) throw new IllegalArgumentException("附属配置缺少目标资源：" + key.value());
        access.require(key.type().name(), owner, "view");
        var current = export(new TransferKey(key.type(), owner));
        if (review(resource, key.type(), ids, current).fields().isEmpty()) return;
        if (!newlyCreated) access.requirePermission(key.type().name(), owner, "transfer:overwrite");
        access.requirePermission(key.type().name(), owner, "transfer:import");
        access.requirePermission(key.type().name(), owner, key.type().permissionModule + ":upload");
        if (key.type() != TransferResourceType.PROJECT) access.require(key.type().name(), owner, "edit");
        for (var raw : resource.pageSettings()) {
            var row = new LinkedHashMap<>(raw);
            if (key.type() == TransferResourceType.PROJECT) {
                importAuth(owner, row, current, overwrite, key.value(), bindings);
            } else if (key.type() == TransferResourceType.RULE) {
                importScenario(owner, row, current, overwrite);
            } else {
                var spec = CASES.get(key.type());
                if (spec == null) throw new IllegalArgumentException("该资源不支持附属配置：" + key.type());
                Object source = row.get("contextDefinitionId");
                if (source != null) {
                    Long target = ids.get("RULE:" + source);
                    if (spec.resource != TestResource.VARIABLE || target == null)
                        throw new IllegalArgumentException("变量固定用例需要同时导入其上下文规则");
                    row.put("contextDefinitionId", target);
                }
                var candidate = JSON.parseObject(JSON.toJSONString(row), TestDataCatalog.ResourceCase.class);
                var existing = existing(row, current, "code");
                if (existing != null && sameSetting(existing, row)) continue;
                requireAction(existing, overwrite, candidate.code());
                Long id = existing == null ? null : jdbc.queryForObject("SELECT id FROM " + spec.table
                        + " WHERE " + spec.owner + "=? AND case_code=?", Long.class, owner, candidate.code());
                cases.saveCase(spec.resource, owner, id, candidate);
            }
        }
    }

    /**
     * 按鉴权编码区分新增和更新，新建时使用目标环境凭据，已有记录要求明确覆盖。
     *
     * @param owner 目标资源主键
     * @param row 待迁移项目鉴权
     * @param current 目标项目已有鉴权列表
     * @param overwrite 是否允许覆盖已有内容
     * @param projectKey 用于本机凭据绑定的来源项目键
     * @param bindings 目标环境提供的本机配置绑定
     */
    private void importAuth(long owner, Map<String,Object> row, List<Map<String,Object>> current, boolean overwrite,
                            String projectKey, TransferInstallationBindings.Profile bindings) {
        requireFields(row, AUTH);
        var existing = existing(row, current, "authCode");
        if (existing != null && sameSetting(existing, row)) return;
        var request = JSON.parseObject(JSON.toJSONString(row), ProjectAuthSaveRequest.class);
        requireAction(existing, overwrite, request.getAuthCode());
        access.requirePermission("PROJECT", owner, existing == null ? "project-auth:create" : "project-auth:edit");
        if (existing == null) {
            if ("BASIC".equals(request.getAuthType())) {
                request.setIdentifier("basic_" + UUID.randomUUID());
                request.setSecret(UUID.randomUUID().toString());
            }
            bindings.bindAuth(projectKey, request);
            auth.createAuth(owner, request);
        } else {
            Long target = auth.listAuths(owner).stream().filter(item -> request.getAuthCode().equals(item.getAuthCode()))
                    .findFirst().orElseThrow().getId();
            auth.updateAuth(owner, target, request);
        }
    }

    /**
     * 检查规则场景字段后按手工响应方式保存，内容相同时复用原场景。
     *
     * @param owner 目标资源主键
     * @param row 待导入的规则场景
     * @param current 当前场景列表
     * @param overwrite 是否允许覆盖已有内容
     */
    private void importScenario(long owner, Map<String,Object> row, List<Map<String,Object>> current, boolean overwrite) {
        requireFields(row, SCENARIO);
        var existing = existing(row, current, "scenarioName");
        if (existing != null && sameSetting(existing, row)) return;
        var request = JSON.parseObject(JSON.toJSONString(row), ApiDocScenarioSaveRequest.class);
        request.setResponseSource("MANUAL");
        requireAction(existing, overwrite, request.getScenarioName());
        if (existing == null) scenarios.create(owner, request);
        else {
            Long target = scenarios.listByDefinition(owner).stream()
                    .filter(item -> request.getScenarioName().equals(item.getScenarioName())).findFirst().orElseThrow().getId();
            scenarios.update(owner, target, request);
        }
    }

    /**
     * 在已有附属项中查找具有相同标识值的记录。
     *
     * @param row 待导入记录
     * @param current 现有附属记录
     * @param key 本类附属配置的标识字段名
     * @return 匹配到的目标记录，未找到为 null
     */
    private static Map<String,Object> existing(Map<String,Object> row, List<Map<String,Object>> current, String key) {
        Object value = row.get(key);
        if (!(value instanceof String text) || text.isBlank()) throw new IllegalArgumentException("附属配置缺少 " + key);
        return current.stream().filter(item -> value.equals(item.get(key))).findFirst().orElse(null);
    }

    /**
     * 目标已有同标识记录时强制检查覆盖意图。
     *
     * @param existing 当前目标配置，新增时为空
     * @param overwrite 是否允许覆盖已有内容
     * @param label 出错时定位的附属配置名称
     */
    private static void requireAction(Map<String,Object> existing, boolean overwrite, String label) {
        if (existing != null && !overwrite) throw new IllegalArgumentException("附属配置内容冲突：" + label);
    }

    /**
     * 导入前拒绝清单未允许的额外字段。
     *
     * @param data 待保存的附属配置
     * @param fields 允许写入的字段集合
     */
    private static void requireFields(Map<String,Object> data, List<String> fields) {
        if (!fields.containsAll(data.keySet())) throw new IllegalArgumentException("附属配置含有不支持的字段");
    }
}
