package com.hengshucredit.rule.server.mapper;

import com.hengshucredit.rule.model.entity.RuleDataObject;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;

/** 维护结构化数据对象的来源和整体取值策略。对象字段通过对象主键单独加载。 */
@Mapper
public interface RuleDataObjectMapper extends BaseMapper<RuleDataObject> {
}
