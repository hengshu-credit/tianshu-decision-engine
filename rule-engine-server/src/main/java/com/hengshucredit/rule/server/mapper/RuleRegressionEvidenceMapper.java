package com.hengshucredit.rule.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengshucredit.rule.model.entity.RuleRegressionEvidence;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Insert;
import java.util.List;

/** 管理固定用例的执行证据，按规则、修订与场景维护最新报告指针。 */
@Mapper
public interface RuleRegressionEvidenceMapper extends BaseMapper<RuleRegressionEvidence> {
    /**
     * 在发布校验事务内锁定指定修订各场景的最新证据，便于一致核对摘要。
     *
     * @param definitionId 规则定义主键
     * @param revisionId 规则修订主键
     * @return 最新报告的执行状态、预期校验及摘要，不含完整报告正文
     */
    @Select("""
            SELECT e.id, e.definition_id, e.scenario_id, e.revision_id, e.content_digest, e.dependency_digest,
              e.scenario_digest, e.eligible, e.state, e.success, e.validation_status FROM rule_regression_evidence e
            JOIN rule_regression_evidence_latest latest ON latest.evidence_id = e.id
            WHERE latest.definition_id = #{definitionId} AND latest.revision_id = #{revisionId}
            FOR UPDATE
            """)
    List<RuleRegressionEvidence> latestByCase(@Param("definitionId") Long definitionId, @Param("revisionId") Long revisionId);

    /**
     * 新建或替换某一固定用例的最新报告指针，历史报告内容保留。
     *
     * @param definitionId 规则定义主键
     * @param revisionId 规则修订主键
     * @param scenarioId 固定测试用例主键
     * @param evidenceId 应成为最新证据的报告主键
     * @return 数据库报告的插入或更新影响行数
     */
    @Insert("""
            INSERT INTO rule_regression_evidence_latest (definition_id,revision_id,scenario_id,evidence_id)
            VALUES (#{definitionId},#{revisionId},#{scenarioId},#{evidenceId})
            ON DUPLICATE KEY UPDATE evidence_id = #{evidenceId}
            """)
    int pinLatest(@Param("definitionId") Long definitionId, @Param("revisionId") Long revisionId,
                  @Param("scenarioId") Long scenarioId, @Param("evidenceId") Long evidenceId);
}
