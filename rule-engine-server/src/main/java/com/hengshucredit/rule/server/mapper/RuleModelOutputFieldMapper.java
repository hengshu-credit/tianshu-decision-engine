package com.hengshucredit.rule.server.mapper;

import com.hengshucredit.rule.model.entity.RuleModelOutputField;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;

/** 按模型主键维护预测字段、概率类别及目标表达式，引用解析须同时读取类型与主键。 */
@Mapper
public interface RuleModelOutputFieldMapper extends BaseMapper<RuleModelOutputField> {
}