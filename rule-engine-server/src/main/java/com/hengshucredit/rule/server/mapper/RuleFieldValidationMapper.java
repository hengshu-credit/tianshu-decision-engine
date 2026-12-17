package com.hengshucredit.rule.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengshucredit.rule.model.entity.RuleFieldValidation;
import org.apache.ibatis.annotations.Mapper;

/** 按作用域及项目管理可复用的字段校验规则，使用规则主键定位约束及失败提示。 */
@Mapper
public interface RuleFieldValidationMapper extends BaseMapper<RuleFieldValidation> {
}
