package com.hengshucredit.rule.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengshucredit.rule.model.entity.RuleExperimentVersion;
import org.apache.ibatis.annotations.Mapper;

/** 保存同一时刻的实验定义及分组快照，支持按版本还原历史路由配置。 */
@Mapper
public interface RuleExperimentVersionMapper extends BaseMapper<RuleExperimentVersion> {
}
