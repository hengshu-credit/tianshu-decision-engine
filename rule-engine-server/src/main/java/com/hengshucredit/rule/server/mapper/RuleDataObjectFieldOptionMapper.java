package com.hengshucredit.rule.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengshucredit.rule.model.entity.RuleDataObjectFieldOption;
import org.apache.ibatis.annotations.Mapper;

/** 按对象字段主键管理选项值、显示标签和顺序，字段关系独立于普通变量的选项表。 */
@Mapper
public interface RuleDataObjectFieldOptionMapper extends BaseMapper<RuleDataObjectFieldOption> {
}
