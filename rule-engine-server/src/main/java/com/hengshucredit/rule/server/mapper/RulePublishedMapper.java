package com.hengshucredit.rule.server.mapper;

import com.hengshucredit.rule.model.entity.RulePublished;
import com.hengshucredit.rule.server.openapi.PublishedOpenApiContract;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface RulePublishedMapper extends BaseMapper<RulePublished> {

    @Update("UPDATE rule_published SET open_api_config_json = #{openApiConfigJson} "
            + "WHERE definition_id = #{definitionId}")
    int updateOpenApiConfigByDefinitionId(@Param("definitionId") Long definitionId,
                                          @Param("openApiConfigJson") String openApiConfigJson);

    String GLOBAL_SCOPE = "COALESCE(d.project_id,0)=0 AND d.scope='GLOBAL'";
    String PUBLICATION_COLUMNS = "p.id,p.rule_code,p.definition_id,p.revision_id,p.artifact_id,p.artifact_digest,"
            + "p.project_code,p.version,p.model_type,p.compiled_script,p.compiled_type,p.model_json,p.open_api_config_json,"
            + "p.status,p.publish_by,p.publish_time,p.offline_time";
    String GLOBAL_DEFINITION = "SELECT d.id FROM rule_definition d WHERE " + GLOBAL_SCOPE;
    String PROJECT_OR_LINKED_GLOBAL = "SELECT d.id FROM rule_definition d WHERE d.project_id = {0} OR ("
            + GLOBAL_SCOPE + " AND EXISTS (SELECT 1 FROM rule_definition_ref r WHERE r.definition_id=d.id AND r.project_id={0}))";

    static LambdaQueryWrapper<RulePublished> restrictToProject(
            LambdaQueryWrapper<RulePublished> query, Long projectId) {
        if (projectId == null || projectId <= 0) return query.apply("1=0");
        return query.apply("definition_id IN (" + PROJECT_OR_LINKED_GLOBAL + ")", projectId);
    }

    static LambdaQueryWrapper<RulePublished> restrictToExecutionProject(LambdaQueryWrapper<RulePublished> query, Long projectId) {
        return projectId == null || projectId == 0
                ? query.inSql(RulePublished::getDefinitionId, GLOBAL_DEFINITION)
                : restrictToProject(query, projectId);
    }

    /** 与发布记录同时读取定义真实归属，禁止使用可变项目编码或凭据的管理归属判权。 */
    @Select("SELECT " + PUBLICATION_COLUMNS + ",COALESCE(d.project_id,0) AS project_id FROM rule_published p "
            + "JOIN rule_definition d ON d.id=p.definition_id "
            + "LEFT JOIN rule_project owner ON owner.id=d.project_id AND owner.status=1 "
            + "WHERE p.rule_code=#{ruleCode} AND p.status=1 AND ((" + GLOBAL_SCOPE
            + ") OR (d.scope='PROJECT' AND d.project_id>0 AND owner.id IS NOT NULL)) LIMIT 1")
    PublishedOpenApiContract selectInstitutionPublication(@Param("ruleCode") String ruleCode);

    @Select("SELECT " + PUBLICATION_COLUMNS + " "
            + "FROM rule_published p WHERE p.rule_code = #{ruleCode} AND p.status = 1 "
            + "AND p.definition_id IN (SELECT d.id FROM rule_definition d WHERE d.project_id = #{projectId} OR ("
            + GLOBAL_SCOPE + " AND EXISTS (SELECT 1 FROM rule_definition_ref r "
            + "WHERE r.definition_id = d.id AND r.project_id = #{projectId}))) LIMIT 1")
    PublishedOpenApiContract selectOpenApiContract(@Param("projectId") Long projectId,
                                                   @Param("ruleCode") String ruleCode);
}
