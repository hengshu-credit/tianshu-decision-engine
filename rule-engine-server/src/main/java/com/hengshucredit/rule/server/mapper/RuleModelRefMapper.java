package com.hengshucredit.rule.server.mapper;

import com.hengshucredit.rule.model.entity.RuleModelRef;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;

/** 按项目主键和全局模型主键维护显式引用关系，供项目范围内的模型选择与访问检查。 */
@Mapper
public interface RuleModelRefMapper extends BaseMapper<RuleModelRef> {
}