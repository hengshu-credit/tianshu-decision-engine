package com.hengshucredit.rule.server.testdata;

import com.fasterxml.jackson.databind.JsonNode;
import com.hengshucredit.rule.server.artifact.Sha256Digests;
import com.hengshucredit.rule.server.security.ConsoleDataPermissionHandler;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import com.hengshucredit.rule.server.security.ConsoleResourceAccess;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import java.util.*;

/** 管理可见的生成规则、固定测试用例和示例字段绑定。查询与保存均按原始资源主键核对项目和权限。 */
@Service
@RequiredArgsConstructor
public class TestDataCatalog {
    private final JdbcTemplate jdbc;
    private final ConsoleDataPermissionHandler policy;
    private final ConsoleResourceAccess access;
    private final ConsoleProjectAccess projects;

    /**
     * 显式选择生成规则时核实查看权限、项目与值类型。
     *
     * @param ruleId 可选的生成规则主键
     * @param type 目标字段声明类型
     * @param projectId 所属项目主键，全局资源为空
     * @return 未指定规则或规则适用于目标字段时为真
     */
    public boolean compatible(Long ruleId,String type,Long projectId) {
        if (ruleId == null) return true;
        requireRule(ruleId,"view");
        return jdbc.queryForList("SELECT value_type FROM rule_mock_rule WHERE id=? AND (project_id IS NULL OR project_id=?)",String.class,ruleId,projectId)
                .contains(MockRule.group(type));
    }

    /**
     * 为可绑定的固定用例构造统一投影，规则场景额外要求启用。
     *
     * @param kind 固定目录声明的资源类型
     * @param includeInput 是否读取实际测试参数
     * @return 带资源可见条件的用例查询
     */
    private String exampleSource(TestResource kind, boolean includeInput) {
        if (kind.cases == null) throw new IllegalArgumentException("该资源没有固定测试用例");
        String owner = kind == TestResource.API ? "ds" : "r";
        String input = kind == TestResource.RULE ? "JSON_EXTRACT(c.request_json,'$.params')" : "c.params_json";
        return "SELECT '"+kind+"' AS type,CAST(c.id AS CHAR) AS id,r."+kind.label+" COLLATE utf8mb4_unicode_ci AS resourceName,"
                +"r."+kind.code+" COLLATE utf8mb4_unicode_ci AS code,"
                +(kind == TestResource.RULE ? "NULL" : "c.case_code COLLATE utf8mb4_unicode_ci")+" AS caseCode,"
                +(kind == TestResource.RULE ? "c.scenario_name" : "c.case_name")+" COLLATE utf8mb4_unicode_ci AS name,"
                +owner+".scope COLLATE utf8mb4_unicode_ci AS scope,"+owner+".project_id AS projectId"
                +(includeInput ? ",CAST("+input+" AS CHAR CHARACTER SET utf8mb4) AS paramsJson" : "")
                +" FROM "+kind.table+" r JOIN "+kind.cases+" c ON c."+kind.owner+"=r.id"
                +(kind == TestResource.API ? " JOIN rule_external_datasource ds ON ds.id=r.datasource_id AND ds.status>=0" : "")
                +" WHERE r.status>=0 AND "+visible(kind)+(kind == TestResource.RULE ? " AND c.status=1" : "");
    }

    private static final String EXAMPLE_SCOPE = "(scope='GLOBAL' OR (scope='PROJECT' AND projectId=? AND projectId>0))";

    /**
     * 在目标项目和全局范围内跨模块查询可用固定用例。
     *
     * @param projectId 所属项目主键，全局资源为空
     * @param keyword 资源或用例检索词
     * @param page 从1开始的页码
     * @return 每页20条的候选用例与总数
     */
    Map<String,Object> exampleCases(Long projectId, String keyword, int page) {
        var sources = Arrays.stream(TestResource.values()).filter(kind -> kind.cases != null)
                .map(kind -> exampleSource(kind,false)).toList();
        String from = " FROM ("+String.join(" UNION ALL ",sources)+") cases_ WHERE "+EXAMPLE_SCOPE
                +" AND (name LIKE ? OR resourceName LIKE ? OR code LIKE ? OR caseCode LIKE ?)";
        String search = "%"+keyword.trim()+"%";
        long offset = 20L*(Math.max(1,page)-1);
        return Map.of("total",Objects.requireNonNullElse(jdbc.queryForObject("SELECT COUNT(*)"+from,Long.class,projectId,search,search,search,search),0L),
                "records",jdbc.queryForList("SELECT type,id,resourceName,name,code,caseCode,scope,projectId"+from+" ORDER BY type,name,id LIMIT 20 OFFSET ?",
                        projectId,search,search,search,search,offset));
    }

    /**
     * 从原资源读取可用用例，停用、删除或越权时拒绝读取。
     *
     * @param kind 固定目录声明的资源类型
     * @param id 固定测试用例主键
     * @param projectId 所属项目主键，全局资源为空
     * @return 资源名、用例名及输入参数
     */
    Map<String,Object> exampleCase(TestResource kind, long id, Long projectId) {
        var rows = jdbc.queryForList("SELECT name,resourceName,paramsJson,code,caseCode,scope,projectId FROM ("+exampleSource(kind,true)
                +") cases_ WHERE id=? AND "+EXAMPLE_SCOPE,Long.toString(id),projectId);
        if (rows.size()!=1) throw new IllegalArgumentException("绑定的测试用例已停用、删除或不在可访问范围内");
        return rows.get(0);
    }

    /**
     * 按保存的用例引用和 JSON 指针定位字段，核验当前可见性与目标类型。
     *
     * @param binding 包含用例类型与主键及字段指针的JSON
     * @param type 目标字段声明类型
     * @param projectId 所属项目主键，全局资源为空
     * @return 适合填入示例的实际字段值
     */
    com.fasterxml.jackson.databind.JsonNode caseValue(String binding, String type, Long projectId) {
        var ref = MockRule.parse(binding);
        if (!ref.path("pointer").isTextual() || !ref.path("id").asText().matches("[1-9][0-9]*"))
            throw new IllegalArgumentException("请选择固定测试用例及输入字段");
        var row = exampleCase(TestResource.valueOf(ref.path("type").asText()),Long.parseLong(ref.get("id").asText()),projectId);
        var value = MockRule.parse((String) row.get("paramsJson")).at(ref.get("pointer").textValue());
        if (!MockRule.compatible(MockRule.group(type),value)) throw new IllegalArgumentException("用例输入路径不存在或类型不匹配");
        return MockRule.checked(type,value);
    }

    /**
     * 检查示例模式与生成规则、用例绑定是否互斥且类型相容。
     *
     * @param mode 字段选择的示例来源模式
     * @param ruleId 可选的生成规则主键
     * @param type 目标字段声明类型
     * @param projectId 所属项目主键，全局资源为空
     * @param caseBinding 可选的固定用例字段引用
     * @return 能否保留当前示例配置
     */
    public boolean validExample(String mode, Long ruleId, String type, Long projectId, String caseBinding) {
        if ("CASE".equals(mode)) {
            if (ruleId != null || caseBinding == null) return false;
            try { caseValue(caseBinding,type,projectId); return true; }
            catch (IllegalArgumentException invalid) { return false; }
        }
        if (mode == null) return compatible(ruleId,type,projectId);
        return switch (mode) {
            case "RULE" -> ruleId != null && compatible(ruleId,type,projectId);
            case "FIXED","AUTO","NONE" -> ruleId == null;
            default -> false;
        };
    }

    /**
     * 按账户对内置和自定义规则分别授予的查看权限查询列表。
     *
     * @return 当前用户有权使用的生成规则
     */
    List<MockRule> rules() {
        var scope = projects.current();
        return jdbc.query("SELECT m.*,p.project_name FROM rule_mock_rule m LEFT JOIN rule_project p ON p.id=m.project_id "
                +"WHERE m.project_id IS NULL OR p.status>=0 ORDER BY m.project_id IS NULL, m.seed_key IS NULL DESC,m.id DESC", (rs,i) ->
                new MockRule(rs.getLong("id"),rs.getString("name"),rs.getString("value_type"),rs.getString("match_names"),
                        rs.getString("generator"),rs.getString("config_json"),rs.getString("seed_key") != null,
                        rs.getObject("project_id",Long.class),rs.getString("project_name"))).stream()
                .filter(rule -> scope == null || scope.can((rule.builtin() ? "builtin-mock" : "mock") + ":view",rule.projectId())).toList();
    }
    /**
     * 按真实项目和内置标记决定所需权限，防止混用规则管理能力。
     *
     * @param id 生成规则主键
     * @param action 需要校验的资源操作
     */
    void requireRule(long id, String action) {
        if (projects.current() == null) return;
        var rules = jdbc.queryForList("SELECT project_id,seed_key FROM rule_mock_rule WHERE id=?",id);
        if (rules.isEmpty()) throw new IllegalArgumentException("生成规则不存在");
        var rule = rules.get(0);
        Long project = rule.get("project_id") instanceof Number value ? value.longValue() : null;
        projects.requirePermission((rule.get("seed_key") == null ? "mock:" : "builtin-mock:") + action,project);
    }

    /**
     * 从已授权的规则中选出项目专属与全局条目。
     *
     * @param projectId 所属项目主键，全局资源为空
     * @return 适用于当前项目的生成规则
     */
    List<MockRule> rulesForProject(Long projectId) {
        return rules().stream().filter(rule -> rule.projectId() == null || rule.projectId().equals(projectId)).toList();
    }
    /**
     * 保存前验证项目和参数，带参数的 Faker 配置实际试生成，已有规则不得改变字段类型。
     *
     * @param id 生成规则主键，新建时为空
     * @param rule 待校验或保存的生成规则
     * @return 实际写入的规则主键
     */
    @Transactional
    public long saveRule(Long id, MockRule rule) {
        Long projectId = rule.projectId();
        if (projectId != null && (projectId <= 0 || jdbc.queryForList("SELECT id FROM rule_project WHERE id=? AND status>=0",Long.class,projectId).isEmpty()))
            throw new IllegalArgumentException("请选择有效的所属项目");
        if (id == null) projects.requirePermission("mock:create",projectId);
        else requireRule(id,"edit");
        rule.validate();
        // 带参数的配置在落库前走同一条执行路径，避免把无效区间或不匹配的返回格式绑定到字段。
        if ("FAKER".equals(rule.generator()) && MockRule.parse(rule.configJson()).path("args").size() > 0) rule.sample();
        if (id == null) {
            var key = new org.springframework.jdbc.support.GeneratedKeyHolder();
            jdbc.update(connection -> {
                var insert = connection.prepareStatement("INSERT INTO rule_mock_rule (name,value_type,match_names,generator,config_json,project_id) VALUES (?,?,?,?,?,?)", new String[]{"id"});
                insert.setString(1, rule.name());
                insert.setString(2, rule.valueType());
                insert.setString(3, rule.matchNames());
                insert.setString(4, rule.generator());
                insert.setString(5, rule.configJson());
                insert.setObject(6, projectId);
                return insert;
            }, key);
            if (key.getKey() == null) throw new IllegalStateException("未取得生成规则主键");
            return key.getKey().longValue();
        } else {
            var types = jdbc.queryForList("SELECT value_type FROM rule_mock_rule WHERE id=? AND project_id <=> ? FOR UPDATE",String.class,id,projectId);
            if (types.isEmpty()) throw new IllegalArgumentException("生成规则已删除");
            if (!types.get(0).equals(rule.valueType())) throw new IllegalArgumentException("已有规则的字段类型不可变，请新增规则");
            jdbc.update("UPDATE rule_mock_rule SET name=?,match_names=?,generator=?,config_json=? WHERE id=?",
                    rule.name(),rule.matchNames(),rule.generator(),rule.configJson(),id);
            return id;
        }
    }
    /**
     * 按所属项目核验删除权限，保留内置或仍被字段引用的生成规则。
     *
     * @param id 待删除的自定义生成规则主键
     */
    @Transactional
    public void removeRule(long id) {
        var owners = jdbc.queryForList("SELECT project_id FROM rule_mock_rule WHERE id=? FOR UPDATE",Long.class,id);
        if (owners.isEmpty()) throw new IllegalArgumentException("规则已删除");
        projects.requirePermission("mock:delete",owners.get(0));
        try {
            if (jdbc.update("DELETE FROM rule_mock_rule WHERE id=? AND seed_key IS NULL",id) == 0)
                throw new IllegalArgumentException("内置规则需保留，或该规则已删除");
        } catch (DataIntegrityViolationException used) { throw new IllegalArgumentException("请先解除该规则的字段绑定"); }
    }
    /**
     * 为固定的资源表别名附加行级权限限制。
     *
     * @param kind 固定目录声明的资源类型
     * @return 目录查询使用的可见性谓词
     */
    private String visible(TestResource kind) {
        return "(" + policy.predicate(kind.table,"r") + ")";
    }
    /**
     * 分页查找某类资源或其固定用例，接口归属沿用真实数据源。
     *
     * @param kind 固定目录声明的资源类型
     * @param cases 是否展开资源下的固定用例
     * @param keyword 资源或用例检索词
     * @param page 从1开始的页码
     * @param scope 可选的项目或全局范围
     * @param projectId 所属项目主键
     * @return 含总数和每页最多20项的查询结果
     */
    Map<String,Object> page(TestResource kind, boolean cases, String keyword, int page, String scope, Long projectId) {
        if (cases && kind.cases == null) throw new IllegalArgumentException("该资源使用原配置保存样例");
        String owner = kind == TestResource.API ? "ds" : "r";
        String from = " FROM " + kind.table + " r" + (kind == TestResource.API ? " JOIN rule_external_datasource ds ON ds.id=r.datasource_id AND ds.status>=0" : "")
                + " LEFT JOIN rule_project p ON p.id="+owner+".project_id";
        String name = kind == TestResource.RULE ? "c.scenario_name" : "c.case_name";
        String columns = "r.id AS ownerId,r."+kind.label+" AS resourceName,r."+kind.code+" AS code,"+owner+".scope AS scope,"+owner+".project_id AS projectId,p.project_name AS projectName"
                + kind.catalogColumns(cases);
        if (cases) {
            from += " JOIN "+kind.cases+" c ON c."+kind.owner+"=r.id";
            columns += ",CAST(c.id AS CHAR) AS id,"+name+" AS name";
        }
        boolean withCode = cases && kind != TestResource.RULE;
        String where = " WHERE "+visible(kind)+" AND r.status >= 0"
                +" AND (r."+kind.code+" LIKE ? OR r."+kind.label+" LIKE ?"+(cases ? " OR "+name+" LIKE ?" : "")
                +(withCode ? " OR c.case_code LIKE ?" : "")+")";
        if (!cases && kind == TestResource.VARIABLE) where += " AND "+TestResource.TESTABLE_VARIABLE;
        String filter = "%"+keyword.trim()+"%";
        List<Object> args = new ArrayList<>(List.of(filter,filter));
        if (cases) args.add(filter);
        if (withCode) args.add(filter);
        if (scope != null && !scope.isBlank()) { where += " AND "+owner+".scope=?"; args.add(scope); }
        if (projectId != null) { where += " AND "+owner+".project_id=?"; args.add(projectId); }
        Long total = jdbc.queryForObject("SELECT COUNT(*)"+from+where,Long.class,args.toArray());
        args.add((long)(Math.max(page,1)-1)*20);
        return Map.of("total",Objects.requireNonNullElse(total,0L),"records",jdbc.queryForList("SELECT "+columns+from+where
                +" ORDER BY "+(cases ? "c.id" : "r.id")+" DESC LIMIT 20 OFFSET ?",args.toArray()));
    }
    /**
     * 表示变量、模型或接口下的独立测试用例，按业务编码与所属资源保存。
     *
     * @param name 用例名称
     * @param code 用例编码
     * @param paramsJson 输入参数JSON对象
     * @param expectedJson 预期断言JSON数组
     * @param contextDefinitionId 变量用例可选的上下文规则主键
     * @param versionToken 上次读取的内容版本，旧客户端或迁移时可为空
     * @param contextRuleName 有权查看的上下文规则名称，仅回显
     * @param contextRuleCode 有权查看的上下文规则编码，仅回显
     */
    public record ResourceCase(String name,String code,String paramsJson,String expectedJson,Long contextDefinitionId,
                               String versionToken,String contextRuleName,String contextRuleCode) { }
    /**
     * 拒绝走专用流程的规则用例和无用例表的资源，再按所属资源检查操作权限。
     *
     * @param kind 固定目录声明的资源类型
     * @param owner 测试用例所属资源主键
     * @param action 需要校验的资源操作
     * @return 真实资源归属项目，外数接口沿用所属数据源
     */
    private Long caseAccess(TestResource kind,long owner,String action) {
        if (kind == TestResource.RULE || kind.cases == null) throw new IllegalArgumentException("请选择变量、模型或外数接口");
        access.require(kind.accessType,owner,action);
        boolean write = "edit".equals(action);
        String sql = kind == TestResource.API
                ? "SELECT ds.project_id FROM rule_external_api_config r JOIN rule_external_datasource ds ON ds.id=r.datasource_id AND ds.status>=0"
                : "SELECT r.project_id FROM "+kind.table+" r";
        sql += " WHERE r.id=? AND r.status>=0 AND "+visible(kind);
        if (write && kind == TestResource.VARIABLE) sql += " AND "+TestResource.TESTABLE_VARIABLE;
        var ids = jdbc.queryForList(sql+(write ? " FOR UPDATE" : ""),Long.class,owner);
        if (ids.isEmpty()) throw new IllegalArgumentException("测试资源已删除或不支持在线测试");
        return ids.get(0);
    }
    /**
     * 按资源和用例双重主键读取详情，避免取到其他资源的同号记录。
     *
     * @param kind 固定目录声明的资源类型
     * @param owner 测试用例所属资源主键
     * @param id 固定测试用例主键
     * @return 用例的保存内容
     */
    ResourceCase detail(TestResource kind,long owner,long id) {
        Long projectId = caseAccess(kind,owner,"view");
        var row = readCase(kind,owner,id,false);
        if (row.contextDefinitionId() == null) return row;
        var rules = jdbc.query("SELECT r.rule_name,r.rule_code FROM rule_definition r WHERE r.id=? AND r.project_id=?"
                +" AND r.scope='PROJECT' AND r.status>=0 AND "+visible(TestResource.RULE),
                (rs,i) -> new ResourceCase(row.name(),row.code(),row.paramsJson(),row.expectedJson(),row.contextDefinitionId(),
                        row.versionToken(),rs.getString(1),rs.getString(2)),row.contextDefinitionId(),projectId);
        return rules.isEmpty() ? row : rules.get(0);
    }

    /**
     * 用例表无版本列，按持久化内容生成并发校验值。将类型和双主键纳入版本，避免同内容跨资源误提交。
     *
     * @param kind 资源类型
     * @param owner 所属资源主键
     * @param id 用例主键
     * @param lock 是否在写入事务中锁定并读取最新内容
     * @return 带内容版本的用例原文
     */
    private ResourceCase readCase(TestResource kind,long owner,long id,boolean lock) {
        String sql = "SELECT case_name,case_code,params_json,expected_json,"+(kind == TestResource.VARIABLE ? "context_definition_id" : "NULL")
                +" FROM "+kind.cases+" WHERE "+kind.owner+"=? AND id=?"+(lock ? " FOR UPDATE" : "");
        var rows = jdbc.query(sql, (rs,i) -> {
            String name = rs.getString(1), code = rs.getString(2), params = rs.getString(3), expected = rs.getString(4);
            Long context = rs.getObject(5,Long.class);
            String token = Sha256Digests.text(MockRule.JSON.valueToTree(Arrays.asList(kind,owner,id,name,code,params,expected,context)).toString());
            return new ResourceCase(name,code,params,expected,context,token,null,null);
        },owner,id);
        if (rows.isEmpty()) throw new IllegalArgumentException("用例已删除或不属于该资源");
        return rows.get(0);
    }

    /**
     * 旧客户端及迁移流程未携带版本时沿用原有更新语义，编辑器传回版本时禁止覆盖他人修改。
     *
     * @param kind 资源类型
     * @param owner 所属资源主键
     * @param id 用例主键
     * @param token 读取时的版本
     */
    private void checkVersion(TestResource kind,long owner,long id,String token) {
        var current = readCase(kind,owner,id,true);
        if (token != null && !token.equals(current.versionToken()))
            throw new IllegalArgumentException("用例已修改，请刷新后再操作");
    }

    /**
     * 规则场景用请求的 params 作为示例来源，删除、停用或修改输入时与其他固定用例共用绑定核验。
     *
     * @param id 规则场景主键
     * @param requestJson 新的完整请求报文，删除或停用时为空
     */
    public void checkScenarioBindings(long id,String requestJson) {
        checkExampleBindings(TestResource.RULE,id,requestJson == null ? null : MockRule.parse(requestJson).path("params"));
    }

    /**
     * 检查已保存的示例路径仍能提供所需类型。对不可见的引用只返回占用标志，不读取路径或字段信息。
     *
     * @param kind 固定用例类型
     * @param id 已核验归属的用例主键
     * @param params 新输入，删除、停用时为空
     */
    private void checkExampleBindings(TestResource kind,long id,JsonNode params) {
        for (var target : MockFieldBindings.Target.values()) {
            String valueType = target.type == null ? "'OBJECT'" : "r."+target.type;
            String allowed = "("+policy.predicate(target.table,"r")+")";
            String sql = "SELECT CASE WHEN "+allowed+" THEN "+valueType+" END AS valueType,"
                    +" CASE WHEN "+allowed+" THEN JSON_UNQUOTE(JSON_EXTRACT(r.example_case_binding,'$.pointer')) END AS path"
                    +" FROM "+target.table+" r WHERE r.status>=0 AND r.example_mode='CASE'"
                    +" AND JSON_UNQUOTE(JSON_EXTRACT(r.example_case_binding,'$.type'))=?"
                    +" AND JSON_UNQUOTE(JSON_EXTRACT(r.example_case_binding,'$.id'))=?";
            for (var binding : jdbc.queryForList(sql,kind.name(),Long.toString(id))) {
                if (params == null) throw new IllegalArgumentException("该用例已被示例字段引用，请先解除绑定再删除或停用");
                String type = (String)binding.get("valueType");
                String path = (String)binding.get("path");
                if (type == null || path == null) throw new IllegalArgumentException("无法核对该用例的全部示例字段绑定，请联系管理员");
                JsonNode value = params.at(path);
                if (!MockRule.compatible(MockRule.group(type),value))
                    throw new IllegalArgumentException("用例输入变更会导致已绑定的示例路径缺失或类型不匹配：" + path);
                MockRule.checked(type,value);
            }
        }
    }
    /**
     * 校验编码、输入对象和断言路径及预期范围，写入变量用例前同步检查上下文规则可见性。
     *
     * @param kind 固定目录声明的资源类型
     * @param owner 测试用例所属资源主键
     * @param id 用例主键，新建时为空
     * @param row 包含输入和断言的用例配置
     * @return 新建或修改的实际用例主键
     */
    @Transactional
    public long saveCase(TestResource kind,long owner,Long id,ResourceCase row) {
        Long projectId = caseAccess(kind,owner,"edit");
        if (row.name()==null || row.name().isBlank() || row.name().length()>128 || row.code()==null || row.code().isBlank() || row.code().length()>64)
            throw new IllegalArgumentException("请填写用例名称和编码");
        var params = MockRule.parse(row.paramsJson());
        if (!params.isObject()) throw new IllegalArgumentException("输入参数必须是 JSON 对象");
        var checks = MockRule.parse(row.expectedJson());
        if (!checks.isArray() || checks.isEmpty()) throw new IllegalArgumentException("请至少配置一个预期断言");
        for (var check : checks) {
            var path = check.path("path");
            var value = check.path("value");
            String op = check.path("op").asText("");
            if (!path.isArray() || path.isEmpty() || !path.valueStream().allMatch(k -> k.isTextual() || k.isIntegralNumber())
                    || !Set.of("eq","between","reportPath").contains(op) || "eq".equals(op) && value.isMissingNode()
                    || "between".equals(op) && (!value.isArray() || value.size()!=2 || !value.get(0).isNumber()
                    || !value.get(1).isNumber() || value.get(0).decimalValue().compareTo(value.get(1).decimalValue())>0))
                throw new IllegalArgumentException("请核对断言路径、操作和预期值");
        }
        List<Object> args = new ArrayList<>(List.of(row.name(),row.code(),row.paramsJson(),row.expectedJson()));
        String fields = "case_name=?,case_code=?,params_json=?,expected_json=?";
        if (row.contextDefinitionId() != null) {
            if (kind != TestResource.VARIABLE || projectId == null || projectId <= 0)
                throw new IllegalArgumentException("只有项目变量可以绑定历史统计规则");
            access.require("RULE",row.contextDefinitionId(),"view");
            if (jdbc.queryForList("SELECT r.id FROM rule_definition r WHERE r.id=? AND r.scope='PROJECT' AND r.project_id=?"
                    +" AND r.status>=0 AND "+visible(TestResource.RULE)+" FOR UPDATE",Long.class,row.contextDefinitionId(),projectId).isEmpty())
                throw new IllegalArgumentException("历史规则与变量必须属于同一个可访问项目");
        }
        if (kind == TestResource.VARIABLE) {
            fields += ",context_definition_id=?";
            args.add(row.contextDefinitionId());
        }
        args.add(owner);
        try {
            if (id == null) {
                var key = new org.springframework.jdbc.support.GeneratedKeyHolder();
                String sql = "INSERT INTO "+kind.cases+" SET "+fields+","+kind.owner+"=?";
                jdbc.update(connection -> {
                    var insert = connection.prepareStatement(sql,new String[]{"id"});
                    for (int i=0; i<args.size(); i++) insert.setObject(i+1,args.get(i));
                    return insert;
                },key);
                if (key.getKey() == null) throw new IllegalStateException("未取得测试用例主键");
                return key.getKey().longValue();
            }
            checkVersion(kind,owner,id,row.versionToken());
            checkExampleBindings(kind,id,params);
            args.add(id);
            if (jdbc.update("UPDATE "+kind.cases+" SET "+fields+" WHERE "+kind.owner+"=? AND id=?",args.toArray())==0)
                throw new IllegalArgumentException("用例已删除或不属于该资源");
            return id;
        } catch (DuplicateKeyException duplicate) {
            throw new IllegalArgumentException("同一资源下用例编码不能重复");
        }
    }
    /**
     * 仅当原输入仍匹配时替换测试参数，保留已有断言和其他字段。
     *
     * @param kind 固定目录声明的资源类型
     * @param owner 测试用例所属资源主键
     * @param id 固定测试用例主键
     * @param params 新的输入JSON对象
     * @param original 编辑前读取的原始输入JSON
     */
    @Transactional
    public void saveCaseInput(TestResource kind,long owner,long id,String params,String original) {
        caseAccess(kind,owner,"edit");
        var input = MockRule.parse(params);
        if (!input.isObject()) throw new IllegalArgumentException("输入参数必须是 JSON 对象");
        checkVersion(kind,owner,id,null);
        checkExampleBindings(kind,id,input);
        if (jdbc.update("UPDATE "+kind.cases+" SET params_json=? WHERE "+kind.owner+"=? AND id=? AND params_json=CAST(? AS JSON)",
                params,owner,id,original)==0) throw new IllegalArgumentException("用例已修改或删除，请刷新后再保存");
    }
    /**
     * 按资源主键与用例主键同时限定删除目标，要求所属资源编辑权限。
     *
     * @param kind 固定目录声明的资源类型
     * @param owner 测试用例所属资源主键
     * @param id 固定测试用例主键
     * @param versionToken 可选的内容版本
     */
    @Transactional
    public void removeCase(TestResource kind,long owner,long id,String versionToken) {
        caseAccess(kind,owner,"edit");
        checkVersion(kind,owner,id,versionToken);
        checkExampleBindings(kind,id,null);
        if (jdbc.update("DELETE FROM "+kind.cases+" WHERE "+kind.owner+"=? AND id=?",owner,id)==0)
            throw new IllegalArgumentException("用例已删除或不属于该资源");
    }
}
