package com.hengshucredit.rule.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengshucredit.rule.model.entity.GovernedResourceVersion;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/** 按资源读取治理历史和业务版本号。项目引用校验仅提取版本元数据，不传输完整快照。 */
@Mapper
public interface GovernedResourceVersionMapper
        extends BaseMapper<GovernedResourceVersion> {
    /** 旧库接入基准没有审批单，不能借用其他申请写入外键。仅扫描缺少索引的有效业务头。 */
    @Select("""
            SELECT v.resource_type AS type, v.resource_id AS id, COALESCE(v.business_version, v.version_no) AS number,
                   v.id AS snapshotId, CASE WHEN v.id=g.effective_version_id THEN 1 ELSE 0 END AS latest
            FROM governed_resource_version v JOIN governed_resource g ON g.id=v.governed_resource_id
            WHERE v.approval_request_id IS NULL AND v.deleted=0 AND g.effective_status='ACTIVE'
              AND v.effective_status='ACTIVE'
              AND NOT EXISTS (SELECT 1 FROM governance_dependency_snapshot d WHERE d.version_id=v.id)
              AND NOT EXISTS (SELECT 1 FROM governed_resource_version n WHERE n.governed_resource_id=v.governed_resource_id
                  AND COALESCE(n.business_version,n.version_no)=COALESCE(v.business_version,v.version_no)
                  AND n.version_no>v.version_no)
            ORDER BY v.id
            """)
    java.util.List<GovernanceDependencySnapshotMapper.ConsumerVersion> baselineHeads();

    /**
     * 读取类型为 PROJECT 的治理版本标识和摘要，供依赖核验。
     *
     * @param id 治理版本快照主键
     * @return 项目快照的版本信息，未命中时为空
     */
    @Select("SELECT id,governed_resource_id,resource_type,resource_id,version_no,business_version,snapshot_digest,effective_status FROM governed_resource_version WHERE id=#{id} AND resource_type='PROJECT'")
    GovernedResourceVersion selectProjectReferenceMetadata(@Param("id") Long id);
    /**
     * 分配新版本前查询该资源历史使用过的最大业务号，旧行按快照序号计算。
     *
     * @param type 治理资源类型
     * @param id 目标资源的业务主键
     * @return 最大版本号，无历史记录时为空
     */
    @Select("SELECT MAX(COALESCE(business_version, version_no)) FROM governed_resource_version WHERE resource_type=#{type} AND resource_id=#{id}")
    Integer maxBusinessVersion(@Param("type") String type, @Param("id") Long id);
}
