package com.hengshucredit.rule.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengshucredit.rule.model.entity.ArtifactDeployment;
import org.apache.ibatis.annotations.Mapper;

/** 记录决策制品在目标环境的部署结果。按制品主键查找部署历史，关联资源时使用部署记录主键。 */
@Mapper
public interface ArtifactDeploymentMapper extends BaseMapper<ArtifactDeployment> {
}
