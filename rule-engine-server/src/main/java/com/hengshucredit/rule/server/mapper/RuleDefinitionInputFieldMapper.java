package com.hengshucredit.rule.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengshucredit.rule.model.entity.RuleDefinitionInputField;
import org.apache.ibatis.annotations.Mapper;

/** 按规则主键读取和维护输入字段，保留显式校验覆盖、引用类型与资源主键。 */
@Mapper
public interface RuleDefinitionInputFieldMapper extends BaseMapper<RuleDefinitionInputField> {
}