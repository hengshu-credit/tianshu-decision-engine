package com.hengshucredit.rule.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengshucredit.rule.model.entity.RuleDefinitionOutputField;
import org.apache.ibatis.annotations.Mapper;

/** 按规则主键维护输出字段与展示顺序。读取引用时结合 refType 解释 varId。 */
@Mapper
public interface RuleDefinitionOutputFieldMapper extends BaseMapper<RuleDefinitionOutputField> {
}