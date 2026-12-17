package com.hengshucredit.rule.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengshucredit.rule.model.entity.ConsoleUserPermissionOverride;
import org.apache.ibatis.annotations.Mapper;

/** 按账户主键读写默认权限覆盖。结合角色权限与 ALLOW、DENY 计算账户实际授权。 */
@Mapper
public interface ConsoleUserPermissionOverrideMapper
        extends BaseMapper<ConsoleUserPermissionOverride> {
}
