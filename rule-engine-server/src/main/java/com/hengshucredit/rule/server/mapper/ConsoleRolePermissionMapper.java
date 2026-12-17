package com.hengshucredit.rule.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengshucredit.rule.model.entity.ConsoleRolePermission;
import org.apache.ibatis.annotations.Mapper;

/** 按角色主键查询或替换权限关联，每条记录绑定一个权限目录主键。 */
@Mapper
public interface ConsoleRolePermissionMapper extends BaseMapper<ConsoleRolePermission> {
}
