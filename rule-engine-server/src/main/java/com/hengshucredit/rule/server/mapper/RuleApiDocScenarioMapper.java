package com.hengshucredit.rule.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengshucredit.rule.model.entity.RuleApiDocScenario;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/** 管理规则接口测试场景，按规则主键读取固定用例并汇总工作台测试覆盖。 */
@Mapper
public interface RuleApiDocScenarioMapper extends BaseMapper<RuleApiDocScenario> {
    /**
     * 单条规则的启用场景计数，用于统计有测试覆盖的规则。
     *
     * @param definitionId 规则定义主键
     * @param caseCount 已启用的固定场景数
     */
    record EnabledCount(Long definitionId, long caseCount) {}

    /**
     * 按规则统计启用的接口场景，未启用任何场景的规则不产生分组。
     *
     * @param ids 非空的规则定义主键列表
     * @return 每条有覆盖规则的场景数量
     */
    @Select("""
            <script>
            SELECT definition_id, COUNT(*) AS case_count FROM rule_api_doc_scenario
            WHERE status = 1 AND definition_id IN
            <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
            GROUP BY definition_id
            </script>
            """)
    List<EnabledCount> countEnabledByDefinition(@Param("ids") List<Long> ids);
}
