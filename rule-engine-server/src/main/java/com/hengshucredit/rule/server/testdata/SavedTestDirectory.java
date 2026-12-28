package com.hengshucredit.rule.server.testdata;

import com.hengshucredit.rule.server.security.ConsoleDataPermissionHandler;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 用例目录直接投影各模块保存的记录，更新、删除和项目授权即时生效。 */
@Service
@RequiredArgsConstructor
class SavedTestDirectory {
    private final JdbcTemplate jdbc;
    private final ConsoleDataPermissionHandler permissions;
    private final ConsoleProjectAccess projects;

    /**
     * 合并不同模块的可见用例和默认样例，再按资源、范围及关键字分页。
     *
     * @param filter 可选资源类型
     * @param keyword 资源或用例检索词
     * @param page 从1开始的页码
     * @param pageSize 每页期望条数
     * @param scope 作用范围筛选
     * @param projectId 可选项目筛选
     * @return 命中记录与总条数，单页最多500条
     */
    Map<String,Object> list(TestResource filter, String keyword, int page, int pageSize, String scope, Long projectId) {
        String union = query(filter,false);
        String where = " WHERE (name LIKE ? OR resourceName LIKE ? OR code LIKE ? OR caseCode LIKE ?)";
        String search = "%"+keyword.trim()+"%";
        List<Object> args = new ArrayList<>(List.of(search,search,search,search));
        if (scope != null && !scope.isBlank()) { where += " AND scope=?"; args.add(scope); }
        if (projectId != null) { where += " AND projectId=?"; args.add(projectId); }
        Long total = jdbc.queryForObject("SELECT COUNT(*)"+union+where, Long.class,args.toArray());
        int size = Math.max(1, Math.min(500, pageSize));
        args.add(size);
        args.add((long)size * (Math.max(1,page)-1));
        var rows = jdbc.queryForList("SELECT *"+union+where+" ORDER BY source='CASE' DESC,source='DEFAULT',type,ownerId DESC,source,id LIMIT ? OFFSET ?",args.toArray());
        return Map.of("records",rows,"total",total == null ? 0 : total);
    }

    /**
     * 根据资源、来源和样例标识重新读取原始输入，移除或不可见时拒绝使用。
     *
     * @param type 测试样例所属资源类型
     * @param source 样例来源分类
     * @param owner 测试用例所属资源主键
     * @param id 来源内的样例标识
     * @return 当前保存的样例参数 JSON
     */
    String sample(TestResource type,String source,long owner,String id) {
        var rows = jdbc.queryForList("SELECT paramsJson"+query(type,true)+" WHERE source=? AND ownerId=? AND id=?",
                String.class,source,owner,id);
        if (rows.size()!=1 || rows.get(0)==null) throw new IllegalArgumentException("样例已移除或当前范围不可访问");
        return rows.get(0);
    }

    /**
     * 按资源类型组合固定用例、工作区、默认输入和历史版本样例，统一应用授权条件。
     *
     * @param filter 需要枚举的资源类型，空时遍历全部
     * @param includeSample 是否同时读取样例输入正文
     * @return 可用于列表和精确查询的联合子查询
     */
    private String query(TestResource filter,boolean includeSample) {
        List<String> sources = new ArrayList<>();
        for (TestResource type : TestResource.values()) {
            if (filter != null && filter != type) continue;
            if (type.cases != null) sources.add(source(includeSample,type, "CASE", "c.id", type == TestResource.RULE ? "c.scenario_name" : "c.case_name",
                    "JOIN "+type.cases+" c ON c."+type.owner+"=r.id", "1=1"));
            String defaults = switch (type) {
                case FUNCTION -> "JSON_CONTAINS_PATH(IF(JSON_VALID(r.params_json),r.params_json,NULL),'one','$[*].example')";
                case RULE -> "1=1";
                case VARIABLE -> TestResource.TESTABLE_VARIABLE;
                case MODEL -> "NOT COALESCE(("+hasSample("r.model_config","testParams")+"),FALSE)";
                case API -> "r.test_sample_params IS NULL OR JSON_TYPE(r.test_sample_params)<>'OBJECT'";
            };
            if (type == TestResource.FUNCTION) {
                sources.add(source(includeSample,type,"FUNCTION_SAMPLE","r.id","'函数参数样例'","",defaults));
            } else {
                sources.add(source(includeSample,type,"DEFAULT","r.id","'默认测试输入'","",defaults));
            }
            switch (type) {
                case MODEL -> {
                    sources.add(source(includeSample,type,"MODEL_SAMPLE","r.id","'模型测试参数'","",hasSample("r.model_config","testParams")));
                    sources.add(source(includeSample,type,"MODEL_VERSION","v.version","CONCAT('模型 v',v.version,' 测试参数')",
                            "JOIN rule_model_version v ON v.model_id=r.id",hasSample("v.model_config","testParams")+" AND ("+permissions.predicate("rule_model_version","v")+")"));
                }
                case API -> {
                    sources.add(source(includeSample,type,"API_SAMPLE","r.id","'接口测试样例'","","JSON_TYPE(r.test_sample_params)='OBJECT'"));
                    sources.add(source(includeSample,type,"API_NAMED","s.sampleId","s.sampleName",
                            "JOIN JSON_TABLE(r.execution_config,'$.samples[*]' COLUMNS(idx FOR ORDINALITY,sampleId VARCHAR(128) PATH '$.id',"
                                    +"sampleName VARCHAR(256) PATH '$.name')) s ON TRUE","s.sampleId IS NOT NULL"));
                }
                case RULE -> {
                    sources.add(source(includeSample,type,"DESIGN","r.id","'评分卡工作区样例'",
                            "JOIN rule_definition_content d ON d.definition_id=r.id", "r.model_type='SCORE' AND "+hasSample("d.model_json","testParams")));
                    var scope = projects.current();
                    String owner = scope == null || scope.globalCan("account:cross-record-view") ? "1=1"
                            : "v.actor_user_id="+scope.userId();
                    sources.add(source(includeSample,type,"REVISION","v.id","CONCAT('评分卡修订 ',v.revision_no,' 样例')",
                            "JOIN rule_revision v ON v.definition_id=r.id","r.model_type='SCORE' AND v.state<>'DELETED' AND ("
                                    +owner+") AND "+hasSample("v.model_json","testParams")));
                }
                default -> { }
            }
        }
        List<String> drafts = new ArrayList<>();
        for (TestResource type : List.of(TestResource.API,TestResource.MODEL,TestResource.FUNCTION)) {
            if ((filter == null || filter == type) && useWorkspace(type)) drafts.add(workspace(type));
        }
        String with = drafts.isEmpty() ? "" : "WITH "+String.join(",",drafts)+" ";
        return " FROM ("+with+String.join(" UNION ALL ",sources)+") entries";
    }

    /**
     * 判断当前账户能否使用接口、模型或函数的个人编辑内容。
     *
     * @param type 测试样例所属资源类型
     * @return 是否应以工作区投影替代直接读取生效行
     */
    private boolean useWorkspace(TestResource type) {
        String permission = switch (type) {
            case API -> "datasource:edit";
            case MODEL -> "model:edit";
            case FUNCTION -> "function:edit";
            default -> null;
        };
        if (permission == null) return false;
        var scope = projects.current();
        return scope != null && scope.userId() != null && (scope.can(permission)
                || type == TestResource.FUNCTION && scope.can("builtin-function:edit"));
    }

    // 与模块编辑入口一致：只合并当前账户有权编辑的活动草稿，已提交/历史版本按生效记录展示。
    /**
     * 将本人的编辑中草稿与可见生效记录合并成独立数据源，供样例目录提取配置。
     *
     * @param type 测试样例所属资源类型
     * @return 按资源命名的公共表表达式
     */
    private String workspace(TestResource type) {
        String projection = switch (type) {
            case API -> "r.datasource_id,r.api_name,r.api_code,"+draftField("execution_config","executionConfig")+","+draftField("test_sample_params","testSampleParams");
            case MODEL -> "r.scope,r.project_id,r.model_name,r.model_code,"+draftField("model_config","modelConfig");
            case FUNCTION -> "r.scope,r.project_id,r.built_in,r.func_name,r.func_code,"+draftField("params_json","paramsJson");
            default -> throw new IllegalArgumentException("资源不支持工作区样例");
        };
        return "workspace_"+type+" AS (SELECT r.id,r.status,"+projection+" FROM "+type.table+" r "
                +"LEFT JOIN governance_approval_request g ON g.active_resource_key=CONCAT('"+type.accessType+":',r.id)"
                +" AND g.status='EDITING' AND g.actor_user_id="+projects.current().userId()
                +" AND ("+permissions.forMutation(() -> permissions.predicate(type.table,"r"))+")"
                // MySQL 8 的 JSON_TABLE 需要已物化的单一来源列；禁止合并含草稿和生效配置的派生表。
                +" WHERE r.status>=0 AND ("+permissions.predicate(type.table,"r")+") LIMIT 18446744073709551615)";
    }

    /**
     * 在草稿覆盖列中区分缺失与显式清空，只有缺失时才沿用生效值。
     *
     * @param column 资源表中保存原配置的列
     * @param key 样例配置中的属性名
     * @return 带原始列别名的条件表达式
     */
    private String draftField(String column,String key) {
        String field = "JSON_EXTRACT(g.draft_snapshot_json,'$."+key+"')";
        return "CASE WHEN g.id IS NULL OR "+field+" IS NULL THEN r."+column
                +" WHEN JSON_TYPE("+field+")='NULL' THEN NULL ELSE JSON_UNQUOTE("+field+") END AS "+column;
    }
    /**
     * 为单种样例来源统一输出资源、项目与样例标识，按需读取输入内容。
     *
     * @param includeSample 是否同时读取样例输入正文
     * @param type 测试样例所属资源类型
     * @param source 内置来源类别
     * @param id 来源内的主键表达式
     * @param name 显示名称表达式
     * @param join 关联原始数据的连接片段
     * @param filter 该来源特有的筛选条件
     * @return 可参与目录合并的单段查询
     */
    private String source(boolean includeSample,TestResource type,String source,String id,String name,String join,String filter) {
        String payload = !includeSample ? "" : ","+switch (source) {
            case "MODEL_SAMPLE" -> "JSON_UNQUOTE(JSON_EXTRACT(r.model_config,'$.testParams'))";
            case "MODEL_VERSION" -> "JSON_UNQUOTE(JSON_EXTRACT(v.model_config,'$.testParams'))";
            case "DESIGN" -> "JSON_UNQUOTE(JSON_EXTRACT(d.model_json,'$.testParams'))";
            case "REVISION" -> "JSON_UNQUOTE(JSON_EXTRACT(v.model_json,'$.testParams'))";
            case "API_SAMPLE" -> "CAST(r.test_sample_params AS CHAR CHARACTER SET utf8mb4)";
            case "API_NAMED" -> "JSON_EXTRACT(r.execution_config,CONCAT('$.samples[',s.idx-1,'].params'))";
            default -> "NULL";
        }+" AS paramsJson";
        String owner = type == TestResource.API ? "ds" : "r";
        String parent = type == TestResource.API ? " JOIN rule_external_datasource ds ON ds.id=r.datasource_id AND ds.status>=0" : "";
        return "SELECT '"+type+"' AS type,'"+source+"' AS source, CAST("+id+" AS CHAR CHARACTER SET utf8mb4) COLLATE utf8mb4_unicode_ci AS id,"
                +name+" COLLATE utf8mb4_unicode_ci AS name,r.id AS ownerId,r."+type.label+" AS resourceName,r."+type.code+" AS code,"
                +owner+".scope AS scope,"+owner+".project_id AS projectId,p.project_name AS projectName"
                +type.catalogColumns("CASE".equals(source))+payload
                +" FROM "+(useWorkspace(type) ? "workspace_"+type : type.table)+" r "+parent+" LEFT JOIN rule_project p ON p.id="+owner+".project_id "+join+" WHERE r.status>=0 AND ("+permissions.predicate(type.table,"r")+") AND ("+filter+")";
    }
    /**
     * 检查合法 JSON 中的样例字段是否保存了非空对象或文本。
     *
     * @param column 资源表中保存原配置的列
     * @param key 样例配置中的属性名
     * @return 可直接用于样例筛选的条件
     */
    private String hasSample(String column,String key) {
        String value = "JSON_EXTRACT(IF(JSON_VALID("+column+"),"+column+",NULL),'$."+key+"')";
        return "JSON_TYPE("+value+") IN ('OBJECT','STRING') AND JSON_UNQUOTE("+value+")<>''";
    }
}
