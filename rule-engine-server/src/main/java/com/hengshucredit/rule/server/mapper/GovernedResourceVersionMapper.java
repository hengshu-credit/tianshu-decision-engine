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
