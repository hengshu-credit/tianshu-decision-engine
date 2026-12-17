package com.hengshucredit.rule.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengshucredit.rule.model.entity.GovernedResource;
import org.apache.ibatis.annotations.Mapper;

/** 按类型和业务主键管理资源的生效指针。授权目录只读生产状态，基线补齐须显式调用写入方法。 */
@Mapper
public interface GovernedResourceMapper extends BaseMapper<GovernedResource> {
    /**
     * 对已授权的资源去重并分批读取生产指针，不创建基准版本。
     *
     * @param type 治理资源类型
     * @param ownerIds 当前授权目录已筛选的资源主键列表
     * @return 以业务资源主键为键的生效版本号，缺少有效指针时不收录
     */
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

    /**
     * 为所属项目引用读取治理状态，不授予项目业务配置读取权。
     *
     * @param id 所属项目的业务主键
     * @return 项目的治理指针与生效状态，无对应记录时为空
     */
    @org.apache.ibatis.annotations.Select("SELECT id,resource_type,resource_id,project_id,effective_version_id,effective_version_no,effective_status FROM governed_resource WHERE resource_type='PROJECT' AND resource_id=#{id}")
    GovernedResource selectProjectReferenceMetadata(@org.apache.ibatis.annotations.Param("id") Long id);
    /**
     * 仅当现有资源没有生效指针且版本号为零时补齐基线，保留已有版本和业务配置。
     *
     * @param id 资源治理记录主键
     * @param versionId 基准治理版本的快照主键
     * @param versionNo 基准版本号
     * @return 成功绑定时为 1，已绑定或记录不存在时为 0
     */
    @org.apache.ibatis.annotations.Update("UPDATE governed_resource SET effective_version_id=#{versionId}, effective_version_no=#{versionNo} WHERE id=#{id} AND effective_version_id IS NULL AND effective_version_no=0")
    int linkBaselineVersion(@org.apache.ibatis.annotations.Param("id") Long id, @org.apache.ibatis.annotations.Param("versionId") Long versionId, @org.apache.ibatis.annotations.Param("versionNo") Integer versionNo);
}
