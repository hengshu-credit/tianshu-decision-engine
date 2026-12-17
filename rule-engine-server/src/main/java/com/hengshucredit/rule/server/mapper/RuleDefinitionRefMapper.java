package com.hengshucredit.rule.server.mapper;

import com.hengshucredit.rule.model.entity.RuleDefinitionRef;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;

/** 维护项目对全局规则的显式关联，按项目和定义主键确定可供该项目调用的全局规则。 */
@Mapper
public interface RuleDefinitionRefMapper extends BaseMapper<RuleDefinitionRef> {
}