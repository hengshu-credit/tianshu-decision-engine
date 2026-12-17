package com.hengshucredit.rule.server.mapper;

import com.hengshucredit.rule.model.entity.RuleVariable;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;

/** 按主键及作用域管理引擎变量与常量，系统常量标记由数据库维护，业务更新不得改写。 */
@Mapper
public interface RuleVariableMapper extends BaseMapper<RuleVariable> {
}
