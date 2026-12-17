package com.hengshucredit.rule.server.mapper;

import com.hengshucredit.rule.model.entity.RuleDefinitionVersion;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;

/** 读写规则每次发布产生的不可变快照。按快照主键读取历史内容，业务版本号允许多次覆盖。 */
@Mapper
public interface RuleDefinitionVersionMapper extends BaseMapper<RuleDefinitionVersion> {
}
