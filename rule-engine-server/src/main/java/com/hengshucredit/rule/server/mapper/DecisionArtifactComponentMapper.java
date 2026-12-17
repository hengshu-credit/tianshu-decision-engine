package com.hengshucredit.rule.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengshucredit.rule.model.entity.DecisionArtifactComponent;
import org.apache.ibatis.annotations.Mapper;

/** 管理决策制品内的组件索引。校验或部署时按制品主键读取组件路径、摘要和来源。 */
@Mapper
public interface DecisionArtifactComponentMapper extends BaseMapper<DecisionArtifactComponent> {
}
