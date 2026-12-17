package com.hengshucredit.rule.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengshucredit.rule.model.entity.ConsoleUserRole;
import org.apache.ibatis.annotations.Mapper;

/** 读写账户与角色的分配关系，按账户主键加载角色清单以计算默认权限。 */
@Mapper
public interface ConsoleUserRoleMapper extends BaseMapper<ConsoleUserRole> {
}
