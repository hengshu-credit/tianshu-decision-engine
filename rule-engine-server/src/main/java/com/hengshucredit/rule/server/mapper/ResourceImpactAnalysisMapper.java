package com.hengshucredit.rule.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengshucredit.rule.model.entity.ResourceImpactAnalysis;
import org.apache.ibatis.annotations.Mapper;

/** 保存模型替换、下线或删除前的影响分析，按确认令牌读取摘要与有效期以复核变更。 */
@Mapper
public interface ResourceImpactAnalysisMapper extends BaseMapper<ResourceImpactAnalysis> {
}
