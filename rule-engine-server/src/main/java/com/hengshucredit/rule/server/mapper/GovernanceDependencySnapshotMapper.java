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

    /** 反查生产指针正在使用且跟随最新版的消费方。草稿、旧修订及固定引用不参与联动。 */
    @Select("""
            SELECT g.* FROM governed_resource g
            WHERE g.effective_status IN ('ACTIVE','ENABLED','PUBLISHED','1')
              AND g.effective_version_id IN (
                SELECT d.version_id FROM governance_dependency_snapshot d
                WHERE d.target_resource_type = #{type} AND d.target_resource_id = #{id}
                  AND d.version_selection_json IS NULL AND d.version_id IS NOT NULL)
            ORDER BY g.id FOR UPDATE
            """)
    java.util.List<com.hengshucredit.rule.model.entity.GovernedResource> latestConsumers(
            @Param("type") String type, @Param("id") Long id);
}
