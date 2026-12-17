package com.hengshucredit.rule.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengshucredit.rule.model.entity.ConsolePermission;
import org.apache.ibatis.annotations.Mapper;

/** 读写控制台权限目录。服务端按编码识别菜单或动作，角色与个人授权使用目录主键。 */
@Mapper
public interface ConsolePermissionMapper extends BaseMapper<ConsolePermission> {
}
