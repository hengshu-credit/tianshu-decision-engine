package com.hengshucredit.rule.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengshucredit.rule.model.entity.GovernedResource;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface GovernedResourceMapper extends BaseMapper<GovernedResource> {
    /** 已授权目录内的当前生产业务号，由生产指针确定；目录读取不创建基准版本。 */
    default java.util.Map<Long, Integer> productionVersions(String type, java.util.List<Long> ownerIds) {
        var ids = ownerIds.stream().filter(java.util.Objects::nonNull).distinct().toList();
        var result = new java.util.HashMap<Long, Integer>();
        for (int offset = 0; offset < ids.size(); offset += 1000) {
            var query = new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<GovernedResource>()
                    .select(GovernedResource::getResourceId, GovernedResource::getEffectiveVersionNo)
                    .eq(GovernedResource::getResourceType, type)
                    .isNotNull(GovernedResource::getEffectiveVersionId)
                    .gt(GovernedResource::getEffectiveVersionNo, 0)
                    .in(GovernedResource::getEffectiveStatus, "ACTIVE", "ENABLED", "PUBLISHED", "1")
                    .in(GovernedResource::getResourceId, ids.subList(offset, Math.min(offset + 1000, ids.size())));
            selectList(query).forEach(row -> result.put(row.getResourceId(), row.getEffectiveVersionNo()));
        }
        return result;
    }

    /** 所属项目引用只需治理状态，不授予项目配置读取权。 */
    @org.apache.ibatis.annotations.Select("SELECT id,resource_type,resource_id,project_id,effective_version_id,effective_version_no,effective_status FROM governed_resource WHERE resource_type='PROJECT' AND resource_id=#{id}")
    GovernedResource selectProjectReferenceMetadata(@org.apache.ibatis.annotations.Param("id") Long id);
    /** 只补齐既有资源的首次版本指针，不能更新已有版本或业务配置。 */
    @org.apache.ibatis.annotations.Update("UPDATE governed_resource SET effective_version_id=#{versionId}, effective_version_no=#{versionNo} WHERE id=#{id} AND effective_version_id IS NULL AND effective_version_no=0")
    int linkBaselineVersion(@org.apache.ibatis.annotations.Param("id") Long id, @org.apache.ibatis.annotations.Param("versionId") Long versionId, @org.apache.ibatis.annotations.Param("versionNo") Integer versionNo);
}
