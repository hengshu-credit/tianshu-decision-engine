package com.hengshucredit.rule.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengshucredit.rule.model.entity.RuleExperimentGroup;
import org.apache.ibatis.annotations.Mapper;

/** 按实验主键管理生产组与测试组，保存命中条件、流量权重和业务版本绑定。 */
@Mapper
public interface RuleExperimentGroupMapper extends BaseMapper<RuleExperimentGroup> {
}
