package com.hengshucredit.rule.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengshucredit.rule.model.entity.ConsoleUserProjectPermission;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import java.util.List;

/** 管理某账户在指定项目内的业务权限覆盖。权限编码从启用的目录项取得。 */
@Mapper
public interface ConsoleUserProjectPermissionMapper extends BaseMapper<ConsoleUserProjectPermission> {
    /**
     * 查询账户在各项目的有效覆盖，忽略已停用的权限项。
     *
     * @param userId 控制台账户主键
     * @return 按项目、权限编码和允许或拒绝效果组成的记录
     */
    @Select("SELECT g.project_id, p.permission_code, g.effect FROM console_user_project_permission g JOIN console_permission p ON p.id = g.permission_id AND p.status = 1 WHERE g.user_id = #{userId}")
    List<Override> overrides(@Param("userId") Long userId);
    /**
     * 一个项目上的单项权限例外，未涵盖的权限继承账户默认值。
     *
     * @param projectId 覆盖生效的项目主键
     * @param permissionCode 权限目录编码
     * @param effect ALLOW 为允许，DENY 为拒绝
     */
    record Override(Long projectId, String permissionCode, String effect) { }
}
