package com.hengshucredit.rule.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengshucredit.rule.model.entity.ConsoleUserProject;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import java.util.List;

/** 管理账户获准访问的项目清单。为授权界面提供仅含项目标识与启停状态的选项。 */
@Mapper
public interface ConsoleUserProjectMapper extends BaseMapper<ConsoleUserProject> {
    /**
     * 仅供账户授权目录列举未删除的项目，排除业务配置和访问凭据。
     *
     * @return 按项目主键升序排列的授权选项
     */
    @Select("SELECT id, project_code AS projectCode, project_name AS projectName, status FROM rule_project WHERE status != -1 ORDER BY id")
    List<ProjectOption> grantOptions();

    /**
     * 授权前确认目标项目仍存在，停用项目也计入。
     *
     * @param id 准备分配的项目主键
     * @return 未删除时为 1，已删除或不存在时为 0
     */
    @Select("SELECT COUNT(*) FROM rule_project WHERE id = #{id} AND status != -1")
    long grantTargetExists(@Param("id") Long id);

    /**
     * 按编码、名称和状态筛选未删除的项目选项。
     *
     * @param page 分页请求，包含页码和每页条数
     * @param keyword 在编码或名称中匹配的关键词
     * @param code 项目编码片段
     * @param name 项目名称片段
     * @param status 可选的启停状态
     * @return 按项目主键倒序排列的授权目录页
     */
    @Select("""
            <script>SELECT id, project_code AS projectCode, project_name AS projectName, status FROM rule_project WHERE status != -1
            <if test="keyword != null and keyword != ''">AND (project_code LIKE CONCAT('%',#{keyword},'%') OR project_name LIKE CONCAT('%',#{keyword},'%'))</if>
            <if test="code != null and code != ''">AND project_code LIKE CONCAT('%',#{code},'%')</if>
            <if test="name != null and name != ''">AND project_name LIKE CONCAT('%',#{name},'%')</if>
            <if test="status != null">AND status = #{status}</if>
            ORDER BY id DESC</script>
            """)
    com.baomidou.mybatisplus.core.metadata.IPage<ProjectOption> browseOptions(com.baomidou.mybatisplus.extension.plugins.pagination.Page<ProjectOption> page,
            @Param("keyword") String keyword, @Param("code") String code, @Param("name") String name, @Param("status") Integer status);

    /**
     * 为已选项目回显基本信息。
     *
     * @param id 需要回显的项目主键
     * @return 项目选项，已删除或不存在时为空
     */
    @Select("SELECT id, project_code AS projectCode, project_name AS projectName, status FROM rule_project WHERE id = #{id} AND status != -1")
    ProjectOption browseOption(@Param("id") Long id);

    /**
     * 授权界面的项目选项，保存权限时取主键。
     *
     * @param id 项目主键
     * @param projectCode 原始项目编码
     * @param projectName 项目展示名称
     * @param status 项目启停状态
     */
    record ProjectOption(Long id, String projectCode, String projectName, Integer status) { }
}
