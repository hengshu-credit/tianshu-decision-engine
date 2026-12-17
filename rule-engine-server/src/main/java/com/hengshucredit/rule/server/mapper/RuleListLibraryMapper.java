package com.hengshucredit.rule.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengshucredit.rule.model.entity.RuleListLibrary;
import org.apache.ibatis.annotations.Mapper;

/** 管理名单库的分类、作用域和状态。具体名单记录通过名单库主键读取。 */
@Mapper
public interface RuleListLibraryMapper extends BaseMapper<RuleListLibrary> {
}
