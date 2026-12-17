package com.hengshucredit.rule.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengshucredit.rule.model.entity.ConsoleRole;
import org.apache.ibatis.annotations.Mapper;

/** 管理控制台角色定义和启停状态。配置具体权限时使用角色主键关联角色授权表。 */
@Mapper
public interface ConsoleRoleMapper extends BaseMapper<ConsoleRole> {
}
