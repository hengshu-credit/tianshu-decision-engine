package com.hengshucredit.rule.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengshucredit.rule.model.entity.GovernanceDependencySnapshot;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/** 按审批单及生效版本维护依赖快照。重新预检时分批清理旧记录，资源变更前可反查仍在使用的申请。 */
@Mapper
public interface GovernanceDependencySnapshotMapper
        extends BaseMapper<GovernanceDependencySnapshot> {
    /**
     * 在当前事务中按主键升序锁定新一批快照之前的旧行，供分批清理。
     *
     * @param requestId 审批单主键
     * @param firstNewId 本轮新增首条快照主键，此值本身不计入
     * @param limit 单批最多锁定的行数
     * @return 本批已锁定的旧快照主键
     */
    @Select("""
            SELECT d.id FROM governance_dependency_snapshot d FORCE INDEX (idx_governance_dependency_request)
            WHERE d.request_id = #{requestId} AND d.id < #{firstNewId}
            ORDER BY d.id LIMIT #{limit} FOR UPDATE
            """)
    java.util.List<Long> lockPreceding(@Param("requestId") Long requestId, @Param("firstNewId") Long firstNewId,
                                       @Param("limit") int limit);

    /**
     * 反查有效依赖，排除资源自身与删除、停用申请，涵盖在途审批和仍生效的版本。
     *
     * @param type 治理资源类型
     * @param id 被引用资源主键
     * @return 最多五个不同的引用方审批单号
     */
    @Select("""
            SELECT DISTINCT r.request_no
            FROM governance_dependency_snapshot d
            JOIN governance_approval_request r ON r.id = d.request_id
            WHERE d.target_resource_type = #{type} AND d.target_resource_id = #{id}
              AND (r.status IN ('EDITING', 'PENDING') OR EXISTS (
                SELECT 1 FROM governed_resource g WHERE g.effective_version_id = d.version_id
                  AND g.effective_status != 'DELETED'))
              AND r.action NOT IN ('DELETE', 'DISABLE')
              AND NOT (r.resource_type = #{type} AND r.resource_id = #{id})
            ORDER BY r.request_no LIMIT 5
            """)
    java.util.List<String> activeConsumers(@Param("type") String type, @Param("id") Long id);

    /** 一条可执行的下游业务版本。快照主键用于复核内容，latest 决定是否更新生产投影。 */
    record ConsumerVersion(String type, Long id, Integer number, Long snapshotId, boolean latest) { }

    /**
     * 按上游资源 ID 和业务号反查，不能将原生绑定 ID、治理快照 ID 或修订号相互比较。
     * 仅当生产指向变化时包括 LATEST。指定业务版本跟随同号覆盖，精确快照与旧函数历史保持冻结。
     * 同一消费方可能有多个仍在使用的业务版本，每个版本仅取当前未删除的头修订。
     */
    @Select("""
            SELECT DISTINCT v.resource_type AS type, v.resource_id AS id,
                   COALESCE(v.business_version, v.version_no) AS number, v.id AS snapshotId,
                   CASE WHEN g.effective_version_id = v.id AND g.effective_status IN ('ACTIVE','ENABLED','PUBLISHED','1')
                        THEN 1 ELSE 0 END AS latest
            FROM governance_dependency_snapshot d
            JOIN governed_resource_version v ON v.id = d.version_id
            JOIN governed_resource g ON g.id = v.governed_resource_id
            WHERE d.target_resource_type = #{type} AND d.target_resource_id = #{id}
              AND ((#{includeLatest} = 1 AND d.version_selection_json IS NULL)
                OR (d.target_version_no = #{businessVersion}
                    AND JSON_UNQUOTE(JSON_EXTRACT(d.version_selection_json, '$.versionSource'))
                        IN ('BUSINESS_VERSION','RULE_BINDING')))
              AND g.effective_status != 'DELETED' AND v.deleted = 0
              AND v.effective_status IN ('ACTIVE','ENABLED','PUBLISHED','1')
              AND NOT EXISTS (SELECT 1 FROM governed_resource_version newer
                WHERE newer.governed_resource_id = v.governed_resource_id
                  AND COALESCE(newer.business_version, newer.version_no) = COALESCE(v.business_version, v.version_no)
                  AND newer.version_no > v.version_no)
            ORDER BY snapshotId FOR UPDATE
            """)
    java.util.List<ConsumerVersion> consumers(@Param("type") String type, @Param("id") Long id,
            @Param("businessVersion") Integer businessVersion, @Param("includeLatest") boolean includeLatest);
}
