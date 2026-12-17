package com.hengshucredit.rule.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengshucredit.rule.model.entity.RuleExperiment;
import org.apache.ibatis.annotations.Mapper;

/** 管理分流实验的项目归属、路由策略和启停状态，组配置通过实验主键另行读取。 */
@Mapper
public interface RuleExperimentMapper extends BaseMapper<RuleExperiment> {
}
