package com.hengshucredit.rule.server.mapper;

import com.hengshucredit.rule.model.entity.RuleModelInputField;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;

/** 按模型主键读取输入特征、来源表达式与默认值，组装模型执行参数时保留原始特征名。 */
@Mapper
public interface RuleModelInputFieldMapper extends BaseMapper<RuleModelInputField> {
}