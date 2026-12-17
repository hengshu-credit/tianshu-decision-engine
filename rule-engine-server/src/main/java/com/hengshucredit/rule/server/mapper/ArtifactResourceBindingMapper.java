package com.hengshucredit.rule.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengshucredit.rule.model.entity.ArtifactResourceBinding;
import org.apache.ibatis.annotations.Mapper;

/** 读写制品部署时显式确认的资源映射。按部署主键和组件标识找到目标环境的资源类型与主键。 */
@Mapper
public interface ArtifactResourceBindingMapper extends BaseMapper<ArtifactResourceBinding> {
}
