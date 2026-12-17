package com.hengshucredit.rule.server.mapper;

import com.hengshucredit.rule.model.entity.RulePublished;
import com.hengshucredit.rule.server.openapi.PublishedOpenApiContract;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/** 按规则定义的真实归属和全局关联关系限定上线规则，机构与普通项目分别读取开放接口契约。 */
@Mapper
public interface RulePublishedMapper extends BaseMapper<RulePublished> {

    /**
     * 按规则定义替换上线记录的接口契约，允许显式写入空值。
     *
     * @param definitionId 规则定义主键
     * @param openApiConfigJson 已核验的接口配置 JSON 或空值
     * @return 该规则更新影响的行数
     */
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

    /**
     * 在原查询上限定项目自有规则及显式关联的全局规则，项目无效时追加空结果条件。
     *
     * @param query 待限定的上线规则查询
     * @param projectId 已授权的正整数项目主键
     * @return 追加范围条件后的原查询对象
     */
    static LambdaQueryWrapper<RulePublished> restrictToProject(
            LambdaQueryWrapper<RulePublished> query, Long projectId) {
        if (projectId == null || projectId <= 0) return query.apply("1=0");
        return query.apply("definition_id IN (" + PROJECT_OR_LINKED_GLOBAL + ")", projectId);
    }

    /**
     * 按执行上下文收窄查询。空项目或零仅查全局定义，有效项目同时考虑显式关联。
     *
     * @param query 调用方已构造的上线规则查询
     * @param projectId 所属项目主键
     * @return 已修改范围条件的原查询对象
     */
    static LambdaQueryWrapper<RulePublished> restrictToExecutionProject(LambdaQueryWrapper<RulePublished> query, Long projectId) {
        return projectId == null || projectId == 0
                ? query.inSql(RulePublished::getDefinitionId, GLOBAL_DEFINITION)
                : restrictToProject(query, projectId);
    }

    /**
     * 为机构调用读取上线规则及定义真实归属，后续按实际项目主键校验授权，禁止用项目编码或管理归属判权。
     *
     * @param ruleCode 调用方使用的原始规则编码
     * @return 全局或启用项目下的上线契约，未找到时为空
     */
    @Select("SELECT " + PUBLICATION_COLUMNS + ",COALESCE(d.project_id,0) AS project_id FROM rule_published p "
            + "JOIN rule_definition d ON d.id=p.definition_id "
            + "LEFT JOIN rule_project owner ON owner.id=d.project_id AND owner.status=1 "
            + "WHERE p.rule_code=#{ruleCode} AND p.status=1 AND ((" + GLOBAL_SCOPE
            + ") OR (d.scope='PROJECT' AND d.project_id>0 AND owner.id IS NOT NULL)) LIMIT 1")
    PublishedOpenApiContract selectInstitutionPublication(@Param("ruleCode") String ruleCode);

    /**
     * 为项目调用读取自有或显式关联的全局上线规则。
     *
     * @param projectId 所属项目主键
     * @param ruleCode 调用方使用的原始规则编码
     * @return 该项目可用的开放接口契约，未命中时为空
     */
    @Select("SELECT " + PUBLICATION_COLUMNS + " "
            + "FROM rule_published p WHERE p.rule_code = #{ruleCode} AND p.status = 1 "
            + "AND p.definition_id IN (SELECT d.id FROM rule_definition d WHERE d.project_id = #{projectId} OR ("
            + GLOBAL_SCOPE + " AND EXISTS (SELECT 1 FROM rule_definition_ref r "
            + "WHERE r.definition_id = d.id AND r.project_id = #{projectId}))) LIMIT 1")
    PublishedOpenApiContract selectOpenApiContract(@Param("projectId") Long projectId,
                                                   @Param("ruleCode") String ruleCode);
}
