package com.hengshucredit.rule.server.mapper;

import com.hengshucredit.rule.model.entity.RuleProject;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;

/** 维护项目主键、编码与追踪作用域码。业务资源按主键关联，客户端同步按编码路由。 */
@Mapper
public interface RuleProjectMapper extends BaseMapper<RuleProject> {
}
