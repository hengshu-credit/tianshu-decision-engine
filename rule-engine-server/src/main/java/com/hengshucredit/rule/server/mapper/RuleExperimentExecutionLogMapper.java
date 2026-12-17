package com.hengshucredit.rule.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengshucredit.rule.model.entity.RuleExperimentExecutionLog;
import org.apache.ibatis.annotations.Mapper;

/** 保存实验各分组的执行记录，通过实验、根请求和子规则追踪号查询实际路由与运行结果。 */
@Mapper
public interface RuleExperimentExecutionLogMapper extends BaseMapper<RuleExperimentExecutionLog> {
}
