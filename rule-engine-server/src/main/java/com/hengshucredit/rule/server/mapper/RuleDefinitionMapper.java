package com.hengshucredit.rule.server.mapper;

import com.hengshucredit.rule.model.entity.RuleDefinition;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;

/** 管理规则定义、项目归属与当前版本信息。读取模型内容和字段配置时使用规则定义主键。 */
@Mapper
public interface RuleDefinitionMapper extends BaseMapper<RuleDefinition> {
}
