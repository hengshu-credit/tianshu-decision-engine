package com.hengshucredit.rule.server.mapper;

import com.hengshucredit.rule.model.entity.RuleVariableOption;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;

/** 按变量主键管理枚举候选值与标签，查询时按选项排序字段组织展示。 */
@Mapper
public interface RuleVariableOptionMapper extends BaseMapper<RuleVariableOption> {
}
