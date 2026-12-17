package com.hengshucredit.rule.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengshucredit.rule.model.entity.RuleFunctionVersion;
import org.apache.ibatis.annotations.Mapper;

/** 按函数主键保存历史定义和实现快照，版本对比与恢复使用快照主键。 */
@Mapper
public interface RuleFunctionVersionMapper extends BaseMapper<RuleFunctionVersion> {
}
